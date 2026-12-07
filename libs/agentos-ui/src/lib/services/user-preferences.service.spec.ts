import { AgentosUserPreferencesService } from './user-preferences.service'

describe('AgentosUserPreferencesService', () => {
  const STORAGE_KEY = 'agentos.enter-key-behavior'

  const keydown = (init: KeyboardEventInit = {}): KeyboardEvent =>
    new KeyboardEvent('keydown', { key: 'Enter', ...init })

  beforeEach(() => {
    localStorage.clear()
  })

  it('defaults to "send" when nothing is stored', () => {
    expect(new AgentosUserPreferencesService().enterKeyBehavior()).toBe('send')
  })

  it('reads the persisted behavior on init', () => {
    localStorage.setItem(STORAGE_KEY, 'newline')
    expect(new AgentosUserPreferencesService().enterKeyBehavior()).toBe('newline')
  })

  it('persists and reflects the selected behavior on the signal', () => {
    const service = new AgentosUserPreferencesService()

    service.setEnterKeyBehavior('newline')
    expect(service.enterKeyBehavior()).toBe('newline')
    expect(localStorage.getItem(STORAGE_KEY)).toBe('newline')

    service.setEnterKeyBehavior('send')
    expect(service.enterKeyBehavior()).toBe('send')
    expect(localStorage.getItem(STORAGE_KEY)).toBe('send')
  })

  it('falls back to "send" for an invalid stored value', () => {
    localStorage.setItem(STORAGE_KEY, 'nope')
    expect(new AgentosUserPreferencesService().enterKeyBehavior()).toBe('send')
  })

  it('exposes a composer hint that matches the active behavior', () => {
    const service = new AgentosUserPreferencesService()
    expect(service.composerHint()).toContain('Enter to send')
    service.setEnterKeyBehavior('newline')
    expect(service.composerHint()).toContain('Ctrl/Cmd+Enter to send')
  })

  describe('showTechnical', () => {
    const SHOW_TECHNICAL_KEY = 'agentos.case-chat.showTechnical'

    it('is shown when nothing is stored', () => {
      expect(new AgentosUserPreferencesService().showTechnical()).toBe(true)
    })

    it('is hidden when "false" is stored', () => {
      localStorage.setItem(SHOW_TECHNICAL_KEY, 'false')
      expect(new AgentosUserPreferencesService().showTechnical()).toBe(false)
    })

    it('is shown when "true" is stored', () => {
      localStorage.setItem(SHOW_TECHNICAL_KEY, 'true')
      expect(new AgentosUserPreferencesService().showTechnical()).toBe(true)
    })

    it('persists and reflects the choice on the signal', () => {
      const service = new AgentosUserPreferencesService()

      service.setShowTechnical(false)
      expect(service.showTechnical()).toBe(false)
      expect(localStorage.getItem(SHOW_TECHNICAL_KEY)).toBe('false')

      service.setShowTechnical(true)
      expect(service.showTechnical()).toBe(true)
      expect(localStorage.getItem(SHOW_TECHNICAL_KEY)).toBe('true')
    })

    it('is read back by a new instance after being hidden', () => {
      new AgentosUserPreferencesService().setShowTechnical(false)
      expect(new AgentosUserPreferencesService().showTechnical()).toBe(false)
    })
  })

  describe('showUsage', () => {
    const SHOW_USAGE_KEY = 'agentos.case-chat.showUsage'
    const originalMatchMedia = Object.getOwnPropertyDescriptor(window, 'matchMedia')

    interface FakeMedia {
      matches: boolean
      addEventListener: jest.Mock
    }

    /** Installs a fake window.matchMedia; returns the fake and a way to fire a `change` event on it. */
    const installMatchMedia = (matches: boolean): { media: FakeMedia; fireChange: (matches: boolean) => void } => {
      const listeners: Array<(event: { matches: boolean }) => void> = []
      const media: FakeMedia = {
        matches,
        addEventListener: jest.fn((_type: string, listener: (event: { matches: boolean }) => void) => {
          listeners.push(listener)
        }),
      }
      Object.defineProperty(window, 'matchMedia', { configurable: true, writable: true, value: () => media })
      return { media, fireChange: (next) => listeners.forEach((listener) => listener({ matches: next })) }
    }

    afterEach(() => {
      jest.restoreAllMocks()
      if (originalMatchMedia) {
        Object.defineProperty(window, 'matchMedia', originalMatchMedia)
      } else {
        delete (window as { matchMedia?: unknown }).matchMedia
      }
    })

    it('is hidden by default on a narrow screen', () => {
      installMatchMedia(true)
      expect(new AgentosUserPreferencesService().showUsage()).toBe(false)
    })

    it('is shown by default on a wide screen', () => {
      installMatchMedia(false)
      expect(new AgentosUserPreferencesService().showUsage()).toBe(true)
    })

    it('is shown by default when matchMedia is not available', () => {
      delete (window as { matchMedia?: unknown }).matchMedia
      expect(new AgentosUserPreferencesService().showUsage()).toBe(true)
    })

    it('a stored "true" wins on a narrow screen', () => {
      installMatchMedia(true)
      localStorage.setItem(SHOW_USAGE_KEY, 'true')
      expect(new AgentosUserPreferencesService().showUsage()).toBe(true)
    })

    it('a stored "false" wins on a wide screen', () => {
      installMatchMedia(false)
      localStorage.setItem(SHOW_USAGE_KEY, 'false')
      expect(new AgentosUserPreferencesService().showUsage()).toBe(false)
    })

    it('ignores an unknown stored value and falls back to the width default', () => {
      installMatchMedia(true)
      localStorage.setItem(SHOW_USAGE_KEY, 'maybe')
      expect(new AgentosUserPreferencesService().showUsage()).toBe(false)
    })

    it('persists and reflects the choice on the signal', () => {
      installMatchMedia(false)
      const service = new AgentosUserPreferencesService()

      service.setShowUsage(false)
      expect(service.showUsage()).toBe(false)
      expect(localStorage.getItem(SHOW_USAGE_KEY)).toBe('false')

      service.setShowUsage(true)
      expect(service.showUsage()).toBe(true)
      expect(localStorage.getItem(SHOW_USAGE_KEY)).toBe('true')
    })

    it('is read back by a new instance after a choice', () => {
      installMatchMedia(true)
      new AgentosUserPreferencesService().setShowUsage(true)
      expect(new AgentosUserPreferencesService().showUsage()).toBe(true)
    })

    it('falls back to the width default when localStorage throws on read, and still applies the choice on write', () => {
      installMatchMedia(true)
      jest.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
        throw new Error('denied')
      })
      jest.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
        throw new Error('denied')
      })
      const service = new AgentosUserPreferencesService()
      expect(service.showUsage()).toBe(false)

      service.setShowUsage(true)
      expect(service.showUsage()).toBe(true)
    })

    it('follows the screen width live while nothing is chosen', () => {
      const { fireChange } = installMatchMedia(false)
      const service = new AgentosUserPreferencesService()
      expect(service.showUsage()).toBe(true)

      fireChange(true)
      expect(service.showUsage()).toBe(false)

      fireChange(false)
      expect(service.showUsage()).toBe(true)
    })

    it('no longer follows the screen width once a choice is made', () => {
      const { fireChange } = installMatchMedia(false)
      const service = new AgentosUserPreferencesService()
      service.setShowUsage(true)

      fireChange(true)
      expect(service.showUsage()).toBe(true)
    })
  })

  describe('allNamespacesInSidebar', () => {
    const ALL_NAMESPACES_KEY = 'agentos.sidebar.allNamespaces'

    it('is off when nothing is stored', () => {
      expect(new AgentosUserPreferencesService().allNamespacesInSidebar()).toBe(false)
    })

    it('is on when "true" is stored', () => {
      localStorage.setItem(ALL_NAMESPACES_KEY, 'true')
      expect(new AgentosUserPreferencesService().allNamespacesInSidebar()).toBe(true)
    })

    it('is off for any other stored value', () => {
      localStorage.setItem(ALL_NAMESPACES_KEY, 'false')
      expect(new AgentosUserPreferencesService().allNamespacesInSidebar()).toBe(false)
      localStorage.setItem(ALL_NAMESPACES_KEY, 'yes')
      expect(new AgentosUserPreferencesService().allNamespacesInSidebar()).toBe(false)
    })

    it('persists and reflects the choice on the signal', () => {
      const service = new AgentosUserPreferencesService()

      service.setAllNamespacesInSidebar(true)
      expect(service.allNamespacesInSidebar()).toBe(true)
      expect(localStorage.getItem(ALL_NAMESPACES_KEY)).toBe('true')

      service.setAllNamespacesInSidebar(false)
      expect(service.allNamespacesInSidebar()).toBe(false)
      expect(localStorage.getItem(ALL_NAMESPACES_KEY)).toBe('false')
    })

    it('is read back by a new instance after being turned on', () => {
      new AgentosUserPreferencesService().setAllNamespacesInSidebar(true)
      expect(new AgentosUserPreferencesService().allNamespacesInSidebar()).toBe(true)
    })
  })

  describe('file link target', () => {
    const TARGET_KEY = 'agentos.file-links.target'

    it('is the side panel when nothing, or something unknown, is stored', () => {
      expect(new AgentosUserPreferencesService().fileLinkTarget()).toBe('panel')
      localStorage.setItem(TARGET_KEY, 'vim')
      expect(new AgentosUserPreferencesService().fileLinkTarget()).toBe('panel')
    })

    it('persists the choice, read back by a new instance', () => {
      const service = new AgentosUserPreferencesService()
      service.setFileLinkTarget('ide')
      expect(service.fileLinkTarget()).toBe('ide')
      expect(new AgentosUserPreferencesService().fileLinkTarget()).toBe('ide')
    })
  })

  describe('IDE file links', () => {
    const TEMPLATE_KEY = 'agentos.ide.url-template'
    const DEFAULT_TEMPLATE = 'idea://open?file={file}&line={line}'

    it('has the IntelliJ template when nothing is stored', () => {
      expect(new AgentosUserPreferencesService().ideUrlTemplate()).toBe(DEFAULT_TEMPLATE)
    })

    it('reads the stored template on init', () => {
      localStorage.setItem(TEMPLATE_KEY, 'idea://open?file={file}')
      expect(new AgentosUserPreferencesService().ideUrlTemplate()).toBe('idea://open?file={file}')
    })

    it('persists the template and resets a blank one to the default', () => {
      const service = new AgentosUserPreferencesService()
      service.setIdeUrlTemplate('idea://open?file={file}&line={line}&column={column}')
      expect(localStorage.getItem(TEMPLATE_KEY)).toBe('idea://open?file={file}&line={line}&column={column}')

      service.setIdeUrlTemplate('   ')
      expect(service.ideUrlTemplate()).toBe(DEFAULT_TEMPLATE)
      expect(localStorage.getItem(TEMPLATE_KEY)).toBe(DEFAULT_TEMPLATE)
    })
  })

  describe('shouldSend — only a real ENTER press', () => {
    it('never sends for a non-Enter key', () => {
      expect(new AgentosUserPreferencesService().shouldSend(keydown({ key: 'a' }))).toBe(false)
    })

    it('never sends while an IME composition is active', () => {
      const composing = keydown()
      // KeyboardEvent.isComposing is read-only and not settable via the init dict; emulate it.
      Object.defineProperty(composing, 'isComposing', { value: true })
      expect(new AgentosUserPreferencesService().shouldSend(composing)).toBe(false)
    })
  })

  describe('shouldSend — "send" mode (default)', () => {
    it('sends on plain Enter', () => {
      expect(new AgentosUserPreferencesService().shouldSend(keydown())).toBe(true)
    })

    it('does not send on Shift+Enter (inserts a newline)', () => {
      expect(new AgentosUserPreferencesService().shouldSend(keydown({ shiftKey: true }))).toBe(false)
    })

    it('also sends on Ctrl+Enter and Cmd+Enter (a modifier does not block send)', () => {
      const service = new AgentosUserPreferencesService()
      expect(service.shouldSend(keydown({ ctrlKey: true }))).toBe(true)
      expect(service.shouldSend(keydown({ metaKey: true }))).toBe(true)
    })
  })

  describe('shouldSend — "newline" mode', () => {
    const newlineService = (): AgentosUserPreferencesService => {
      const service = new AgentosUserPreferencesService()
      service.setEnterKeyBehavior('newline')
      return service
    }

    it('does not send on plain Enter (inserts a newline)', () => {
      expect(newlineService().shouldSend(keydown())).toBe(false)
    })

    it('sends on Ctrl+Enter and Cmd+Enter', () => {
      const service = newlineService()
      expect(service.shouldSend(keydown({ ctrlKey: true }))).toBe(true)
      expect(service.shouldSend(keydown({ metaKey: true }))).toBe(true)
    })

    it('does not send on Shift+Enter', () => {
      expect(newlineService().shouldSend(keydown({ shiftKey: true }))).toBe(false)
    })
  })
})
