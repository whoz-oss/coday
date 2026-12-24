import { Injectable, OnDestroy, signal } from '@angular/core'

/**
 * The one theme of every app (Coday client, AgentOS UI, Factory cockpit): the skin (variant) and the mode
 * (light / dark / follow the OS). `DsThemeService` is the only writer of `<html data-theme>`, where the skin tokens of
 * apps/client/src/app/styles/colors.scss are declared (`:root` / `:root[data-theme='<variant>-<mode>']`). The scope
 * contract of those tokens is in libs/agentos-ui/src/styles/_contract.scss.
 *
 * It lives in design-system, not in agentos-ui, because it has no dependency on the AgentOS barrel or on its API
 * client: the small apps (cockpits) can use it without pulling them in. agentos-ui reads it through its `THEME_PORT`.
 *
 * The choice is stored under `agentos.theme.variant` / `agentos.theme.mode`: the apps of the same origin share it.
 */

/** What a variant can actually render: light or dark (`system` is only a way to pick one of them). */
export type ResolvedThemeMode = 'light' | 'dark'

/** Supported color modes — light / dark / follow OS. */
export const THEME_MODES = ['light', 'dark', 'system'] as const
export type ThemeMode = (typeof THEME_MODES)[number]

/** One entry of the variant table. */
export interface ThemeVariantDefinition {
  readonly id: string
  readonly label: string
  readonly description: string
  /** Modes this variant can render. The first one is the fallback when the requested mode is not supported. */
  readonly modes: readonly ResolvedThemeMode[]
}

/**
 * Single source of truth for the theme variants (visual identity / skin), for every app. The `ThemeVariant` type, the
 * list of ids, the skin selectors (profile page, user menus, cockpit menu) and the mode locking all derive from this
 * table. The default variant is `DEFAULT_THEME_VARIANT`; the order here is only the display order.
 */
export const THEME_VARIANT_DEFINITIONS = [
  { id: 'whoz-oss', label: 'Whoz OSS', description: 'Bright blue, Roboto, rounded shapes', modes: ['light', 'dark'] },
  { id: 'industry', label: 'Industry', description: 'Steel blue, Barlow', modes: ['light', 'dark'] },
  { id: 'terminal', label: 'Terminal', description: 'CRT amber, JetBrains Mono', modes: ['light', 'dark'] },
] as const satisfies readonly ThemeVariantDefinition[]

export type ThemeVariant = (typeof THEME_VARIANT_DEFINITIONS)[number]['id']

/** The variant used when nothing (or an unknown id) is stored. Decided in WZ-36916 (strategy/ux.md): Whoz OSS. */
export const DEFAULT_THEME_VARIANT: ThemeVariant = 'whoz-oss'

/** Ids of the supported variants, derived from the table. */
export const THEME_VARIANTS: readonly ThemeVariant[] = THEME_VARIANT_DEFINITIONS.map((variant) => variant.id)

/**
 * Full theme state: variant (skin) × mode (light/dark/system) — what the user chose.
 * Maps to a `data-theme` attribute value through `resolveEffectiveMode`: no attribute for industry light (the base
 * CSS block), `"industry-dark"`, `"terminal-light"`, `"terminal-dark"`, `"whoz-oss-light"`, `"whoz-oss-dark"`.
 */
export interface ThemeState {
  variant: ThemeVariant
  mode: ThemeMode
}

export function isThemeVariant(value: unknown): value is ThemeVariant {
  return THEME_VARIANT_DEFINITIONS.some((variant) => variant.id === value)
}

export function isThemeMode(value: unknown): value is ThemeMode {
  return (THEME_MODES as readonly unknown[]).includes(value)
}

/** Definition of a variant; an unknown id falls back to the default variant. */
export function getThemeVariantDefinition(variant: string): ThemeVariantDefinition {
  return (
    THEME_VARIANT_DEFINITIONS.find((definition) => definition.id === variant) ??
    THEME_VARIANT_DEFINITIONS.find((definition) => definition.id === DEFAULT_THEME_VARIANT) ??
    THEME_VARIANT_DEFINITIONS[0]
  )
}

/** Whether the variant renders both light and dark, i.e. whether a light/dark switch makes sense for it. */
export function supportsModeSwitch(variant: string): boolean {
  return getThemeVariantDefinition(variant).modes.length > 1
}

/** Whether the variant honours this mode. `system` only makes sense for a variant that has both light and dark. */
export function isModeSupported(variant: string, mode: ThemeMode): boolean {
  const { modes } = getThemeVariantDefinition(variant)
  return mode === 'system' ? modes.length > 1 : modes.includes(mode)
}

/**
 * The mode actually rendered: the chosen mode (`system` resolved against the OS preference) when the variant supports
 * it, otherwise the first mode the variant supports. Pure: it never changes what the user chose.
 */
export function resolveEffectiveMode(variant: string, mode: ThemeMode, systemPrefersDark: boolean): ResolvedThemeMode {
  return resolveSupportedMode(getThemeVariantDefinition(variant).modes, mode, systemPrefersDark)
}

/**
 * The fallback rule behind `resolveEffectiveMode`, on an explicit list of supported modes, so that the guard stays
 * testable (and reusable) without a light-only variant in the table: the wanted mode when supported, otherwise the
 * first supported one.
 */
export function resolveSupportedMode(
  modes: readonly ResolvedThemeMode[],
  mode: ThemeMode,
  systemPrefersDark: boolean
): ResolvedThemeMode {
  const wanted: ResolvedThemeMode = mode === 'dark' || (mode === 'system' && systemPrefersDark) ? 'dark' : 'light'
  return modes.includes(wanted) ? wanted : (modes[0] ?? 'light')
}

