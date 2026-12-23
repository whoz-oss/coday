import { ExchangeFileEntryScopeEnum, PROJECT_SCOPE } from '@whoz-oss/agentos-api-client'
import { ToolCall } from './case-chat.models'
import { writtenExchangeFiles, writtenFilesOfCalls } from './exchange-written-files'

const CASE = ExchangeFileEntryScopeEnum.CASE
const NAMESPACE = ExchangeFileEntryScopeEnum.NAMESPACE

function edits(...paths: string[]): string {
  return JSON.stringify({ edits: paths.map((path) => ({ operation: 'write', path, content: 'x' })) })
}

describe('writtenExchangeFiles', () => {
  it('reads the project scope from the project prefix, MEMORY.md included (#2121)', () => {
    expect(writtenExchangeFiles('project-exchange__editFiles', edits('MEMORY.md'), true)).toEqual([
      { scope: PROJECT_SCOPE, path: 'MEMORY.md' },
    ])
  })

  it('reads the project as the destination scope of a transfer', () => {
    const args = JSON.stringify({ from: 'a.md', fromScope: 'namespace', to: 'MEMORY.md', toScope: 'project' })
    expect(writtenExchangeFiles('exchange__transferFile', args, true)).toEqual([
      { scope: PROJECT_SCOPE, path: 'MEMORY.md' },
    ])
  })

  it('reads the path of every edit, write and patch alike, in the case scope', () => {
    const args = JSON.stringify({
      edits: [
        { operation: 'write', path: 'docs/a.md', content: 'x' },
        { operation: 'patch', path: 'b.md', replacements: [{ oldText: 'a', newText: 'b' }] },
      ],
    })
    expect(writtenExchangeFiles('case-exchange__editFiles', args, true)).toEqual([
      { scope: CASE, path: 'docs/a.md' },
      { scope: CASE, path: 'b.md' },
    ])
  })

  it('reads the namespace scope from the namespace prefix', () => {
    expect(writtenExchangeFiles('namespace-exchange__editFiles', edits('n.md'), true)).toEqual([
      { scope: NAMESPACE, path: 'n.md' },
    ])
  })

  it('lists a path written twice once', () => {
    expect(writtenExchangeFiles('case-exchange__editFiles', edits('a.md', 'b.md', 'a.md'), true)).toEqual([
      { scope: CASE, path: 'a.md' },
      { scope: CASE, path: 'b.md' },
    ])
  })

  it('reads only the destination of a move', () => {
    const args = JSON.stringify({ from: 'old/a.md', to: 'new/a.md' })
    expect(writtenExchangeFiles('case-exchange__moveFile', args, true)).toEqual([{ scope: CASE, path: 'new/a.md' }])
    expect(writtenExchangeFiles('namespace-exchange__moveFile', args, true)).toEqual([
      { scope: NAMESPACE, path: 'new/a.md' },
    ])
  })

  it('reads the destination of a copy, in the scope of the tool', () => {
    const args = JSON.stringify({ from: 'img/a.png', to: 'report/a.png' })
    expect(writtenExchangeFiles('case-exchange__copyFile', args, true)).toEqual([{ scope: CASE, path: 'report/a.png' }])
    expect(writtenExchangeFiles('namespace-exchange__copyFile', args, true)).toEqual([
      { scope: NAMESPACE, path: 'report/a.png' },
    ])
  })

  it('reads the output of embedImages, else its path', () => {
    expect(
      writtenExchangeFiles('case-exchange__embedImages', JSON.stringify({ path: 'p.html', output: 'out.html' }), true)
    ).toEqual([{ scope: CASE, path: 'out.html' }])
    expect(writtenExchangeFiles('case-exchange__embedImages', JSON.stringify({ path: 'p.html' }), true)).toEqual([
      { scope: CASE, path: 'p.html' },
    ])
    expect(
      writtenExchangeFiles('namespace-exchange__embedImages', JSON.stringify({ path: 'p.html', output: ' ' }), true)
    ).toEqual([{ scope: NAMESPACE, path: 'p.html' }])
  })

  it('reads the destination of a transfer in its toScope', () => {
    const toCase = JSON.stringify({ fromScope: 'namespace', from: 'a.png', toScope: 'case', to: 'img/a.png' })
    const toNamespace = JSON.stringify({ fromScope: 'case', from: 'a.png', toScope: 'namespace', to: 'shared/a.png' })
    expect(writtenExchangeFiles('exchange__transferFile', toCase, true)).toEqual([{ scope: CASE, path: 'img/a.png' }])
    expect(writtenExchangeFiles('exchange__transferFile', toNamespace, true)).toEqual([
      { scope: NAMESPACE, path: 'shared/a.png' },
    ])
    const toProject = JSON.stringify({ fromScope: 'case', from: 'a.png', toScope: 'project', to: 'a.png' })
    expect(writtenExchangeFiles('exchange__transferFile', toProject, true)).toEqual([
      { scope: PROJECT_SCOPE, path: 'a.png' },
    ])
  })

  it('offers nothing for a failed transfer or an unknown toScope', () => {
    const args = JSON.stringify({ fromScope: 'case', from: 'a.png', toScope: 'namespace', to: 'a.png' })
    expect(writtenExchangeFiles('exchange__transferFile', args, false)).toEqual([])
    expect(writtenExchangeFiles('exchange__transferFile', args, undefined)).toEqual([])
    const unknown = JSON.stringify({ fromScope: 'case', from: 'a.png', toScope: 'galaxy', to: 'a.png' })
    expect(writtenExchangeFiles('exchange__transferFile', unknown, true)).toEqual([])
    expect(writtenExchangeFiles('exchange__transferFile', '{"to":"a.png"}', true)).toEqual([])
  })

  it('offers nothing for a call that is pending or failed', () => {
    expect(writtenExchangeFiles('case-exchange__editFiles', edits('a.md'), undefined)).toEqual([])
    expect(writtenExchangeFiles('case-exchange__editFiles', edits('a.md'), false)).toEqual([])
  })

  it.each([
    'case-exchange__readFile',
    'case-exchange__listFiles',
    'case-exchange__remove',
    'FILES__editFiles',
    'MCP__x__editFiles',
    'other-case-exchange__editFiles',
  ])('offers nothing for the tool %s', (toolName) => {
    expect(writtenExchangeFiles(toolName, edits('a.md'), true)).toEqual([])
  })

  it('offers nothing when the arguments are missing or unusable', () => {
    expect(writtenExchangeFiles('case-exchange__editFiles', null, true)).toEqual([])
    expect(writtenExchangeFiles('case-exchange__editFiles', 'not json', true)).toEqual([])
    expect(writtenExchangeFiles('case-exchange__editFiles', 'null', true)).toEqual([])
    expect(writtenExchangeFiles('case-exchange__editFiles', '{"edits":"a.md"}', true)).toEqual([])
    expect(writtenExchangeFiles('case-exchange__editFiles', '{"edits":[{"path":42},null,"a.md"]}', true)).toEqual([])
    expect(writtenExchangeFiles('case-exchange__moveFile', '{"to":42}', true)).toEqual([])
  })

  it('removes a leading ./ or /', () => {
    expect(writtenExchangeFiles('case-exchange__editFiles', edits('./a.md', '/b.md'), true)).toEqual([
      { scope: CASE, path: 'a.md' },
      { scope: CASE, path: 'b.md' },
    ])
  })

  it('drops empty paths and paths with a .. segment', () => {
    expect(
      writtenExchangeFiles('case-exchange__editFiles', edits('', '  ', '../x.md', 'a/../b.md', 'ok.md'), true)
    ).toEqual([{ scope: CASE, path: 'ok.md' }])
  })
})

describe('writtenFilesOfCalls', () => {
  const call = (requestId: string, writtenFiles?: ToolCall['writtenFiles']): ToolCall => ({
    requestId,
    toolName: 'case-exchange__editFiles',
    args: null,
    ...(writtenFiles ? { writtenFiles } : {}),
  })

  it('keeps the order of the calls and lists a file once by scope and path', () => {
    const files = writtenFilesOfCalls([
      call('1', [{ scope: CASE, path: 'a.md' }]),
      call('2', [
        { scope: CASE, path: 'b.md' },
        { scope: CASE, path: 'a.md' },
      ]),
      call('3', [{ scope: NAMESPACE, path: 'a.md' }]),
    ])
    expect(files).toEqual([
      { scope: CASE, path: 'a.md' },
      { scope: CASE, path: 'b.md' },
      { scope: NAMESPACE, path: 'a.md' },
    ])
  })

  it('ignores the calls that wrote nothing', () => {
    expect(writtenFilesOfCalls([call('1'), call('2', [])])).toEqual([])
  })
})
