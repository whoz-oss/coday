import { ApplicationRef, ComponentRef, createComponent, EnvironmentInjector, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { provideRouter } from '@angular/router'
import { NamespaceListItem, NamespaceListItemRoleEnum } from '@whoz-oss/agentos-api-client'
import { NotificationInboxStateService } from '../../../services/notification-inbox-state.service'
import { AppVersionStateService } from '../../../services/app-version-state.service'
import { ShellSidebarComponent } from './shell-sidebar.component'

/**
 * The sidebar hosts the notification bell, which reads the inbox state: a stub of it, since these specs are about the
 * New case buttons and must not open the global stream. The release version line reads AgentOS: stubbed too.
 */
function provideInboxStub(): void {
  TestBed.configureTestingModule({
    providers: [
      provideRouter([]),
      {
        provide: AppVersionStateService,
        useValue: { label: signal('v1.0.0'), fullVersion: signal('1.0.0'), load: jest.fn() },
      },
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

/** The expanded sidebar button, then (once compact) the rail button. */
function newCaseButton(ref: ComponentRef<ShellSidebarComponent>): HTMLButtonElement {
  return host(ref).querySelector<HTMLButtonElement>(
    'button.shell-sidebar__new-case-btn, button.shell-sidebar__new-case-icon'
  )!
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

    it('renders the configure gear, whatever the role, with a selected namespace', () => {
      const ref = makeComponentRef()
      ref.setInput('selectedNamespace', { id: 'ns-1', name: 'whoz-sprint' } as NamespaceListItem)
      ref.changeDetectorRef.detectChanges()

      const gear = query<HTMLButtonElement>(ref, '.shell-sidebar__ns-gear')!
      expect(gear).not.toBeNull()
      expect(gear.getAttribute('aria-label')).toBe('Configure whoz-sprint')
      expect(gear.title).toBe('Configure whoz-sprint')
      // A button cannot nest a button: the gear is a sibling of the trigger
      expect(query(ref, '.shell-sidebar__ns-trigger')!.contains(gear)).toBe(false)
      expect(query(ref, '.shell-sidebar__ns-gear-slot')).not.toBeNull()
    })

    it('renders neither the gear nor its slot without a selected namespace', () => {
      const ref = makeComponentRef()
      ref.changeDetectorRef.detectChanges()

      expect(query(ref, '.shell-sidebar__ns-gear')).toBeNull()
      expect(query(ref, '.shell-sidebar__ns-gear-slot')).toBeNull()
    })

    it.each(Object.values(NamespaceListItemRoleEnum))(
      'renders neither the gear nor its slot in project-only mode (role %s)',
      (role) => {
        const ref = makeComponentRef()
        ref.setInput('selectedNamespace', { id: 'ns-1', name: 'whoz-sprint', role } as NamespaceListItem)
        ref.setInput('projectOnly', true)
        ref.changeDetectorRef.detectChanges()

        expect(query(ref, '.shell-sidebar__ns-gear')).toBeNull()
        expect(query(ref, '.shell-sidebar__ns-gear-slot')).toBeNull()
      }
    )

    it('shows the logo in menu mode, and none in "All at once"', () => {
      const ref = makeComponentRef()
      expect(query(ref, '.shell-sidebar__top .shell-sidebar__logo')).not.toBeNull()

      ref.setInput('allNamespaces', true)
      ref.changeDetectorRef.detectChanges()

      expect(query(ref, '.shell-sidebar__top .shell-sidebar__logo')).toBeNull()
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

      query<HTMLButtonElement>(ref, '.namespace-menu__item')!.click()

      expect(counts).toEqual({ closed: 0, toggled: 0, selected: 1 })
    })

    it('closes the menu on Escape anywhere in the popover, once', () => {
      const ref = makeRef(true)
      const counts = spyOutputs(ref)

      query<HTMLInputElement>(ref, 'agentos-namespace-menu input[type=search]')!.dispatchEvent(
        new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true })
      )

      expect(counts).toEqual({ closed: 0, toggled: 1, selected: 0 })
    })

    describe('configure gear', () => {
      /** Counts the configure requests, on top of the namespace menu outputs. */
      function spyConfigure(ref: ComponentRef<ShellSidebarComponent>) {
        const counts = { configure: 0 }
        ref.instance.configureNamespaceRequested.subscribe(() => counts.configure++)
        return counts
      }

      it('emits configureNamespaceRequested, and does not toggle the menu, when it is closed', () => {
        const ref = makeRef(false)
        const counts = spyOutputs(ref)
        const configure = spyConfigure(ref)

        query<HTMLButtonElement>(ref, '.shell-sidebar__ns-gear')!.click()

        expect(configure.configure).toBe(1)
        expect(counts).toEqual({ closed: 0, toggled: 0, selected: 0 })
      })

      it('emits configureNamespaceRequested once, and neither toggles nor closes the menu, when it is open', () => {
        const ref = makeRef(true)
        const counts = spyOutputs(ref)
        const configure = spyConfigure(ref)

        query<HTMLButtonElement>(ref, '.shell-sidebar__ns-gear')!.click()

        expect(configure.configure).toBe(1)
        expect(counts).toEqual({ closed: 0, toggled: 0, selected: 0 })
      })

      it('leaves a click on the trigger toggling the menu, without configuring', () => {
        const ref = makeRef(false)
        const counts = spyOutputs(ref)
        const configure = spyConfigure(ref)

        query<HTMLButtonElement>(ref, '.shell-sidebar__ns-trigger')!.click()

        expect(counts).toEqual({ closed: 0, toggled: 1, selected: 0 })
        expect(configure.configure).toBe(0)
      })

      it('has no Configure row in the open dropdown: the gear carries it', () => {
        const ref = makeRef(true)

        expect(query(ref, 'agentos-namespace-menu')).not.toBeNull()
        expect(query(ref, '.namespace-menu__item--config')).toBeNull()
      })
    })
  })

  describe('Namespace menu, compact rail', () => {
    it('keeps the Configure row in the dropdown and renders no gear', () => {
      const namespaces = [{ id: 'ns-1', name: 'whoz-sprint', favorite: true }] as NamespaceListItem[]
      const ref = makeComponentRef()
      ref.setInput('namespaces', namespaces)
      ref.setInput('selectedNamespace', namespaces[0])
      ref.setInput('showNsPicker', true)
      ref.instance['toggleCompact']()
      ref.changeDetectorRef.detectChanges()

      host(ref).querySelector<HTMLButtonElement>('.shell-sidebar__compact-ns-btn')!.click()
      ref.changeDetectorRef.detectChanges()

      expect(host(ref).querySelector('.namespace-menu__item--config')).not.toBeNull()
      expect(host(ref).querySelector('.shell-sidebar__ns-gear')).toBeNull()
    })

    it('closes the dropdown on Escape in the popover and prevents the key', () => {
      const namespaces = [{ id: 'ns-1', name: 'whoz-sprint', favorite: true }] as NamespaceListItem[]
      const ref = makeComponentRef()
      ref.setInput('namespaces', namespaces)
      ref.setInput('selectedNamespace', namespaces[0])
      ref.setInput('showNsPicker', true)
      ref.instance['toggleCompact']()
      ref.changeDetectorRef.detectChanges()
      host(ref).querySelector<HTMLButtonElement>('.shell-sidebar__compact-ns-btn')!.click()
      ref.changeDetectorRef.detectChanges()
      expect(host(ref).querySelector('.shell-sidebar__compact-ns-menu')).not.toBeNull()

      const escape = new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true })
      host(ref)
        .querySelector('.shell-sidebar__compact-ns-menu input[type=search]')!
        .dispatchEvent(escape)
      ref.changeDetectorRef.detectChanges()

      expect(escape.defaultPrevented).toBe(true)
      expect(host(ref).querySelector('.shell-sidebar__compact-ns-menu')).toBeNull()
    })
  })

  describe('Namespace menu, compact rail, project-only', () => {
    it('keeps the Configure row out of the dropdown', () => {
      const namespaces = [{ id: 'ns-1', name: 'whoz-sprint', favorite: true }] as NamespaceListItem[]
      const ref = makeComponentRef()
      ref.setInput('namespaces', namespaces)
      ref.setInput('selectedNamespace', namespaces[0])
      ref.setInput('showNsPicker', true)
      ref.setInput('projectOnly', true)
      ref.instance['toggleCompact']()
      ref.changeDetectorRef.detectChanges()

      host(ref).querySelector<HTMLButtonElement>('.shell-sidebar__compact-ns-btn')!.click()
      ref.changeDetectorRef.detectChanges()

      expect(host(ref).querySelector('agentos-namespace-menu')).not.toBeNull()
      expect(host(ref).querySelector('.namespace-menu__item--config')).toBeNull()
    })
  })

  describe('All at once', () => {
    const namespaces = [
      { id: 'ns-1', name: 'whoz-sprint', favorite: true, personal: false },
      { id: 'ns-2', name: 'whoz-core', favorite: false, personal: false },
    ] as NamespaceListItem[]

    const query = <T extends HTMLElement>(ref: ComponentRef<ShellSidebarComponent>, selector: string): T | null =>
      host(ref).querySelector<T>(selector)

    function makeRef(allNamespaces: boolean): ComponentRef<ShellSidebarComponent> {
      const ref = makeComponentRef()
      ref.setInput('namespaces', namespaces)
      ref.setInput('selectedNamespace', namespaces[0])
      ref.setInput('showNsPicker', true)
      ref.setInput('allNamespaces', allNamespaces)
      ref.setInput(
        'sections',
        namespaces.map((namespace, index) => ({
          namespace,
          separatorBefore: index > 0,
          expanded: true,
          active: index === 0,
          cases: [],
          workspaces: {},
          canSwitchListMode: false,
          listMode: 'mine',
        }))
      )
      ref.changeDetectorRef.detectChanges()
      return ref
    }

    it('renders no namespace picker, and one section per namespace', () => {
      const ref = makeRef(true)

      expect(query(ref, '.shell-sidebar__ns-trigger')).toBeNull()
      expect(query(ref, 'agentos-namespace-menu')).toBeNull()
      expect(host(ref).querySelectorAll('.namespace-section')).toHaveLength(2)
    })

    it("keeps today's picker and single case list when the mode is off", () => {
      const ref = makeRef(false)

      expect(query(ref, '.shell-sidebar__ns-trigger')).not.toBeNull()
      expect(query(ref, 'agentos-namespace-sections')).toBeNull()
      expect(query(ref, 'agentos-case-drawer')).not.toBeNull()
    })

    it('re-emits the more/less line of the sections as namespaceListToggled, and does not move the focus', () => {
      const ref = makeRef(true)
      ref.setInput('hiddenNamespaces', [{ id: 'ns-3', name: 'whoz-extra', favorite: false, personal: false }])
      ref.changeDetectorRef.detectChanges()
      let toggled = 0
      ref.instance.namespaceListToggled.subscribe(() => toggled++)
      const searchInput = query<HTMLInputElement>(ref, 'input[type=search]')
      const focusSpy = searchInput ? jest.spyOn(searchInput, 'focus') : null

      const more = query<HTMLButtonElement>(ref, '.namespace-sections__more')!
      expect(more.textContent).toContain('Show 1 more')
      more.click()

      expect(toggled).toBe(1)
      expect(focusSpy?.mock.calls.length ?? 0).toBe(0)
    })

    it('offers Show less to the sections when canShowLessNamespaces is set', () => {
      const ref = makeRef(true)
      ref.setInput('canShowLessNamespaces', true)
      ref.changeDetectorRef.detectChanges()

      expect(query(ref, '.namespace-sections__more')?.textContent).toContain('Show less')
    })

    it('has the New case button in the header, titled with the namespace, next to the + of each section', () => {
      const ref = makeRef(true)

      expect(newCaseButton(ref).title).toBe('New case in whoz-sprint')
      expect(query(ref, 'button.shell-sidebar__new-case-btn')).not.toBeNull()
      expect(host(ref).querySelector('button[aria-label="New case in whoz-sprint"]')).not.toBeNull()
    })

    it('hides the New case button, expanded and compact, when canCreateCase is false', () => {
      const ref = makeRef(true)
      ref.setInput('canCreateCase', false)
      ref.changeDetectorRef.detectChanges()
      expect(query(ref, 'button.shell-sidebar__new-case-btn')).toBeNull()

      ref.instance['toggleCompact']()
      ref.changeDetectorRef.detectChanges()
      expect(query(ref, 'button.shell-sidebar__new-case-icon')).toBeNull()
    })

    it('hides the New case button in menu mode too, and keeps the filter row', () => {
      const ref = makeRef(false)
      ref.setInput('canCreateCase', false)
      ref.instance['searchOpen'].set(true)
      ref.changeDetectorRef.detectChanges()

      expect(query(ref, 'button.shell-sidebar__new-case-btn')).toBeNull()
      expect(query(ref, 'input.shell-sidebar__search')).not.toBeNull()
    })

    it('keeps the New case button in menu mode, titled New case', () => {
      const ref = makeRef(false)

      expect(newCaseButton(ref).title).toBe('New case')
    })

    it('says in the title of the compact New case button which namespace the case is created in', () => {
      const ref = makeRef(true)
      ref.instance['toggleCompact']()
      ref.changeDetectorRef.detectChanges()

      expect(newCaseButton(ref).title).toBe('New case in whoz-sprint')
    })

    it('keeps the explanation of a disabled compact New case button', () => {
      const ref = makeRef(true)
      ref.instance['toggleCompact']()
      ref.setInput('newCaseDisabled', true)
      ref.changeDetectorRef.detectChanges()

      expect(newCaseButton(ref).title).toBe('Already on a new case')
    })

    it('shows the search input at all times, with no toggle and no filter row', () => {
      const ref = makeRef(true)

      expect(query(ref, 'input.shell-sidebar__search')).not.toBeNull()
      expect(query(ref, 'button.shell-sidebar__search-toggle')).toBeNull()
      // The row holds the New case button only: the search is in the first row.
      expect(query(ref, '.shell-sidebar__bottom-row .shell-sidebar__search-row')).toBeNull()
      expect(query<HTMLInputElement>(ref, 'input.shell-sidebar__search')!.getAttribute('aria-label')).toBe(
        'Search cases in every namespace'
      )
    })

    it('keeps the search toggle and the New case row in menu mode', () => {
      const ref = makeRef(false)

      expect(query(ref, 'button.shell-sidebar__search-toggle')).not.toBeNull()
      expect(query(ref, '.shell-sidebar__bottom-row')).not.toBeNull()
    })

    it('puts the collapse button in the header, and renders no bottom bar nor user menu', () => {
      const ref = makeRef(true)

      expect(query(ref, '.shell-sidebar__top-row button.shell-sidebar__collapse-btn')).not.toBeNull()
      expect(query(ref, '.shell-sidebar__bottom')).toBeNull()
      expect(query(ref, 'agentos-shell-user-menu')).toBeNull()
    })

    it('keeps the bottom bar, with the user menu, in menu mode', () => {
      const ref = makeRef(false)

      expect(query(ref, '.shell-sidebar__bottom')).not.toBeNull()
      expect(query(ref, 'agentos-shell-user-menu')).not.toBeNull()
    })

    it('collapses from the header button, and the compact rail has no user button either', () => {
      const ref = makeRef(true)

      query<HTMLButtonElement>(ref, '.shell-sidebar__top-row button.shell-sidebar__collapse-btn')!.click()
      ref.changeDetectorRef.detectChanges()

      expect(ref.instance.isCompact()).toBe(true)
      expect(query(ref, '.shell-sidebar__user-avatar-btn')).toBeNull()
      expect(query(ref, 'agentos-shell-user-menu')).toBeNull()
    })

    it('keeps the user button in the compact rail in menu mode', () => {
      const ref = makeRef(false)
      ref.instance['toggleCompact']()
      ref.changeDetectorRef.detectChanges()

      expect(query(ref, '.shell-sidebar__user-avatar-btn')).not.toBeNull()
    })

    it('hands the unread cases to the sections, and the unread namespaces', () => {
      const ref = makeRef(true)
      ref.setInput('unreadNamespaceIds', new Set(['ns-2']))
      ref.changeDetectorRef.detectChanges()

      const names = Array.from(host(ref).querySelectorAll('.namespace-section__name'))
      expect(names.map((name) => name.classList.contains('namespace-section__name--unread'))).toEqual([false, true])
    })

    it('forwards the actions of a section', () => {
      const ref = makeRef(true)
      const actions: unknown[] = []
      ref.instance.sectionAction.subscribe((action) => actions.push(action))

      query<HTMLButtonElement>(ref, '.namespace-section__toggle')!.click()

      expect(actions).toEqual([{ kind: 'toggle', namespaceId: 'ns-1' }])
    })

    it('hands the filter of the sidebar to the sections', () => {
      const ref = makeRef(true)
      ref.instance['caseFilter'].set('core')
      ref.changeDetectorRef.detectChanges()

      const names = Array.from(host(ref).querySelectorAll('.namespace-section__name')).map((name) =>
        name.textContent?.trim()
      )
      expect(names).toEqual(['whoz-core'])
    })

    it('shows no top-level Mine / All switch: it lives in the sections', () => {
      const ref = makeRef(true)
      ref.setInput('canSwitchListMode', true)
      ref.changeDetectorRef.detectChanges()

      expect(query(ref, '.shell-sidebar__list-mode')).toBeNull()
    })

    it('shows a badge per namespace instead of the namespace button once compact', () => {
      const ref = makeRef(true)
      ref.instance['toggleCompact']()
      ref.changeDetectorRef.detectChanges()

      expect(query(ref, '.shell-sidebar__compact-ns-btn')).toBeNull()
      const badges = host(ref).querySelectorAll('.namespace-badges__item')
      expect(badges).toHaveLength(2)
      expect(query(ref, '.namespace-badges__item--active')?.getAttribute('aria-label')).toBe('whoz-sprint')
    })

    it('switches namespace from a badge once compact', () => {
      const ref = makeRef(true)
      ref.instance['toggleCompact']()
      ref.changeDetectorRef.detectChanges()
      const selected: NamespaceListItem[] = []
      ref.instance.namespaceSelected.subscribe((item) => selected.push(item))

      host(ref).querySelectorAll<HTMLButtonElement>('.namespace-badges__item')[1].click()

      expect(selected.map((item) => item.id)).toEqual(['ns-2'])
    })

    it('keeps the single namespace button once compact when the mode is off', () => {
      const ref = makeRef(false)
      ref.instance['toggleCompact']()
      ref.changeDetectorRef.detectChanges()

      expect(query(ref, '.shell-sidebar__compact-ns-btn')).not.toBeNull()
      expect(query(ref, 'agentos-namespace-badges')).toBeNull()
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
      expect(button.classList).toContain('shell-sidebar__new-case-icon')
      expect(button.classList).toContain('ds-icon-button--filled')
      expect(button.disabled).toBe(disabled)
      expect(button.title).toBe(title)

      button.click()

      expect(emissions()).toBe(disabled ? 0 : 1)
    })
  })

  describe('Release version', () => {
    const versionLines = (ref: ComponentRef<ShellSidebarComponent>) =>
      host(ref).querySelectorAll<HTMLElement>('agentos-app-version')

    it('is shown under the user block when expanded, in the bottom bar column and not inside it', () => {
      const ref = makeComponentRef()

      expect(versionLines(ref)).toHaveLength(1)
      const line = versionLines(ref)[0]
      expect(line.textContent?.trim()).toBe('v1.0.0')
      expect(line.classList).toContain('shell-sidebar__version')
      expect(line.closest('.shell-sidebar__bottom')).toBeNull()
      expect(line.previousElementSibling?.classList).toContain('shell-sidebar__bottom')
      expect(line.querySelector('p')!.classList).not.toContain('app-version--center')
    })

    it('is centred under the avatar button of the compact rail', () => {
      const ref = makeComponentRef()
      ref.instance['toggleCompact']()
      ref.changeDetectorRef.detectChanges()

      expect(versionLines(ref)).toHaveLength(1)
      const line = versionLines(ref)[0]
      expect(line.classList).toContain('shell-sidebar__version--rail')
      expect(line.previousElementSibling?.classList).toContain('shell-sidebar__user-avatar-btn')
      expect(line.querySelector('p')!.classList).toContain('app-version--center')
    })

    it('is not shown in "All at once" mode, expanded or compact', () => {
      const ref = makeComponentRef()
      ref.setInput('allNamespaces', true)
      ref.changeDetectorRef.detectChanges()
      expect(versionLines(ref)).toHaveLength(0)

      ref.instance['toggleCompact']()
      ref.changeDetectorRef.detectChanges()
      expect(versionLines(ref)).toHaveLength(0)
    })
  })

  describe('Projects tree and Recent (#2121)', () => {
    const projects = [
      { id: 'p-1', namespaceId: 'ns-1', name: 'Alpha', accessible: true, role: 'MEMBER' },
      { id: 'p-2', namespaceId: 'ns-1', name: 'Secret', accessible: false, role: null },
    ]

    it('is not shown by default: a guest has no namespace and so no list', () => {
      const ref = makeComponentRef()
      ref.setInput('projects', projects)
      ref.changeDetectorRef.detectChanges()

      expect(host(ref).querySelector('agentos-project-tree')).toBeNull()
      expect(host(ref).querySelector('.shell-sidebar__recent-header')).toBeNull()
    })

    it('is shown above Recent when asked, and relays what is clicked', () => {
      const ref = makeComponentRef()
      ref.setInput('showProjects', true)
      ref.setInput('projects', projects)
      ref.changeDetectorRef.detectChanges()
      const actions: unknown[] = []
      ref.instance.projectAction.subscribe((action) => actions.push(action))

      const rows = host(ref).querySelectorAll<HTMLButtonElement>('.project-tree__item')
      expect(Array.from(rows).map((row) => row.disabled)).toEqual([false, true])
      rows[0].click()

      expect(actions).toEqual([{ kind: 'open-project', projectId: 'p-1' }])
      expect(host(ref).querySelector('.shell-sidebar__recent-header')).not.toBeNull()
    })

    it('has a Recent title and no + any more', () => {
      const ref = makeComponentRef()
      ref.setInput('showProjects', true)
      ref.changeDetectorRef.detectChanges()

      expect(host(ref).querySelector('.shell-sidebar__recent-title')?.textContent?.trim()).toBe('Recent')
      expect(host(ref).querySelector('.shell-sidebar__recent-header button')).toBeNull()
    })

    it('lists the namespace-level cases it is given in Recent, not the cases of the place in view', () => {
      const ref = makeComponentRef()
      ref.setInput('showProjects', true)
      ref.setInput('cases', [{ id: 'in-view', namespaceId: 'ns-1', title: 'In the project' }])
      ref.setInput('recentCases', [{ id: 'recent', namespaceId: 'ns-1', title: 'At namespace level' }])
      ref.changeDetectorRef.detectChanges()

      const titles = Array.from(host(ref).querySelectorAll('.case-tree-node__name')).map((n) => n.textContent?.trim())
      expect(titles).toEqual(['At namespace level'])
    })

    it('says Recent is loading while its list has not arrived', () => {
      const ref = makeComponentRef()
      ref.setInput('showProjects', true)
      ref.setInput('recentCases', null)
      ref.changeDetectorRef.detectChanges()

      expect(host(ref).querySelector('.shell-sidebar__recent-loading')).not.toBeNull()
    })

    it('shows no Recent section to a guest, who reads no namespace level', () => {
      const ref = makeComponentRef()
      ref.setInput('showProjects', true)
      ref.setInput('projectOnly', true)
      ref.setInput('projects', projects)
      ref.changeDetectorRef.detectChanges()

      expect(host(ref).querySelector('agentos-project-tree')).not.toBeNull()
      expect(host(ref).querySelector('.shell-sidebar__recent-header')).toBeNull()
      expect(host(ref).querySelector('agentos-case-drawer')).toBeNull()
    })

    it('is not drawn above the sections in "All at once" mode (it sits in the active section)', () => {
      const ref = makeComponentRef()
      ref.setInput('allNamespaces', true)
      ref.setInput('showProjects', true)
      ref.changeDetectorRef.detectChanges()

      expect(host(ref).querySelector('agentos-project-tree')).toBeNull()
    })

    it('is drawn in the active section only, in "All at once" mode, and relays what is clicked', () => {
      const namespaces = [
        { id: 'ns-1', name: 'whoz-sprint', favorite: false, personal: false },
        { id: 'ns-2', name: 'whoz-core', favorite: false, personal: false },
      ] as NamespaceListItem[]
      const ref = makeComponentRef()
      ref.setInput('allNamespaces', true)
      ref.setInput('showProjects', true)
      ref.setInput(
        'sections',
        namespaces.map((namespace, index) => ({
          namespace,
          separatorBefore: index > 0,
          expanded: true,
          active: index === 0,
          cases: [],
          workspaces: {},
          canSwitchListMode: false,
          listMode: 'mine',
          // Only the active section has projects here: the other namespace's are not loaded.
          projects: index === 0 ? projects.filter((project) => project.accessible) : null,
        }))
      )
      ref.changeDetectorRef.detectChanges()
      const actions: unknown[] = []
      ref.instance.sectionAction.subscribe((action) => actions.push(action))

      expect(host(ref).querySelectorAll('agentos-project-tree')).toHaveLength(1)
      expect(host(ref).querySelector('.namespace-section--active agentos-project-tree')).not.toBeNull()

      host(ref).querySelectorAll<HTMLButtonElement>('.project-tree__item')[0].click()

      expect(actions).toEqual([
        { kind: 'project', namespaceId: 'ns-1', action: { kind: 'open-project', projectId: 'p-1' } },
      ])
    })

    it('keeps the Mine / All switch with Recent, also while a project is in view', () => {
      const ref = makeComponentRef()
      ref.setInput('canSwitchListMode', true)
      ref.setInput('showProjects', true)
      ref.changeDetectorRef.detectChanges()
      expect(host(ref).querySelector('.shell-sidebar__list-mode--recent')).not.toBeNull()

      ref.setInput('selectedProjectId', 'p-1')
      ref.changeDetectorRef.detectChanges()

      expect(host(ref).querySelector('.shell-sidebar__list-mode--recent')).not.toBeNull()
    })
  })
})
