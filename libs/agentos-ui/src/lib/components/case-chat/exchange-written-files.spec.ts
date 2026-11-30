import { ExchangeFileEntryScopeEnum } from '@whoz-oss/agentos-api-client'
import { ToolCall } from './case-chat.models'
import { writtenExchangeFiles, writtenFilesOfCalls } from './exchange-written-files'

const CASE = ExchangeFileEntryScopeEnum.CASE
const NAMESPACE = ExchangeFileEntryScopeEnum.NAMESPACE

function edits(...paths: string[]): string {
  return JSON.stringify({ edits: paths.map((path) => ({ operation: 'write', path, content: 'x' })) })
}

describe('writtenExchangeFiles', () => {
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
