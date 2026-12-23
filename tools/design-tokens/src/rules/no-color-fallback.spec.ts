import { lint } from '../test-helpers'

const RULE = 'no-color-fallback'
const errors = (code: string) => lint(code, RULE).filter((message) => message.ruleId === `design-tokens/${RULE}`)

describe('design-tokens/no-color-fallback', () => {
  describe('invalid', () => {
    it.each([
      ['a hex fallback', 'a { color: var(--a, #34c759); }', '#34c759'],
      ['an rgba fallback', 'a { color: var(--a, rgba(0, 0, 0, .1)); }', 'rgba(0, 0, 0, .1)'],
      [
        'a colour inside a shadow fallback',
        'a { box-shadow: var(--a, 0 4px 14px rgba(0, 0, 0, .14)); }',
        'rgba(0, 0, 0, .14)',
      ],
      ['a named colour fallback', 'a { color: var(--a, red); }', 'red'],
      ['a nested var() with a colour fallback', 'a { color: var(--a, var(--b, #fff)); }', '#fff'],
    ])('reports %s', (_name, code, color) => {
      const messages = errors(code)
      expect(messages).toHaveLength(1)
      expect(messages[0]?.message).toContain(color)
    })
  })

  describe('valid', () => {
    it.each([
      ['a zero fallback', 'a { border-radius: var(--radius-md, 0); }'],
      ['a length fallback', 'a { padding: var(--space, 12px); }'],
      ['a font stack fallback', 'a { font-family: var(--font-mono, ui-monospace, monospace); }'],
      ['no fallback', 'a { color: var(--color-text); }'],
      ['a token as fallback', 'a { color: var(--a, var(--b)); }'],
      ['interpolation', 'a { color: var(#{$name}); }'],
    ])('accepts %s', (_name, code) => {
      expect(errors(code)).toHaveLength(0)
    })
  })
})