/** Whether the OS currently prefers a dark color scheme. */
export function prefersDarkScheme(): boolean {
  return (
    typeof window !== 'undefined' &&
    typeof window.matchMedia === 'function' &&
    window.matchMedia('(prefers-color-scheme: dark)').matches
  )
}

/**
 * The mode after each one when cycling (light → dark → system → light). A total map rather than an index into an
 * array: with `noUncheckedIndexedAccess`, `array[i]` is `T | undefined`, a lookup in a Record over the union is not.
 */
const NEXT_MODE: Record<ThemeMode, ThemeMode> = { light: 'dark', dark: 'system', system: 'light' }

export function nextThemeMode(mode: ThemeMode): ThemeMode {
  return NEXT_MODE[mode]
}

/** `data-theme` of <html>: none for Industry light (the base CSS block), else `<variant>-<mode>`. */
export function themeAttribute(variant: string, mode: ResolvedThemeMode): string | null {
  return variant === 'industry' && mode === 'light' ? null : `${variant}-${mode}`
}

const STORAGE_KEY_VARIANT = 'agentos.theme.variant'
const STORAGE_KEY_MODE = 'agentos.theme.mode'
// Legacy key — migrated on first read.
const STORAGE_KEY_LEGACY = 'agentos.theme'

/**
 * Skin (variant) and mode (light / dark / follow the OS) of the whole app. Persists the choice, reflects the resolved
 * theme on `<html data-theme>`, mirrors the page background (`--color-bg`) into `<meta name="theme-color">` so the
 * browser / PWA bar matches the skin, and tracks the OS preference while in `system` mode.
 *
 * The stored choice is never rewritten to fit a variant: a light-only variant renders light whatever the stored mode,
 * and the user's mode comes back as soon as they switch to a variant that supports it.
 */
@Injectable({ providedIn: 'root' })
export class DsThemeService implements OnDestroy {
  private readonly _theme = signal<ThemeState>(this.readStored())
  readonly theme = this._theme.asReadonly()

  private readonly media =
    typeof window !== 'undefined' && typeof window.matchMedia === 'function'
      ? window.matchMedia('(prefers-color-scheme: dark)')
      : null

  private readonly onSystemChange = (): void => {
    if (this._theme().mode === 'system') this.apply(this._theme())
  }

  constructor() {
    this.apply(this._theme())
    this.media?.addEventListener('change', this.onSystemChange)
    // The skin tokens may not be applied yet (stylesheet still loading): read the background again once the page is
    // fully loaded, so the browser bar does not keep the value of the base skin.
    if (typeof document !== 'undefined' && document.readyState !== 'complete') {
      window.addEventListener('load', () => this.syncThemeColor(), { once: true })
    }
  }

  ngOnDestroy(): void {
    this.media?.removeEventListener('change', this.onSystemChange)
  }

  setTheme(state: ThemeState): void {
    this.set(state)
  }

  setVariant(variant: ThemeVariant): void {
    this.set({ ...this._theme(), variant })
  }

  setMode(mode: ThemeMode): void {
    this.set({ ...this._theme(), mode })
  }

  /** light → dark → system → light. */
  cycleMode(): void {
    this.setMode(nextThemeMode(this._theme().mode))
  }

  private set(state: ThemeState): void {
    this._theme.set(state)
    try {
      localStorage.setItem(STORAGE_KEY_VARIANT, state.variant)
      localStorage.setItem(STORAGE_KEY_MODE, state.mode)
    } catch {
      // localStorage may be unavailable: the theme still applies for the session.
    }
    this.apply(state)
  }

  private apply(state: ThemeState): void {
    if (typeof document === 'undefined' || !document.documentElement) return
    const effectiveMode = resolveEffectiveMode(state.variant, state.mode, this.media?.matches === true)
    const attr = themeAttribute(state.variant, effectiveMode)
    if (attr) document.documentElement.setAttribute('data-theme', attr)
    else document.documentElement.removeAttribute('data-theme')
    this.syncThemeColor()
  }

  /**
   * Mirrors the page background of the active skin into `<meta name="theme-color">`, when the page has one and the
   * skin tokens are loaded (otherwise the meta keeps its initial value).
   */
  private syncThemeColor(): void {
    const meta = document.querySelector('meta[name="theme-color"]')
    if (!meta) return
    const background = getComputedStyle(document.documentElement).getPropertyValue('--color-bg').trim()
    if (background) meta.setAttribute('content', background)
  }

  private readStored(): ThemeState {
    try {
      // Migrate legacy single-key storage (light/dark/system → default variant + mode): those users never chose a variant
      const legacy = localStorage.getItem(STORAGE_KEY_LEGACY)
      if (legacy && !localStorage.getItem(STORAGE_KEY_MODE)) {
        const mode: ThemeMode = isThemeMode(legacy) ? legacy : 'system'
        localStorage.setItem(STORAGE_KEY_MODE, mode)
        localStorage.setItem(STORAGE_KEY_VARIANT, DEFAULT_THEME_VARIANT)
        localStorage.removeItem(STORAGE_KEY_LEGACY)
        return { variant: DEFAULT_THEME_VARIANT, mode }
      }

      const storedVariant = localStorage.getItem(STORAGE_KEY_VARIANT)
      const storedMode = localStorage.getItem(STORAGE_KEY_MODE)
      return {
        variant: isThemeVariant(storedVariant) ? storedVariant : DEFAULT_THEME_VARIANT,
        mode: isThemeMode(storedMode) ? storedMode : 'system',
      }
    } catch {
      return { variant: DEFAULT_THEME_VARIANT, mode: 'system' }
    }
  }
}
