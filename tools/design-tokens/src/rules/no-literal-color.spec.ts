import { lint } from '../test-helpers'

const RULE = 'no-literal-color'
const errors = (code: string) => lint(code, RULE).filter((message) => message.ruleId === `design-tokens/${RULE}`)

describe('design-tokens/no-literal-color', () => {
  describe('invalid', () => {
    it.each([
      ['a hex colour', 'a { color: #fff; }', '#fff'],
      ['a long hex colour', 'a { color: #34c759; }', '#34c759'],
      ['a hex colour with alpha', 'a { color: #34c75980; }', '#34c75980'],
      ['rgba()', 'a { background: rgba(0, 0, 0, .4); }', 'rgba(0, 0, 0, .4)'],
      ['a named colour', 'a { border-color: red; }', 'red'],
      ['a colour inside a shorthand', 'a { border: 1px solid #ccc; }', '#ccc'],
      ['a colour inside a gradient', 'a { background: linear-gradient(to right, red, blue); }', 'red'],
      ['a literal in a custom property outside the token sources', 'a { --x: #fff; }', '#fff'],
      ['a colour in a nested rule', 'a { &:hover { color: #000; } }', '#000'],
    ])('reports %s', (_name, code, color) => {
      const messages = errors(code)
      expect(messages.length).toBeGreaterThanOrEqual(1)
      expect(messages[0]?.message).toContain(color)
    })

    it('reports with a 1-based line and column', () => {
      const [message] = errors('a {\n  color: #fff;\n}')
      expect(message?.line).toBe(2)
      expect(message?.column).toBe(3)
    })
  })

  describe('valid', () => {
    it.each([
      ['a token', 'a { color: var(--color-text); }'],
      ['transparent', 'a { background: transparent; }'],
      ['currentColor', 'a { color: currentColor; }'],
      ['inherit', 'a { color: inherit; }'],
      ['a colour function fed by var()', 'a { border: 2px solid hsl(var(--h) 60% 45%); }'],
      ['a SCSS variable declaration', '$x: #fff;'],
      ['a SCSS variable used as a colour', 'a { color: rgba($c, 0.5); }'],
      ['a non-colour value', 'a { padding: 0 12px; margin: 0; }'],
      ['a font family named like a colour', "a { font-family: Georgia, 'Times New Roman', serif; }"],
      ['a literal inside a var() fallback (left to no-color-fallback)', 'a { color: var(--a, #fff); }'],
      ['url()', 'a { background: url(#fff) no-repeat; }'],
      ['interpolation', 'a { color: var(#{$name}); }'],
    ])('accepts %s', (_name, code) => {
      expect(errors(code)).toHaveLength(0)
    })
  })
})
