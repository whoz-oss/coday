import { ExchangeFileEntryScopeEnum } from '@whoz-oss/agentos-api-client'
import { parseExchangeFileLink } from './exchange-file-link'

describe('parseExchangeFileLink', () => {
  const caseFile = (path: string) => ({ ref: { scope: ExchangeFileEntryScopeEnum.CASE, path } })
  const namespaceFile = (path: string) => ({ ref: { scope: ExchangeFileEntryScopeEnum.NAMESPACE, path } })

  it('reads a case: target as a file of the case', () => {
    expect(parseExchangeFileLink('case:docs/a.md')).toEqual(caseFile('docs/a.md'))
  })

  it('reads a namespace: target as a file of the namespace', () => {
    expect(parseExchangeFileLink('namespace:ref/b.md')).toEqual(namespaceFile('ref/b.md'))
  })

  it('reads a bare relative path as a file of the case', () => {
    expect(parseExchangeFileLink('docs/a.md')).toEqual(caseFile('docs/a.md'))
    expect(parseExchangeFileLink('./docs/a.md')).toEqual(caseFile('docs/a.md'))
  })

  it('removes the leading slash of the path after the scope', () => {
    expect(parseExchangeFileLink('case:/a.md')).toEqual(caseFile('a.md'))
    expect(parseExchangeFileLink('namespace:./a.md')).toEqual(namespaceFile('a.md'))
  })

  it('decodes the URL', () => {
    expect(parseExchangeFileLink('my%20doc.md')).toEqual(caseFile('my doc.md'))
  })

  it('strips a fragment and a query from the path', () => {
    expect(parseExchangeFileLink('docs/a.md#intro')).toEqual(caseFile('docs/a.md'))
    expect(parseExchangeFileLink('docs/a.md?x=1')).toEqual(caseFile('docs/a.md'))
    expect(parseExchangeFileLink('namespace:docs/a.md#intro')).toEqual(namespaceFile('docs/a.md'))
  })

  it.each([
    'https://x.y/a.md',
    'mailto:a@b.c',
    '//x/a.md',
    '/home?ns=1',
    '#person=42',
    '?q',
    'Case:docs/a.md',
    '',
    '  ',
  ])('is not an exchange link: %j', (href) => {
    expect(parseExchangeFileLink(href)).toBeNull()
  })

  it.each(['case:', 'namespace:', 'case:../x.md', 'a/../b.md', '%E0%A4%A', 'case:#top'])(
    'is an exchange link that cannot be opened: %j',
    (href) => {
      expect(parseExchangeFileLink(href)).toEqual({ ref: null })
    }
  )
})
