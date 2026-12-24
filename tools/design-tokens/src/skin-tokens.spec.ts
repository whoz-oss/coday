import * as path from 'node:path'

import type { ChildNode, Rule } from 'postcss'
import { parse } from 'postcss'
import { compile, Logger } from 'sass'

const REPO_ROOT = path.resolve(__dirname, '..', '..', '..')
const COLORS = path.join(REPO_ROOT, 'apps/client/src/app/styles/colors.scss')

/** Tokens that the `semantic-tokens` mixin of colors.scss must give to every skin x mode. */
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
  '--color-info-text',
  '--color-focus-ring',
  '--color-state-hover',
  '--color-state-pressed',
  '--color-state-selected',
  '--color-text-disabled',
  '--opacity-disabled',
]

/** The deprecated aliases removed by WZ-36987: no skin x mode may declare them any more. */
const REMOVED_ALIASES = ['--red', '--red-deep', '--red-bg', '--color-primary', '--color-primary-hover', '--color-border']

/** Canonical tokens that each skin block (or the base block, same element) must define. */
const CANONICAL_TOKENS = [
  '--color-error',
  '--color-error-strong',
  '--color-error-bg',
  '--color-accent',
  '--color-accent-hover',
  '--color-divider',
  '--color-document-bg',
  '--color-text-on-accent',
  '--font-code',
]

/** Text tones that the Factory cockpit reads on the page background (WZ-36920): each must be readable (AA). */
const COCKPIT_TEXT_TONES = [
  '--status-success-text',
  '--status-waiting-text',
  '--color-error-strong',
  '--color-text-secondary',
  '--color-accent-700',
  '--color-info-text',
]

/**
 * The seven tones of `ds-status` (WZ-36926): the token of the fill (border and 12 % tint) and the token of the text,
 * as written in status.component.scss.
 */
const STATUS_TONES: Record<string, { fill: string; text: string }> = {
  running: { fill: '--status-running-color', text: '--status-running-text' },
  waiting: { fill: '--status-waiting-color', text: '--status-waiting-text' },
  blocked: { fill: '--status-blocked-color', text: '--status-blocked-text' },
  failed: { fill: '--status-failed-color', text: '--status-failed-text' },
  success: { fill: '--status-success-color', text: '--status-success-text' },
  paused: { fill: '--status-paused-color', text: '--status-paused-text' },
  neutral: { fill: '--color-neutral-500', text: '--color-text-secondary' },
}

/**
 * The four tinted tones of `ds-notice` (WZ-36928): the token of the fill (border and 12 % tint) and the token of the text,
 * as written in notice.component.scss. The info text is the body text: the info hue is the tint, the border and the icon
 * (`--color-info-text` is under 4.5:1 on an info tint in Industry light and Terminal light). The neutral tone has no tint:
 * its text is `--color-text` on the page.
 */
const NOTICE_TONES: Record<string, { fill: string; text: string }> = {
  error: { fill: '--color-error', text: '--color-error-strong' },
  warning: { fill: '--color-warning', text: '--status-waiting-text' },
  success: { fill: '--color-success', text: '--status-success-text' },
  info: { fill: '--color-info', text: '--color-text' },
}

const NEUTRAL = 'var(--color-neutral-900)'
const INVERSE = 'var(--color-text-inverse)'

interface Scope {
  /** The skin is declared on the root element (colors.scss scope contract, WZ-36921). */
  selector: string
  /** Value of the three text-on-colour tokens declared by that very rule (plan 5.1 table). */
  textOn: { success: string; warning: string; error: string }
  /** Only the base block (:root, Industry light) declares the `semantic-tokens` mixin; every skin block shares its element. */
  ownMixins: boolean
  /** Documented exception: the text on the error fill is below 4.5:1 (large text and icons only), minimum 3:1. */
  errorBelowAA: boolean
}

