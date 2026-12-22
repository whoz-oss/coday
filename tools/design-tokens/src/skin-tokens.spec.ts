import * as path from 'node:path'

const postcss = require('postcss')
const sass = require('sass')

const REPO_ROOT = path.resolve(__dirname, '..', '..', '..')
const COLORS = path.join(REPO_ROOT, 'apps/client/src/app/styles/colors.scss')

/** Tokens that the two mixins of colors.scss (semantic-tokens, deprecated-aliases) must give to every skin x mode. */
const MIXIN_TOKENS = [
  '--status-running-color',
  '--status-running-text',
  '--status-running-bg',
  '--status-waiting-color',
  '--status-waiting-text',
  '--status-waiting-bg',
  '--status-blocked-color',
  '--status-blocked-text',
  '--status-blocked-bg',
  '--status-failed-color',
  '--status-failed-text',
  '--status-failed-bg',
  '--status-success-color',
  '--status-success-text',
  '--status-success-bg',
  '--status-paused-color',
  '--status-paused-text',
  '--status-paused-bg',
  '--color-warning-bg',
  '--color-focus-ring',
  '--color-state-hover',
  '--color-state-pressed',
  '--color-state-selected',
  '--color-text-disabled',
  '--opacity-disabled',
  '--color-text-on-success',
  '--color-text-on-warning',
  '--color-text-on-error',
  '--red',
  '--red-deep',
  '--red-bg',
  '--color-primary',
  '--color-primary-hover',
  '--color-border',
]

/** Canonical tokens that each skin block (or the base block, same element) must define. */
const CANONICAL_TOKENS = [
  '--color-error',
  '--color-error-strong',
  '--color-error-bg',
  '--color-accent',
  '--color-accent-hover',
  '--color-divider',
  '--color-text-on-accent',
  '--font-code',
]

/** The six skin x mode scopes: the exact selector of the rule that carries the palette of the skin. */
const SCOPES: Record<string, string> = {
  'industry light': 'agentos-shell',
  'industry dark': "agentos-shell[data-theme='industry-dark']",
  'terminal light': "agentos-shell[data-theme='terminal-light']",
  'terminal dark': "agentos-shell[data-theme='terminal-dark']",
  'whoz-oss light': "agentos-shell[data-theme='whoz-oss-light']",
  'whoz-oss dark': "agentos-shell[data-theme='whoz-oss-dark']",
}

const BASE_SELECTOR = 'agentos-shell'
const OVERLAY_SELECTORS = [
  "[data-theme='whoz-oss-light'] .ds-kebab-panel",
  "[data-theme='whoz-oss-dark'] .ds-kebab-panel",
]

type Declarations = Map<string, string>

/** Quotes of attribute selectors are not significant (Sass may print either form): compare without them. */
const normalise = (selector: string): string => selector.replace(/["']/g, '').trim()

/** Custom properties declared by every rule that has `selector` among its selectors. */
function declarationsOf(rules: { selectors: string[]; decls: Declarations }[], selector: string): Declarations {
  const found: Declarations = new Map()
  for (const rule of rules) {
    if (rule.selectors.includes(normalise(selector))) rule.decls.forEach((value, prop) => found.set(prop, value))
  }
  return found
}

describe('skin token resolution (colors.scss)', () => {
  let rules: { selectors: string[]; decls: Declarations }[]

  beforeAll(() => {
    const { css } = sass.compile(COLORS, { loadPaths: [REPO_ROOT], logger: sass.Logger.silent })
    rules = []
    postcss.parse(css).walkRules((rule: any) => {
      const decls: Declarations = new Map()
      rule.each((node: any) => {
        if (node.type === 'decl' && node.prop.startsWith('--')) decls.set(node.prop, node.value)
      })
      const selectors = (rule.selectors as string[]).map(normalise)
      rules.push({ selectors, decls })
    })
  })

  describe.each(Object.entries(SCOPES))('%s', (_name, selector) => {
    // Same-element resolution: the scope is its own rule plus the base agentos-shell rule (same element).
    const scopeTokens = (): Declarations =>
      new Map([...declarationsOf(rules, BASE_SELECTOR), ...declarationsOf(rules, selector)])

    it('has a rule of its own', () => {
      expect(declarationsOf(rules, selector).size).toBeGreaterThan(0)
    })

    it.each(MIXIN_TOKENS)('defines %s', (token) => {
      expect(scopeTokens().has(token)).toBe(true)
    })

    it.each(CANONICAL_TOKENS)('defines the canonical %s', (token) => {
      expect(scopeTokens().has(token)).toBe(true)
    })

    it('declares the deprecated --red as an alias only, never a literal', () => {
      const own = declarationsOf(rules, selector)
      const value = own.get('--red')
      if (value !== undefined) expect(value).toMatch(/^var\(/)
      expect(scopeTokens().get('--red')).toMatch(/^var\(--color-error\)$/)
    })
  })

  describe.each(OVERLAY_SELECTORS)('overlay scope %s', (selector) => {
    it('declares --red and --status-running-color for the CDK panels outside agentos-shell', () => {
      const own = declarationsOf(rules, selector)
      expect(own.has('--red')).toBe(true)
      expect(own.has('--status-running-color')).toBe(true)
    })
  })
})
