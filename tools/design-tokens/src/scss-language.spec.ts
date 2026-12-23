import { lint } from './test-helpers'

const RULE = 'no-literal-color'
const run = (code: string) => lint(code, RULE)

describe('scss language', () => {
  it('parses modern SCSS without a parsing error', () => {
    const code = [
      "@use 'sass:map';",
      '$gap: 4px;',
      '@mixin pad($n) { padding: $n; }',
      '@media #{$query} and (min-width: 1px) { a { color: var(--x); } }',
      '.card { &__title { @include pad($gap); } .inner & { margin: 0; } }',
      '// a line comment',
    ].join('\n')
    expect(run(code)).toEqual([])
  })

  it('returns a fatal parsing error for broken input', () => {
    const messages = run('a { color: red;')
    expect(messages.some((message) => message.fatal)).toBe(true)
  })

  it('reports 1-based locations, with an end', () => {
    const [message] = run('a {\n  color: #fff;\n}')
    expect(message).toMatchObject({ line: 2, column: 3, endLine: 2 })
  })

  describe('justified exceptions', () => {
    it('suppresses one report with eslint-disable-next-line and a justification', () => {
      const code = [
        'a {',
        '  /* eslint-disable-next-line design-tokens/no-literal-color -- brand colour of a third party */',
        '  color: #fff;',
        '  background: #000;',
        '}',
      ].join('\n')
      const messages = run(code)
      expect(messages).toHaveLength(1)
      expect(messages[0]?.line).toBe(4)
    })

    it('suppresses the report on the same line with eslint-disable-line', () => {
      const code = 'a { color: #fff; /* eslint-disable-line design-tokens/no-literal-color -- exported for a PDF */ }'
      expect(run(code)).toEqual([])
    })

    it('supports a block disable and enable', () => {
      const code = [
        '/* eslint-disable design-tokens/no-literal-color -- legacy block */',
        'a { color: #fff; }',
        '/* eslint-enable design-tokens/no-literal-color */',
        'b { color: #000; }',
      ].join('\n')
      const messages = run(code)
      expect(messages).toHaveLength(1)
      expect(messages[0]?.line).toBe(4)
    })

    it('rejects a disable directive that has no justification', () => {
      const code = [
        'a {',
        '  /* eslint-disable-next-line design-tokens/no-literal-color */',
        '  color: #fff;',
        '}',
      ].join('\n')
      const messages = run(code)
      expect(messages.some((message) => message.message.includes('needs a justification'))).toBe(true)
    })
  })
})
