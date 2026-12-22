import { FIXED_INDEX, lint } from '../test-helpers'

const RULE = 'no-undefined-token'
const errors = (code: string, index: unknown = FIXED_INDEX) =>
  lint(code, RULE, index).filter((message) => message.ruleId === `design-tokens/${RULE}`)

describe('design-tokens/no-undefined-token', () => {
  describe('valid', () => {
    it('accepts a token from the index', () => {
      expect(errors('a { color: var(--color-text); }')).toHaveLength(0)
    })

    it('accepts a local variable declared in the same file', () => {
      expect(errors('a { --local: 1px; padding: var(--local); }')).toHaveLength(0)
    })

    it('accepts a token declared in a parent rule', () => {
      expect(errors('.card { --card-gap: 4px; .inner { margin: var(--card-gap); } }')).toHaveLength(0)
    })

    it('accepts Angular Material tokens through the allow-list prefixes', () => {
      expect(errors('a { size: var(--mat-icon-button-icon-size); }')).toHaveLength(0)
    })

    it('accepts a token bound by a template (present in the index)', () => {
      const index = { tokens: ['--presence-hue'], prefixes: [] }
      expect(errors('a { background: hsl(var(--presence-hue) 60% 45%); }', index)).toHaveLength(0)
    })

    it('skips SCSS interpolation, which cannot be resolved', () => {
      expect(errors('a { background: var(#{$color-var}); }')).toHaveLength(0)
    })

    it('checks a token with a fallback only on its name', () => {
      expect(errors('a { border-radius: var(--radius-md, 0); }')).toHaveLength(0)
    })
  })

  describe('invalid', () => {
    it('reports a missing token and names it', () => {
      const [message] = errors('a { box-shadow: var(--shadow-md); }')
      expect(message?.message).toContain('--shadow-md')
    })

    it('reports a missing token even when it has a fallback', () => {
      expect(errors('a { box-shadow: var(--shadow-md, 0 1px 2px black); }')).toHaveLength(1)
    })

    it('reports each missing token of a value', () => {
      expect(errors('a { margin: var(--a) var(--b) var(--color-text); }')).toHaveLength(2)
    })

    it('reports a legacy --mdc- token: Material 22 does not read it', () => {
      expect(errors('a { color: var(--mdc-text-button-label-text-color); }')).toHaveLength(1)
    })

    it('does not accept a prefix that is not allow-listed', () => {
      expect(errors('a { color: var(--matx-foo); }')).toHaveLength(1)
    })
  })
})
