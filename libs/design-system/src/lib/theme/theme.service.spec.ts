import {
  DEFAULT_THEME_VARIANT,
  DsThemeService,
  getThemeVariantDefinition,
  isModeSupported,
  isThemeMode,
  isThemeVariant,
  nextThemeMode,
  resolveEffectiveMode,
  ResolvedThemeMode,
  resolveSupportedMode,
  supportsModeSwitch,
  THEME_MODES,
  THEME_VARIANT_DEFINITIONS,
  THEME_VARIANTS,
  ThemeMode,
  themeAttribute,
} from './theme.service'

describe('DsThemeService', () => {
  const STORAGE_KEY_VARIANT = 'agentos.theme.variant'
  const STORAGE_KEY_MODE = 'agentos.theme.mode'
  const STORAGE_KEY_LEGACY = 'agentos.theme'

  let systemListeners: Array<() => void>
  let addSpy: jest.Mock
  let removeSpy: jest.Mock

  const mockMatchMedia = (initialMatches: boolean): { setMatches: (value: boolean) => void } => {
    systemListeners = []
    addSpy = jest.fn((_type: string, listener: () => void) => systemListeners.push(listener))
    removeSpy = jest.fn()
    const state = { matches: initialMatches }
    Object.defineProperty(window, 'matchMedia', {
      configurable: true,
      writable: true,
      value: jest.fn().mockImplementation((query: string) => ({
        get matches() {
          return state.matches
        },
        media: query,
        addEventListener: addSpy,
        removeEventListener: removeSpy,
      })),
    })
    return { setMatches: (value: boolean) => (state.matches = value) }
  }

  const dataTheme = (): string | null => document.documentElement.getAttribute('data-theme')

  beforeEach(() => {
    jest.restoreAllMocks()
    localStorage.clear()
    document.documentElement.removeAttribute('data-theme')
    mockMatchMedia(false)
  })

  describe('initial state', () => {
    it('defaults to whoz-oss / system: whoz-oss-light when the OS prefers light', () => {
      const service = new DsThemeService()
      expect(service.theme()).toEqual({ variant: 'whoz-oss', mode: 'system' })
      expect(dataTheme()).toBe('whoz-oss-light')
    })

    it('defaults to whoz-oss-dark when nothing is stored and the OS prefers dark', () => {
      mockMatchMedia(true)
      const service = new DsThemeService()
      expect(service.theme()).toEqual({ variant: 'whoz-oss', mode: 'system' })
      expect(dataTheme()).toBe('whoz-oss-dark')
    })

    it('reads and applies the stored choice on init', () => {
      localStorage.setItem(STORAGE_KEY_VARIANT, 'terminal')
      localStorage.setItem(STORAGE_KEY_MODE, 'dark')

      const service = new DsThemeService()

      expect(service.theme()).toEqual({ variant: 'terminal', mode: 'dark' })
      expect(dataTheme()).toBe('terminal-dark')
    })

    it('keeps a stored industry / light choice: no attribute, the user is not moved to the new default', () => {
      localStorage.setItem(STORAGE_KEY_VARIANT, 'industry')
      localStorage.setItem(STORAGE_KEY_MODE, 'light')

      const service = new DsThemeService()

      expect(service.theme()).toEqual({ variant: 'industry', mode: 'light' })
      expect(document.documentElement.hasAttribute('data-theme')).toBe(false)
    })

    it('falls back to whoz-oss / system for unknown stored values', () => {
      localStorage.setItem(STORAGE_KEY_VARIANT, 'rainbow')
      localStorage.setItem(STORAGE_KEY_MODE, 'ultraviolet')

      expect(new DsThemeService().theme()).toEqual({ variant: 'whoz-oss', mode: 'system' })
    })

    it('falls back to whoz-oss for an unknown stored variant, keeping a valid stored mode', () => {
      localStorage.setItem(STORAGE_KEY_VARIANT, 'rainbow')
      localStorage.setItem(STORAGE_KEY_MODE, 'dark')

      const service = new DsThemeService()

      expect(service.theme()).toEqual({ variant: 'whoz-oss', mode: 'dark' })
      expect(dataTheme()).toBe('whoz-oss-dark')
    })

    it('falls back to the default state, still applied, when localStorage is unavailable', () => {
      jest.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
        throw new Error('denied')
      })

      const service = new DsThemeService()

      expect(service.theme()).toEqual({ variant: 'whoz-oss', mode: 'system' })
      expect(dataTheme()).toBe('whoz-oss-light')
    })

    it('migrates the legacy single-key storage to the variant and mode keys, on the default variant', () => {
      localStorage.setItem(STORAGE_KEY_LEGACY, 'dark')

      const service = new DsThemeService()

      expect(service.theme()).toEqual({ variant: 'whoz-oss', mode: 'dark' })
      expect(localStorage.getItem(STORAGE_KEY_LEGACY)).toBeNull()
      expect(localStorage.getItem(STORAGE_KEY_MODE)).toBe('dark')
      expect(localStorage.getItem(STORAGE_KEY_VARIANT)).toBe('whoz-oss')
      expect(dataTheme()).toBe('whoz-oss-dark')
    })

    it('migrates an unknown legacy value to the system mode', () => {
      localStorage.setItem(STORAGE_KEY_LEGACY, 'sepia')

      expect(new DsThemeService().theme()).toEqual({ variant: 'whoz-oss', mode: 'system' })
      expect(localStorage.getItem(STORAGE_KEY_MODE)).toBe('system')
    })

    it('does not migrate the legacy key when a mode is already stored', () => {
      localStorage.setItem(STORAGE_KEY_LEGACY, 'dark')
      localStorage.setItem(STORAGE_KEY_VARIANT, 'terminal')
      localStorage.setItem(STORAGE_KEY_MODE, 'light')

      expect(new DsThemeService().theme()).toEqual({ variant: 'terminal', mode: 'light' })
    })
  })

  describe('changes', () => {
    it('sets no attribute for industry light and `<variant>-<mode>` otherwise (the six values)', () => {
      const service = new DsThemeService()

      service.setTheme({ variant: 'industry', mode: 'light' })
      expect(dataTheme()).toBeNull()

      service.setMode('dark')
      expect(dataTheme()).toBe('industry-dark')

      service.setVariant('terminal')
      expect(dataTheme()).toBe('terminal-dark')

      service.setMode('light')
      expect(dataTheme()).toBe('terminal-light')

      service.setVariant('whoz-oss')
      expect(dataTheme()).toBe('whoz-oss-light')

      service.setMode('dark')
      expect(dataTheme()).toBe('whoz-oss-dark')

      service.setVariant('industry')
      service.setMode('light')
      expect(dataTheme()).toBeNull()
    })

    it('reflects changes on the theme signal', () => {
      const service = new DsThemeService()

      service.setTheme({ variant: 'terminal', mode: 'dark' })

      expect(service.theme()).toEqual({ variant: 'terminal', mode: 'dark' })
    })

    it('cycles light → dark → system → light', () => {
      const service = new DsThemeService()
      service.setMode('light')

      const seen: string[] = []
      for (let i = 0; i < 4; i++) {
        service.cycleMode()
        seen.push(service.theme().mode)
      }

      expect(seen).toEqual(['dark', 'system', 'light', 'dark'])
    })

    it('persists the choice under the shared keys', () => {
      const service = new DsThemeService()
      service.setVariant('terminal')
      service.setMode('dark')

      expect(localStorage.getItem(STORAGE_KEY_VARIANT)).toBe('terminal')
      expect(localStorage.getItem(STORAGE_KEY_MODE)).toBe('dark')
    })

    it('still applies the theme for the session when localStorage cannot be written', () => {
      const service = new DsThemeService()
      jest.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
        throw new Error('quota')
      })

      service.setTheme({ variant: 'terminal', mode: 'dark' })

      expect(service.theme()).toEqual({ variant: 'terminal', mode: 'dark' })
      expect(dataTheme()).toBe('terminal-dark')
    })

    it('keeps the stored mode untouched across variant changes', () => {
      const service = new DsThemeService()
      service.setTheme({ variant: 'industry', mode: 'dark' })
      expect(dataTheme()).toBe('industry-dark')

      service.setVariant('whoz-oss')
      expect(dataTheme()).toBe('whoz-oss-dark')
      expect(localStorage.getItem(STORAGE_KEY_MODE)).toBe('dark')

      service.setVariant('industry')
      expect(dataTheme()).toBe('industry-dark')
      expect(localStorage.getItem(STORAGE_KEY_MODE)).toBe('dark')
    })
  })

  describe('system mode', () => {
    it('follows the OS, including when it changes', () => {
      const media = mockMatchMedia(true)
      const service = new DsThemeService()
      service.setTheme({ variant: 'industry', mode: 'system' })
      expect(dataTheme()).toBe('industry-dark')

      media.setMatches(false)
      systemListeners.forEach((listener) => listener())
      expect(dataTheme()).toBeNull()

      service.setVariant('terminal')
      expect(dataTheme()).toBe('terminal-light')

      media.setMatches(true)
      systemListeners.forEach((listener) => listener())
      expect(dataTheme()).toBe('terminal-dark')
    })

    it('resolves whoz-oss + system against the OS preference', () => {
      mockMatchMedia(true)
      new DsThemeService().setTheme({ variant: 'whoz-oss', mode: 'system' })
      expect(dataTheme()).toBe('whoz-oss-dark')

      mockMatchMedia(false)
      new DsThemeService().setTheme({ variant: 'whoz-oss', mode: 'system' })
      expect(dataTheme()).toBe('whoz-oss-light')
    })

    it('ignores OS changes when the mode is not system', () => {
      const media = mockMatchMedia(false)
      const service = new DsThemeService()
      service.setTheme({ variant: 'industry', mode: 'light' })

      media.setMatches(true)
      systemListeners.forEach((listener) => listener())

      expect(dataTheme()).toBeNull()
    })

    it('removes the very listener it added on destroy', () => {
      const service = new DsThemeService()
      const added = addSpy.mock.calls[0]?.[1]

      service.ngOnDestroy()

      expect(added).toEqual(expect.any(Function))
      expect(removeSpy).toHaveBeenCalledTimes(1)
      expect(removeSpy.mock.calls[0]?.[1]).toBe(added)
    })
  })

  describe('theme-color meta', () => {
    let background: string

    const addMeta = (content: string): HTMLMetaElement => {
      const meta = document.createElement('meta')
      meta.name = 'theme-color'
      meta.content = content
      document.head.appendChild(meta)
      return meta
    }

    beforeEach(() => {
      background = '#123456'
      // The skin tokens are not loaded in a unit test: the computed background of <html> is stubbed.
      const realGetComputedStyle = window.getComputedStyle.bind(window)
      jest.spyOn(window, 'getComputedStyle').mockImplementation((element: Element, pseudo?: string | null) => {
        if (element !== document.documentElement) return realGetComputedStyle(element, pseudo)
        return {
          getPropertyValue: (name: string) => (name === '--color-bg' ? background : ''),
        } as unknown as CSSStyleDeclaration
      })
    })

    afterEach(() => {
      document.head.querySelectorAll('meta[name="theme-color"]').forEach((meta) => meta.remove())
    })

    it('mirrors the page background of the skin into the meta at construction', () => {
      const meta = addMeta('#182958')

      new DsThemeService()

      expect(meta.getAttribute('content')).toBe('#123456')
    })

    it('follows every skin and mode change', () => {
      const meta = addMeta('#182958')
      const service = new DsThemeService()

      background = '#abcdef'
      service.setTheme({ variant: 'terminal', mode: 'dark' })

      expect(meta.getAttribute('content')).toBe('#abcdef')
    })

    it('follows the OS in system mode', () => {
      const media = mockMatchMedia(false)
      const meta = addMeta('#182958')
      new DsThemeService()

      background = '#0a0a0a'
      media.setMatches(true)
      systemListeners.forEach((listener) => listener())

      expect(meta.getAttribute('content')).toBe('#0a0a0a')
    })

    it('does nothing, and does not throw, when the page has no theme-color meta', () => {
      const service = new DsThemeService()

      expect(() => service.setTheme({ variant: 'terminal', mode: 'dark' })).not.toThrow()
      expect(document.head.querySelector('meta[name="theme-color"]')).toBeNull()
    })

    it('reads the background again when the page has finished loading', () => {
      jest.spyOn(document, 'readyState', 'get').mockReturnValue('loading')
      background = ''
      const meta = addMeta('#182958')
      new DsThemeService()
      expect(meta.getAttribute('content')).toBe('#182958')

      background = '#654321'
      window.dispatchEvent(new Event('load'))

      expect(meta.getAttribute('content')).toBe('#654321')
    })

    it('does not wait for the load event when the page is already complete', () => {
      jest.spyOn(document, 'readyState', 'get').mockReturnValue('complete')
      const addListener = jest.spyOn(window, 'addEventListener')

      new DsThemeService()

      expect(addListener).not.toHaveBeenCalledWith('load', expect.any(Function), expect.anything())
    })

    it('keeps the meta content when the skin tokens are not loaded (no background)', () => {
      background = ''
      const meta = addMeta('#182958')

      new DsThemeService().setTheme({ variant: 'industry', mode: 'dark' })

      expect(meta.getAttribute('content')).toBe('#182958')
    })
  })

  describe('table and helpers', () => {
    it('has English skin descriptions', () => {
      expect(THEME_VARIANT_DEFINITIONS.map((v) => v.description)).toEqual([
        'Bright blue, Roboto, rounded shapes',
        'Steel blue, Barlow',
        'CRT amber, JetBrains Mono',
      ])
    })
    it('lists the three skins in display order, whoz-oss first, and the three modes', () => {
      expect(THEME_VARIANT_DEFINITIONS.map((v) => v.id)).toEqual(['whoz-oss', 'industry', 'terminal'])
      expect(THEME_VARIANTS).toEqual(['whoz-oss', 'industry', 'terminal'])
      expect([...THEME_MODES]).toEqual(['light', 'dark', 'system'])
    })

    it('exposes whoz-oss as the default variant, and falls back to it for an unknown id', () => {
      expect(DEFAULT_THEME_VARIANT).toBe('whoz-oss')
      expect(getThemeVariantDefinition('rainbow').id).toBe('whoz-oss')
    })

    it('guards variants and modes', () => {
      expect(isThemeVariant('terminal')).toBe(true)
      expect(isThemeVariant('rainbow')).toBe(false)
      expect(isThemeMode('system')).toBe(true)
      expect(isThemeMode('ultraviolet')).toBe(false)
    })

    it('computes the next mode', () => {
      expect(nextThemeMode('light')).toBe('dark')
      expect(nextThemeMode('dark')).toBe('system')
      expect(nextThemeMode('system')).toBe('light')
    })

    it('computes the data-theme value', () => {
      expect(themeAttribute('industry', 'light')).toBeNull()
      expect(themeAttribute('industry', 'dark')).toBe('industry-dark')
      expect(themeAttribute('terminal', 'light')).toBe('terminal-light')
      expect(themeAttribute('terminal', 'dark')).toBe('terminal-dark')
      expect(themeAttribute('whoz-oss', 'light')).toBe('whoz-oss-light')
      expect(themeAttribute('whoz-oss', 'dark')).toBe('whoz-oss-dark')
    })

    it('accepts every mode for every variant of the table', () => {
      for (const variant of ['industry', 'terminal', 'whoz-oss']) {
        expect(supportsModeSwitch(variant)).toBe(true)
        for (const mode of ['light', 'dark', 'system'] as const) {
          expect(isModeSupported(variant, mode)).toBe(true)
        }
      }
    })

    it.each<{ variant: string; mode: ThemeMode; systemPrefersDark: boolean; expected: string }>([
      { variant: 'industry', mode: 'light', systemPrefersDark: true, expected: 'light' },
      { variant: 'industry', mode: 'dark', systemPrefersDark: false, expected: 'dark' },
      { variant: 'industry', mode: 'system', systemPrefersDark: true, expected: 'dark' },
      { variant: 'terminal', mode: 'system', systemPrefersDark: false, expected: 'light' },
      { variant: 'whoz-oss', mode: 'system', systemPrefersDark: true, expected: 'dark' },
      { variant: 'rainbow', mode: 'dark', systemPrefersDark: false, expected: 'dark' },
    ])('resolveEffectiveMode %j', ({ variant, mode, systemPrefersDark, expected }) => {
      expect(resolveEffectiveMode(variant, mode, systemPrefersDark)).toBe(expected)
    })

    // The table has no light-only variant any more, so the guard is proven on explicit lists of supported modes.
    it.each<{ modes: ResolvedThemeMode[]; mode: ThemeMode; systemPrefersDark: boolean; expected: string }>([
      { modes: ['light'], mode: 'dark', systemPrefersDark: false, expected: 'light' },
      { modes: ['light'], mode: 'system', systemPrefersDark: true, expected: 'light' },
      { modes: ['dark'], mode: 'light', systemPrefersDark: false, expected: 'dark' },
      { modes: ['light', 'dark'], mode: 'dark', systemPrefersDark: false, expected: 'dark' },
      { modes: [], mode: 'dark', systemPrefersDark: true, expected: 'light' },
    ])('resolveSupportedMode %j', ({ modes, mode, systemPrefersDark, expected }) => {
      expect(resolveSupportedMode(modes, mode, systemPrefersDark)).toBe(expected)
    })
  })
})
