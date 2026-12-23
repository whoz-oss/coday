export {}

const { parseValue, findVarCalls, splitVarCall, containsVar, hasDynamicPart } = require('./value.cjs')

describe('value tokenizer', () => {
  it('parses functions, commas and words', () => {
    const nodes = parseValue('1px solid rgba(0, 0, 0, 0.1)')
    expect(nodes.map((node: any) => node.type)).toEqual(['word', 'word', 'function'])
    expect(nodes[2].name).toBe('rgba')
    expect(nodes[2].raw).toBe('rgba(0, 0, 0, 0.1)')
  })

  it('splits the token name and the fallback of var()', () => {
    const [call] = findVarCalls(parseValue('var(--a, 0 4px 14px rgba(0, 0, 0, 0.14))'))
    const { tokenName, fallback } = splitVarCall(call)
    expect(tokenName).toBe('--a')
    expect(fallback.map((node: any) => node.type)).toEqual(['word', 'word', 'word', 'function'])
  })

  it('has no fallback when there is no comma', () => {
    const [call] = findVarCalls(parseValue('var(--a)'))
    expect(splitVarCall(call)).toEqual({ tokenName: '--a', fallback: null })
  })

  it('finds nested var() calls', () => {
    expect(findVarCalls(parseValue('calc(var(--a) + var(--b, 2px))'))).toHaveLength(2)
  })

  it('detects var() and SCSS dynamic parts', () => {
    expect(containsVar(parseValue('hsl(var(--h) 60% 45%)'))).toBe(true)
    expect(containsVar(parseValue('hsl(10 60% 45%)'))).toBe(false)
    expect(hasDynamicPart(parseValue('rgba($c, 0.5)'))).toBe(true)
    expect(hasDynamicPart(parseValue('var(#{$name})'))).toBe(true)
  })

  it('survives strings, url() and unbalanced input', () => {
    expect(() => parseValue('url(data:image/svg+xml;base64,AAA) "a, (b" ((')).not.toThrow()
  })
})