const SCOPES: Record<string, Scope> = {
  'industry light': {
    selector: ':root',
    textOn: { success: NEUTRAL, warning: NEUTRAL, error: INVERSE },
    ownMixins: true,
    errorBelowAA: true,
  },
  'industry dark': {
    selector: ":root[data-theme='industry-dark']",
    textOn: { success: INVERSE, warning: INVERSE, error: INVERSE },
    ownMixins: false,
    errorBelowAA: false,
  },
  'terminal light': {
    selector: ":root[data-theme='terminal-light']",
    textOn: { success: NEUTRAL, warning: NEUTRAL, error: INVERSE },
    ownMixins: false,
    errorBelowAA: true,
  },
  'terminal dark': {
    selector: ":root[data-theme='terminal-dark']",
    textOn: { success: INVERSE, warning: INVERSE, error: INVERSE },
    ownMixins: false,
    errorBelowAA: false,
  },
  'whoz-oss light': {
    selector: ":root[data-theme='whoz-oss-light']",
    textOn: { success: NEUTRAL, warning: NEUTRAL, error: INVERSE },
    ownMixins: false,
    errorBelowAA: false,
  },
  'whoz-oss dark': {
    selector: ":root[data-theme='whoz-oss-dark']",
    textOn: { success: INVERSE, warning: INVERSE, error: INVERSE },
    ownMixins: false,
    errorBelowAA: false,
  },
}

/**
 * The base block is `:root` (Industry light); every skin block is on the same element.
 */
const BASE_SELECTOR = ':root'

type Declarations = Map<string, string>
interface CompiledRule {
  selectors: string[]
  decls: Declarations
}

