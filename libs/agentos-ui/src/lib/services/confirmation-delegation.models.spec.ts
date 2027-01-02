import {
  formatToolPatterns,
  isToolPattern,
  narrowsNamespaceList,
  parseToolPatterns,
} from './confirmation-delegation.models'

describe('confirmation delegation models', () => {
  describe('parseToolPatterns', () => {
    it('reads one pattern per line or per comma, trimmed, without blanks or duplicates', () => {
      expect(parseToolPatterns(' GITHUB__* \n\nFILES__writeFile, GITHUB__*,\n')).toEqual(['GITHUB__*', 'FILES__writeFile'])
    })

    it('reads an empty text as no pattern', () => {
      expect(parseToolPatterns('  \n ')).toEqual([])
    })

    it('round-trips with formatToolPatterns', () => {
      expect(parseToolPatterns(formatToolPatterns(['A__*', 'B__c']))).toEqual(['A__*', 'B__c'])
      expect(formatToolPatterns(undefined)).toBe('')
    })
  })

  describe('isToolPattern', () => {
    it.each(['GITHUB__*', 'FILES__writeFile', 'GOOGLE__gmail_draft_create'])('accepts %s', (pattern) => {
      expect(isToolPattern(pattern)).toBe(true)
    })

    it.each(['', 'GITHUB', 'GITHUB__', '__push', 'GIT*__push', 'GITHUB__pu*', 'GITHUB__ push'])(
      'refuses %j',
      (pattern) => {
        expect(isToolPattern(pattern)).toBe(false)
      }
    )
  })

  describe('narrowsNamespaceList', () => {
    it('lets a case list any tool when the namespace lists none', () => {
      expect(narrowsNamespaceList(['FILES__remove'], [])).toBe(true)
      expect(narrowsNamespaceList([], [])).toBe(true)
    })

    it('accepts a tool covered by an exact name or a wildcard of the namespace', () => {
      expect(narrowsNamespaceList(['GITHUB__push', 'FILES__writeFile'], ['GITHUB__*', 'FILES__writeFile'])).toBe(true)
    })

    it('refuses a tool the namespace does not list, and an empty case list under a restricted namespace', () => {
      expect(narrowsNamespaceList(['FILES__remove'], ['GITHUB__*'])).toBe(false)
      expect(narrowsNamespaceList([], ['GITHUB__*'])).toBe(false)
    })
  })
})
