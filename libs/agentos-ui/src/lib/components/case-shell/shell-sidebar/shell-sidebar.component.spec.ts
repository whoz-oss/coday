import { ApplicationRef, ComponentRef, createComponent, EnvironmentInjector, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { provideRouter } from '@angular/router'
import { NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { NotificationInboxStateService } from '../../../services/notification-inbox-state.service'
import { ShellSidebarComponent } from './shell-sidebar.component'

/**
 * The sidebar hosts the notification bell, which reads the inbox state: a stub of it, since these specs are about the
 * New case buttons and must not open the global stream.
 */
function provideInboxStub(): void {
  TestBed.configureTestingModule({
    providers: [
      provideRouter([]),
      {
        provide: NotificationInboxStateService,
        useValue: {
          unreadCount: signal(0),
          items: signal([]),
          hasMore: signal(false),
          loading: signal(false),
          open: signal(false),
          start: () => undefined,
        },
      },
    ],
  })
}

/**
 * Render a real ShellSidebarComponent with its required inputs set, so the template bindings of the
 * New case buttons can be asserted on the DOM.
 */
function makeComponentRef(newCaseDisabled?: boolean): ComponentRef<ShellSidebarComponent> {
  provideInboxStub()
  const environmentInjector = TestBed.inject(EnvironmentInjector)
  const appRef = TestBed.inject(ApplicationRef)

  const ref = createComponent(ShellSidebarComponent, { environmentInjector })
  appRef.attachView(ref.hostView)
  document.body.appendChild(ref.location.nativeElement)

  ref.setInput('sidebarWidth', 400)
  ref.setInput('sidebarOpen', true)
  ref.setInput('selectedNamespace', null)
  ref.setInput('namespaces', [])
  ref.setInput('showNsPicker', false)
  ref.setInput('nsMenuOpen', false)
  ref.setInput('cases', [])
  ref.setInput('activeCaseId', null)
  ref.setInput('userInitials', 'VP')
  ref.setInput('userName', 'Vincent Palita')
  ref.setInput('menuOpen', false)
  ref.setInput('isAdmin', false)
  ref.setInput('isDark', false)
  ref.setInput('themeVariant', 'industry')
  ref.setInput('showToolCalls', true)
  if (newCaseDisabled !== undefined) ref.setInput('newCaseDisabled', newCaseDisabled)
  ref.changeDetectorRef.detectChanges()

  return ref
}

function host(ref: ComponentRef<ShellSidebarComponent>): HTMLElement {
  return ref.location.nativeElement as HTMLElement
}

/** The expanded sidebar button, then (once compact) the rail button: both are the first `.btn-primary` of the host. */
function newCaseButton(ref: ComponentRef<ShellSidebarComponent>): HTMLButtonElement {
  return host(ref).querySelector<HTMLButtonElement>('button.btn-primary')!
}

/** Counts the createRequested emissions of the sidebar. */
function countCreateRequests(ref: ComponentRef<ShellSidebarComponent>): () => number {
  let count = 0
  ref.instance.createRequested.subscribe(() => count++)
  return () => count
}

describe('ShellSidebarComponent', () => {
  afterEach(() => {
    document.querySelectorAll('agentos-shell-sidebar').forEach((node) => node.remove())
    TestBed.resetTestingModule()
  })

  describe('New case button, expanded', () => {
    it('is enabled by default, titled New case, and emits createRequested on click', () => {
      const ref = makeComponentRef()
      const emissions = countCreateRequests(ref)

      const button = newCaseButton(ref)
      expect(button.classList).toContain('shell-sidebar__new-case-btn')
      expect(button.disabled).toBe(false)
      expect(button.title).toBe('New case')

      button.click()

      expect(emissions()).toBe(1)
    })

    it('is disabled with an explanatory title, and emits nothing, when newCaseDisabled is true', () => {
      const ref = makeComponentRef(true)
      const emissions = countCreateRequests(ref)

      const button = newCaseButton(ref)
      expect(button.disabled).toBe(true)
      expect(button.title).toBe('Already on a new case')

      button.click()

      expect(emissions()).toBe(0)
    })

    it('follows the input live', () => {
      const ref = makeComponentRef(true)
      expect(newCaseButton(ref).disabled).toBe(true)

      ref.setInput('newCaseDisabled', false)
      ref.changeDetectorRef.detectChanges()

      expect(newCaseButton(ref).disabled).toBe(false)
      expect(newCaseButton(ref).title).toBe('New case')
    })
  })

  describe('Header, expanded', () => {
    const query = <T extends HTMLElement>(ref: ComponentRef<ShellSidebarComponent>, selector: string): T | null =>
      host(ref).querySelector<T>(selector)
    const toggle = (ref: ComponentRef<ShellSidebarComponent>) =>
      query<HTMLButtonElement>(ref, '.shell-sidebar__search-toggle')!
    const searchInput = (ref: ComponentRef<ShellSidebarComponent>) =>
      query<HTMLInputElement>(ref, '.shell-sidebar__search')
    const clearButton = (ref: ComponentRef<ShellSidebarComponent>) =>
      query<HTMLButtonElement>(ref, '.shell-sidebar__search-clear')
    const filter = (ref: ComponentRef<ShellSidebarComponent>): string => ref.instance['caseFilter']()

    /** Clicks the toggle and renders. */
    function clickToggle(ref: ComponentRef<ShellSidebarComponent>): void {
      toggle(ref).click()
      ref.changeDetectorRef.detectChanges()
    }

    /** Types a filter in the visible input and renders. */
    function typeFilter(ref: ComponentRef<ShellSidebarComponent>, value: string): void {
      const input = searchInput(ref)!
      input.value = value
      input.dispatchEvent(new Event('input'))
      ref.changeDetectorRef.detectChanges()
    }

    it('renders no configure gear, even for a namespace administrator', () => {
      const ref = makeComponentRef()
      ref.setInput('canConfigureNamespace', true)
      ref.setInput('selectedNamespace', { id: 'ns-1', name: 'whoz-sprint' } as NamespaceListItem)
      ref.changeDetectorRef.detectChanges()

      expect(query(ref, '.shell-sidebar__ns-config-btn')).toBeNull()
    })

    it('hides the filter input by default and offers a closed search toggle', () => {
      const ref = makeComponentRef()

      expect(searchInput(ref)).toBeNull()
      const button = toggle(ref)
      expect(button.title).toBe('Filter cases')
      expect(button.getAttribute('aria-label')).toBe('Filter cases')
      expect(button.getAttribute('aria-expanded')).toBe('false')
      expect(button.hasAttribute('aria-controls')).toBe(false)
      expect(button.classList).not.toContain('shell-sidebar__search-toggle--active')
    })

    it('opens and focuses the filter input on click', async () => {
      const ref = makeComponentRef()

      clickToggle(ref)

      const input = searchInput(ref)!
      expect(input).not.toBeNull()
      expect(toggle(ref).getAttribute('aria-expanded')).toBe('true')
      expect(toggle(ref).getAttribute('aria-controls')).toBe(input.id)
      expect(toggle(ref).classList).toContain('shell-sidebar__search-toggle--active')

      await new Promise((resolve) => setTimeout(resolve))
      expect(document.activeElement).toBe(input)
    })

    it('keeps the input visible while a filter is active, and a click on the toggle clears and hides it', () => {
      const ref = makeComponentRef()
      clickToggle(ref)
      typeFilter(ref, 'sprint')

      expect(filter(ref)).toBe('sprint')
      expect(toggle(ref).classList).toContain('shell-sidebar__search-toggle--active')
      expect(clearButton(ref)).not.toBeNull()

      clickToggle(ref)

      expect(searchInput(ref)).toBeNull()
      expect(filter(ref)).toBe('')
      expect(toggle(ref).getAttribute('aria-expanded')).toBe('false')
    })

    it('clears the filter and hides the input on Escape', () => {
      const ref = makeComponentRef()
      clickToggle(ref)
      typeFilter(ref, 'sprint')

      searchInput(ref)!.dispatchEvent(new KeyboardEvent('keyup', { key: 'Escape' }))
      ref.changeDetectorRef.detectChanges()

      expect(searchInput(ref)).toBeNull()
      expect(filter(ref)).toBe('')
    })

    it('clears the filter and hides the input with the clear button', () => {
      const ref = makeComponentRef()
      clickToggle(ref)
      typeFilter(ref, 'sprint')

      clearButton(ref)!.click()
      ref.changeDetectorRef.detectChanges()

      expect(searchInput(ref)).toBeNull()
      expect(filter(ref)).toBe('')
    })

    it('shows no clear button while the open input is empty', () => {
      const ref = makeComponentRef()
      clickToggle(ref)

      expect(searchInput(ref)).not.toBeNull()
      expect(clearButton(ref)).toBeNull()
    })

    it('keeps a filter set in the compact rail visible once expanded, and one click on the toggle clears it', () => {
      const ref = makeComponentRef()
      ref.instance['toggleCompact']()
      ref.instance['caseFilter'].set('sprint')
      ref.instance['toggleCompact']()
      ref.changeDetectorRef.detectChanges()

      expect(searchInput(ref)).not.toBeNull()
      expect(searchInput(ref)!.value).toBe('sprint')
      expect(toggle(ref).classList).toContain('shell-sidebar__search-toggle--active')

      clickToggle(ref)

      expect(searchInput(ref)).toBeNull()
      expect(filter(ref)).toBe('')
    })
  })

  describe('Namespace menu, expanded', () => {
    const namespaces = [
      { id: 'ns-1', name: 'whoz-sprint', favorite: true },
      { id: 'ns-2', name: 'whoz-core', favorite: true },
    ] as NamespaceListItem[]

    const query = <T extends HTMLElement>(ref: ComponentRef<ShellSidebarComponent>, selector: string): T | null =>
      host(ref).querySelector<T>(selector)

    /** Renders the expanded sidebar with the namespace picker shown and the menu open or closed. */
    function makeRef(nsMenuOpen: boolean): ComponentRef<ShellSidebarComponent> {
      const ref = makeComponentRef()
      ref.setInput('namespaces', namespaces)
      ref.setInput('selectedNamespace', namespaces[0])
      ref.setInput('showNsPicker', true)
      ref.setInput('nsMenuOpen', nsMenuOpen)
      ref.changeDetectorRef.detectChanges()
      return ref
    }

    /** Counts the emissions of the namespace menu outputs of the sidebar. */
    function spyOutputs(ref: ComponentRef<ShellSidebarComponent>) {
      const counts = { closed: 0, toggled: 0, selected: 0 }
      ref.instance.nsMenuClosed.subscribe(() => counts.closed++)
      ref.instance.nsMenuToggled.subscribe(() => counts.toggled++)
      ref.instance.namespaceSelected.subscribe(() => counts.selected++)
      return counts
    }

    it('closes on a click outside, through the backdrop, without selecting a namespace nor toggling', () => {
      const ref = makeRef(true)
      const counts = spyOutputs(ref)

      const backdrop = query<HTMLElement>(ref, '.shell-sidebar__ns-backdrop')
      expect(backdrop).not.toBeNull()

      backdrop!.click()

      expect(counts).toEqual({ closed: 1, toggled: 0, selected: 0 })
    })

    it('renders neither the backdrop nor the menu while closed', () => {
      const ref = makeRef(false)

      expect(query(ref, '.shell-sidebar__ns-backdrop')).toBeNull()
      expect(query(ref, 'agentos-namespace-menu')).toBeNull()
    })

    it('keeps a click on a menu entry selecting the namespace, without closing through the backdrop', () => {
      const ref = makeRef(true)
      const counts = spyOutputs(ref)

      query<HTMLButtonElement>(ref, '.namespace-menu__item:not(.namespace-menu__item--shared)')!.click()

      expect(counts).toEqual({ closed: 0, toggled: 0, selected: 1 })
    })

    it('keeps Escape in the menu filter toggling the menu', () => {
      const ref = makeRef(true)
      const counts = spyOutputs(ref)

      query<HTMLInputElement>(ref, 'agentos-namespace-menu input[type=search]')!.dispatchEvent(
        new KeyboardEvent('keyup', { key: 'Escape' })
      )

      expect(counts).toEqual({ closed: 0, toggled: 1, selected: 0 })
    })
  })

  describe('Shared with me', () => {
    const namespaces = [
      { id: 'ns-1', name: 'whoz-sprint', favorite: true },
      { id: 'ns-2', name: 'whoz-core', favorite: true },
    ] as NamespaceListItem[]

    const query = <T extends HTMLElement>(ref: ComponentRef<ShellSidebarComponent>, selector: string): T | null =>
      host(ref).querySelector<T>(selector)

    /** Renders the sidebar with the picker shown, in the shared view or not, expanded or compact, the menu open. */
    function makeRef(options: { sharedView: boolean; compact: boolean; menuOpen?: boolean }) {
      const ref = makeComponentRef()
      ref.setInput('namespaces', namespaces)
      ref.setInput('selectedNamespace', options.sharedView ? null : namespaces[0])
      ref.setInput('showNsPicker', true)
      ref.setInput('nsMenuOpen', options.menuOpen ?? false)
      ref.setInput('sharedView', options.sharedView)
      if (options.compact) ref.instance['toggleCompact']()
      ref.changeDetectorRef.detectChanges()
      return ref
    }

    it('shows the label of the view, not a namespace, on the trigger of the expanded picker', () => {
      const ref = makeRef({ sharedView: true, compact: false })

      expect(query(ref, '.shell-sidebar__ns-name')?.textContent?.trim()).toBe('Shared with me')
      expect(query(ref, '.shell-sidebar__ns-mark .material-icons')?.textContent?.trim()).toBe('folder_shared')
    })

    it('keeps showing the namespace outside the shared view', () => {
      const ref = makeRef({ sharedView: false, compact: false })

      expect(query(ref, '.shell-sidebar__ns-name')?.textContent?.trim()).toBe('whoz-sprint')
      expect(query(ref, '.shell-sidebar__ns-mark .material-icons')).toBeNull()
    })

    it('relays the choice of the entry from the expanded menu', () => {
      const ref = makeRef({ sharedView: false, compact: false, menuOpen: true })
      let shared = 0
      ref.instance.sharedSelected.subscribe(() => shared++)

      query<HTMLButtonElement>(ref, '.namespace-menu__item--shared')!.click()

      expect(shared).toBe(1)
    })

    it('marks the entry active, and no namespace, in the shared view', () => {
      const ref = makeRef({ sharedView: true, compact: false, menuOpen: true })

      const active = host(ref).querySelectorAll('.namespace-menu__item--active')
      expect(active).toHaveLength(1)
      expect(active[0]!.textContent).toContain('Shared with me')
    })

    it('shows the label of the view on the button of the compact rail', () => {
      const ref = makeRef({ sharedView: true, compact: true })

      const button = query<HTMLButtonElement>(ref, '.shell-sidebar__compact-ns-btn')!
      expect(button.title).toBe('Shared with me')
      expect(button.querySelector('.material-icons')?.textContent?.trim()).toBe('folder_shared')
    })

    it('relays the choice from the compact menu, and closes it', () => {
      const ref = makeRef({ sharedView: false, compact: true })
      let shared = 0
      ref.instance.sharedSelected.subscribe(() => shared++)
      query<HTMLButtonElement>(ref, '.shell-sidebar__compact-ns-btn')!.click()
      ref.changeDetectorRef.detectChanges()

      query<HTMLButtonElement>(ref, '.namespace-menu__item--shared')!.click()
      ref.changeDetectorRef.detectChanges()

      expect(shared).toBe(1)
      expect(query(ref, 'agentos-namespace-menu')).toBeNull()
    })

    it('says why the New case buttons are disabled, expanded and compact', () => {
      const ref = makeRef({ sharedView: true, compact: false })
      ref.setInput('newCaseDisabled', true)
      ref.changeDetectorRef.detectChanges()
      expect(newCaseButton(ref).title).toBe('Not available in Shared with me')

      ref.instance['toggleCompact']()
      ref.changeDetectorRef.detectChanges()
      expect(newCaseButton(ref).title).toBe('Not available in Shared with me')
    })

    it('gives the drawer no right to create in the shared view', () => {
      const ref = makeRef({ sharedView: true, compact: false })
      expect(ref.instance.canCreate()).toBe(true)

      ref.setInput('canCreate', false)
      ref.changeDetectorRef.detectChanges()

      expect(query(ref, 'agentos-case-drawer')).not.toBeNull()
      expect(ref.instance.canCreate()).toBe(false)
    })
  })

  describe('New case button, compact rail', () => {
    it.each([
      { disabled: true, title: 'Already on a new case' },
      { disabled: false, title: 'New case' },
    ])('follows newCaseDisabled=$disabled', ({ disabled, title }) => {
      const ref = makeComponentRef(disabled)
      ref.instance['toggleCompact']()
      ref.changeDetectorRef.detectChanges()
      const emissions = countCreateRequests(ref)

      const button = newCaseButton(ref)
      expect(button.classList).toContain('btn-icon')
      expect(button.disabled).toBe(disabled)
      expect(button.title).toBe(title)

      button.click()

      expect(emissions()).toBe(disabled ? 0 : 1)
    })
  })
})