/** Quotes of attribute selectors are not significant (Sass may print either form): compare without them. */
const normalise = (selector: string): string => selector.replace(/["']/g, '').trim()

/** Custom properties declared by every rule that has `selector` among its selectors. */
function declarationsOf(rules: CompiledRule[], selector: string): Declarations {
  const found: Declarations = new Map()
  for (const rule of rules) {
    if (rule.selectors.includes(normalise(selector))) rule.decls.forEach((value, prop) => found.set(prop, value))
  }
  return found
}

/** `color-mix(in srgb, var(--a) N%, var(--b))`, the second percentage being optional. `transparent` is out of scope. */
const COLOR_MIX =
  /^color-mix\(\s*in srgb\s*,\s*var\((--[\w-]+)\)\s+([\d.]+)%\s*,\s*var\((--[\w-]+)\)(?:\s+([\d.]+)%)?\s*\)$/

/** The three 8-bit channels of an sRGB hex colour (#rgb or #rrggbb). */
function channels(hex: string): [number, number, number] {
  let digits = hex.replace('#', '')
  if (digits.length === 3) digits = digits.replace(/./g, (c) => c + c)
  if (!/^[0-9a-fA-F]{6}$/.test(digits)) throw new Error(`not a hex colour: ${hex}`)
  return [parseInt(digits.slice(0, 2), 16), parseInt(digits.slice(2, 4), 16), parseInt(digits.slice(4, 6), 16)]
}

/** Follows `var(--x)` and `color-mix(in srgb, ...)` in the scope (own rule first, then the base rule: same element). */
function resolve(token: string, own: Declarations, base: Declarations, depth = 0): string {
  const value = own.get(token) ?? base.get(token)
  if (value === undefined) throw new Error(`${token} is not declared in the scope`)
  if (depth > 10) throw new Error(`${token}: var() chain too long`)
  const reference = /^var\((--[\w-]+)\)$/.exec(value.trim())
  if (reference) {
    const name = reference[1]
    if (!name) throw new Error(`${token}: unreadable var() reference in "${value}"`)
    return resolve(name, own, base, depth + 1)
  }
  const mix = COLOR_MIX.exec(value.trim())
  if (mix) {
    const [, first, firstPercent, second, secondPercent] = mix
    if (!first || !firstPercent || !second) throw new Error(`${token}: unreadable color-mix in "${value}"`)
    const weight = parseFloat(firstPercent) / 100
    if (secondPercent !== undefined && Math.abs(parseFloat(secondPercent) / 100 + weight - 1) > 1e-9) {
      throw new Error(`${token}: the two percentages of "${value}" must add up to 100%`)
    }
    const a = channels(resolve(first, own, base, depth + 1))
    const b = channels(resolve(second, own, base, depth + 1))
    const mixed = a.map((channel, index) => Math.round(channel * weight + (b[index] ?? 0) * (1 - weight)))
    return `#${mixed.map((channel) => channel.toString(16).padStart(2, '0')).join('')}`
  }
  return value.trim()
}

/**
 * `weight` of `foreground` painted over `background`, per sRGB channel: the same as `color-mix(in srgb, C <weight>%,
 * transparent)` laid on that background.
 */
function tint(foreground: string, background: string, weight: number): string {
  const fg = channels(foreground)
  const bg = channels(background)
  const mixed = fg.map((channel, index) => Math.round(channel * weight + (bg[index] ?? 0) * (1 - weight)))
  return `#${mixed.map((channel) => channel.toString(16).padStart(2, '0')).join('')}`
}

/** WCAG 2 relative luminance of an sRGB hex colour (#rgb or #rrggbb). */
function luminance(hex: string): number {
  let digits = hex.replace('#', '')
  if (digits.length === 3) digits = digits.replace(/./g, (c) => c + c)
  if (!/^[0-9a-fA-F]{6}$/.test(digits)) throw new Error(`not a hex colour: ${hex}`)
  const channel = (start: number): number => {
    const component = parseInt(digits.slice(start, start + 2), 16) / 255
    return component <= 0.03928 ? component / 12.92 : Math.pow((component + 0.055) / 1.055, 2.4)
  }
  return 0.2126 * channel(0) + 0.7152 * channel(2) + 0.0722 * channel(4)
}

/** WCAG 2 contrast ratio, (L1 + 0.05) / (L2 + 0.05) with L1 the lighter. */
function contrast(foreground: string, background: string): number {
  const a = luminance(foreground)
  const b = luminance(background)
  return (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05)
}

describe('skin token resolution (colors.scss)', () => {
  let rules: CompiledRule[]

  beforeAll(() => {
    const { css } = compile(COLORS, { loadPaths: [REPO_ROOT], logger: Logger.silent })
    rules = []
    parse(css).walkRules((rule: Rule) => {
      const decls: Declarations = new Map()
      rule.each((node: ChildNode) => {
        if (node.type === 'decl' && node.prop.startsWith('--')) decls.set(node.prop, node.value)
      })
      rules.push({ selectors: rule.selectors.map(normalise), decls })
    })
  })

  describe.each(Object.entries(SCOPES))('%s', (_name, scope) => {
    // Same-element resolution: a scope is its own rule plus the base :root rule (same element).
    const own = (): Declarations => declarationsOf(rules, scope.selector)
    const scopeTokens = (): Declarations => new Map([...declarationsOf(rules, BASE_SELECTOR), ...own()])

    it('has a rule of its own', () => {
      expect(own().size).toBeGreaterThan(0)
    })

    it.each(MIXIN_TOKENS)('defines %s', (token) => {
      expect(scopeTokens().has(token)).toBe(true)
    })

    it.each(CANONICAL_TOKENS)('defines the canonical %s', (token) => {
      expect(scopeTokens().has(token)).toBe(true)
    })

    it('declares none of the removed aliases', () => {
      for (const alias of REMOVED_ALIASES) expect(scopeTokens().has(alias)).toBe(false)
    })

    // Only the base block carries the mixin: every skin block is on the same element (the root).
    if (scope.ownMixins) {
      it.each(MIXIN_TOKENS)('declares %s in its own rule', (token) => {
        expect(own().has(token)).toBe(true)
      })
    }

    it('declares the three text-on-colour tokens in its own rule, with the planned value', () => {
      expect(own().get('--color-text-on-success')).toBe(scope.textOn.success)
      expect(own().get('--color-text-on-warning')).toBe(scope.textOn.warning)
      expect(own().get('--color-text-on-error')).toBe(scope.textOn.error)
    })

    describe('contrast (WCAG 2)', () => {
      const ratio = (text: string, fill: string): number => {
        const base = declarationsOf(rules, BASE_SELECTOR)
        const ownRule = own()
        return contrast(resolve(text, ownRule, base), resolve(fill, ownRule, base))
      }

      it.each(COCKPIT_TEXT_TONES)('%s is at least 4.5:1 on --color-bg (text tone read by the cockpit)', (tone) => {
        expect(ratio(tone, '--color-bg')).toBeGreaterThanOrEqual(4.5)
      })

      describe('status tones (ds-status)', () => {
        const page = (): string => {
          const base = declarationsOf(rules, BASE_SELECTOR)
          return resolve('--color-bg', own(), base)
        }
        const colour = (token: string): string => resolve(token, own(), declarationsOf(rules, BASE_SELECTOR))

        it.each(Object.entries(STATUS_TONES))('%s text is at least 4.5:1 on the page background', (_tone, tokens) => {
          expect(contrast(colour(tokens.text), page())).toBeGreaterThanOrEqual(4.5)
        })

        it.each(Object.entries(STATUS_TONES))('%s text is at least 4.5:1 on its own 12 % tint', (_tone, tokens) => {
          const background = tint(colour(tokens.fill), page(), 0.12)
          expect(contrast(colour(tokens.text), background)).toBeGreaterThanOrEqual(4.5)
        })

        it('the ds-tag warning text (waiting text) is at least 4.5:1 on the 14 % warning tint', () => {
          const background = tint(colour('--color-warning'), page(), 0.14)
          expect(contrast(colour('--status-waiting-text'), background)).toBeGreaterThanOrEqual(4.5)
        })

        it('the ds-tag outline text (--color-accent-700) is at least 4.5:1 on the page background', () => {
          expect(contrast(colour('--color-accent-700'), page())).toBeGreaterThanOrEqual(4.5)
        })
      })

      describe('notice tones (ds-notice)', () => {
        const page = (): string => resolve('--color-bg', own(), declarationsOf(rules, BASE_SELECTOR))
        const colour = (token: string): string => resolve(token, own(), declarationsOf(rules, BASE_SELECTOR))

        it.each(Object.entries(NOTICE_TONES))('%s text is at least 4.5:1 on the page background', (_tone, tokens) => {
          expect(contrast(colour(tokens.text), page())).toBeGreaterThanOrEqual(4.5)
        })

        it.each(Object.entries(NOTICE_TONES))('%s text is at least 4.5:1 on its own 12 % tint', (_tone, tokens) => {
          const background = tint(colour(tokens.fill), page(), 0.12)
          expect(contrast(colour(tokens.text), background)).toBeGreaterThanOrEqual(4.5)
        })

        it('neutral text (--color-text) is at least 4.5:1 on the page background', () => {
          expect(contrast(colour('--color-text'), page())).toBeGreaterThanOrEqual(4.5)
        })
      })

      it('text on success is at least 4.5:1 on --color-success', () => {
        expect(ratio('--color-text-on-success', '--color-success')).toBeGreaterThanOrEqual(4.5)
      })

      it('text on warning is at least 4.5:1 on --color-warning', () => {
        expect(ratio('--color-text-on-warning', '--color-warning')).toBeGreaterThanOrEqual(4.5)
      })

      it(
        scope.errorBelowAA
          ? 'text on error is at least 3:1 on --color-error (documented exception: large text and icons only)'
          : 'text on error is at least 4.5:1 on --color-error',
        () => {
          expect(ratio('--color-text-on-error', '--color-error')).toBeGreaterThanOrEqual(scope.errorBelowAA ? 3 : 4.5)
        }
      )
    })
  })

  describe('scope contract', () => {
    const selectors = (): string[] => rules.flatMap((rule) => rule.selectors)

    it('has no rule scoped on agentos-shell or on .ds-kebab-panel', () => {
      expect(selectors().filter((selector) => /agentos-shell|ds-kebab-panel/.test(selector))).toEqual([])
    })

    it('declares every skin on the root, never on html', () => {
      expect(selectors().filter((selector) => /^html\b/.test(selector))).toEqual([])
      for (const scope of Object.values(SCOPES)) {
        expect(selectors()).toContain(normalise(scope.selector))
      }
    })

    it('declares no --glass-* token', () => {
      const glass = rules.flatMap((rule) => [...rule.decls.keys()]).filter((prop) => prop.startsWith('--glass-'))
      expect(glass).toEqual([])
    })

    it('declares every rule on the root', () => {
      expect(selectors().filter((selector) => !selector.startsWith(':root'))).toEqual([])
    })
  })
})
