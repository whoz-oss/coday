import { ApplicationRef, ComponentRef, createComponent, EnvironmentInjector, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { provideRouter } from '@angular/router'
import { NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { NotificationInboxStateService } from '../../../services/notification-inbox-state.service'
import { ShellTopbarMobileComponent } from './shell-topbar-mobile.component'

/**
 * The top bar hosts the notification bell, which reads the inbox state: a stub of it, since these specs are about the
 * namespace picker and must not open the global stream.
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

const namespaces = [
  { id: 'ns-1', name: 'whoz-sprint', favorite: true },
  { id: 'ns-2', name: 'whoz-core', favorite: true },
] as NamespaceListItem[]

function makeComponentRef(
  options: {
    selected?: boolean
    nsMenuOpen?: boolean
    allNamespaces?: boolean
    navUnread?: boolean
    projectOnly?: boolean
  } = {}
): ComponentRef<ShellTopbarMobileComponent> {
  provideInboxStub()
  const environmentInjector = TestBed.inject(EnvironmentInjector)
  const appRef = TestBed.inject(ApplicationRef)

  const ref = createComponent(ShellTopbarMobileComponent, { environmentInjector })
  appRef.attachView(ref.hostView)
  document.body.appendChild(ref.location.nativeElement)

  ref.setInput('selectedNamespace', options.selected === false ? null : namespaces[0])
  ref.setInput('namespaces', namespaces)
  ref.setInput('nsMenuOpen', options.nsMenuOpen ?? false)
  if (options.allNamespaces !== undefined) ref.setInput('allNamespaces', options.allNamespaces)
  if (options.navUnread !== undefined) ref.setInput('navUnread', options.navUnread)
  if (options.projectOnly !== undefined) ref.setInput('projectOnly', options.projectOnly)
  ref.changeDetectorRef.detectChanges()

  return ref
}

function query<T extends HTMLElement>(ref: ComponentRef<ShellTopbarMobileComponent>, selector: string): T | null {
  return (ref.location.nativeElement as HTMLElement).querySelector<T>(selector)
}

/** Counts the emissions of the namespace picker outputs of the top bar. */
function spyOutputs(ref: ComponentRef<ShellTopbarMobileComponent>) {
  const counts = { configure: 0, toggled: 0, closed: 0 }
  ref.instance.configureNamespaceRequested.subscribe(() => counts.configure++)
  ref.instance.nsMenuToggled.subscribe(() => counts.toggled++)
  ref.instance.nsMenuClosed.subscribe(() => counts.closed++)
  return counts
}

describe('ShellTopbarMobileComponent', () => {
  afterEach(() => {
    document.querySelectorAll('agentos-shell-topbar-mobile').forEach((node) => node.remove())
    TestBed.resetTestingModule()
  })

  describe('configure gear', () => {
    it('is rendered, whatever the role, with a selected namespace', () => {
      const ref = makeComponentRef()

      const gear = query<HTMLButtonElement>(ref, '.shell-topbar-mobile__ns-gear')!
      expect(gear).not.toBeNull()
      expect(gear.getAttribute('aria-label')).toBe('Configure whoz-sprint')
      expect(gear.title).toBe('Configure whoz-sprint')
      // A button cannot nest a button: the gear is a sibling of the trigger
      expect(query(ref, '.shell-topbar-mobile__ns-btn')!.contains(gear)).toBe(false)
      expect(query(ref, '.shell-topbar-mobile__ns-gear-slot')).not.toBeNull()
    })

    it('is not rendered, nor its slot, without a selected namespace', () => {
      const ref = makeComponentRef({ selected: false })

      expect(query(ref, '.shell-topbar-mobile__ns-gear')).toBeNull()
      expect(query(ref, '.shell-topbar-mobile__ns-gear-slot')).toBeNull()
    })

    it('renders neither the gear nor its slot in project-only mode', () => {
      const ref = makeComponentRef({ projectOnly: true })

      expect(query(ref, '.shell-topbar-mobile__ns-btn')).not.toBeNull()
      expect(query(ref, '.shell-topbar-mobile__ns-gear')).toBeNull()
      expect(query(ref, '.shell-topbar-mobile__ns-gear-slot')).toBeNull()
    })

    it('emits configureNamespaceRequested, and does not toggle the menu, on click', () => {
      const ref = makeComponentRef()
      const counts = spyOutputs(ref)

      query<HTMLButtonElement>(ref, '.shell-topbar-mobile__ns-gear')!.click()

      expect(counts).toEqual({ configure: 1, toggled: 0, closed: 0 })
    })

    it('emits configureNamespaceRequested once, and neither toggles nor closes the menu, when it is open', () => {
      const ref = makeComponentRef({ nsMenuOpen: true })
      const counts = spyOutputs(ref)

      query<HTMLButtonElement>(ref, '.shell-topbar-mobile__ns-gear')!.click()

      expect(counts).toEqual({ configure: 1, toggled: 0, closed: 0 })
    })

    it('leaves a click on the trigger toggling the menu, without configuring', () => {
      const ref = makeComponentRef()
      const counts = spyOutputs(ref)

      query<HTMLButtonElement>(ref, '.shell-topbar-mobile__ns-btn')!.click()

      expect(counts).toEqual({ configure: 0, toggled: 1, closed: 0 })
    })
  })

  describe('namespace menu', () => {
    it('has no Configure row in the open dropdown: the gear carries it', () => {
      const ref = makeComponentRef({ nsMenuOpen: true })

      expect(query(ref, 'agentos-namespace-menu')).not.toBeNull()
      expect(query(ref, '.namespace-menu__item--config')).toBeNull()
    })

    it('asks to close the menu once, and prevents the key, on Escape anywhere in the popover', () => {
      const ref = makeComponentRef({ nsMenuOpen: true })
      const counts = spyOutputs(ref)
      const escape = new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true })

      query(ref, '.shell-topbar-mobile__ns-menu input[type=search]')!.dispatchEvent(escape)

      expect(escape.defaultPrevented).toBe(true)
      expect(counts).toEqual({ configure: 0, toggled: 0, closed: 1 })
    })
  })

  describe('All at once', () => {
    it('shows the active namespace as a label, with no picker, no gear and no logo', () => {
      const ref = makeComponentRef({ allNamespaces: true })

      expect(query(ref, '.shell-topbar-mobile__ns-btn')).toBeNull()
      expect(query(ref, '.shell-topbar-mobile__ns-gear')).toBeNull()
      expect(query(ref, '.shell-topbar-mobile__ns-gear-slot')).toBeNull()
      expect(query(ref, '.shell-topbar-mobile__logo-img')).toBeNull()
      expect(query(ref, 'agentos-namespace-menu')).toBeNull()
      const label = query<HTMLButtonElement>(ref, '.shell-topbar-mobile__ns-label')!
      expect(label.querySelector('.shell-topbar-mobile__ns-label-name')?.textContent?.trim()).toBe('whoz-sprint')
      expect(label.querySelector('.shell-topbar-mobile__ns-label-mark')?.textContent?.trim()).toBe('WS')
      expect(label.getAttribute('aria-label')).toBe('Open cases of whoz-sprint')
    })

    it('opens the drawer when the label is tapped, from the label and from the hamburger', () => {
      const ref = makeComponentRef({ allNamespaces: true })
      let toggled = 0
      ref.instance.drawerToggled.subscribe(() => toggled++)

      query<HTMLButtonElement>(ref, '.shell-topbar-mobile__ns-label')!.click()
      query<HTMLButtonElement>(ref, '.shell-topbar-mobile__hamburger')!.click()

      expect(toggled).toBe(2)
    })

    it('keeps the bell and the new case button', () => {
      const ref = makeComponentRef({ allNamespaces: true })
      let created = 0
      ref.instance.createRequested.subscribe(() => created++)

      expect(query(ref, 'agentos-notification-bell')).not.toBeNull()
      query<HTMLButtonElement>(ref, '.shell-topbar-mobile__new-btn')!.click()

      expect(created).toBe(1)
    })

    it('shows no dot on the hamburger while nothing is unread', () => {
      const ref = makeComponentRef({ allNamespaces: true, navUnread: false })

      expect(query(ref, '.shell-topbar-mobile__hamburger-dot')).toBeNull()
      expect(query(ref, '.shell-topbar-mobile__hamburger')!.title).toBe('Cases')
    })

    it('shows a dot on the hamburger while a notification is unread', () => {
      const ref = makeComponentRef({ allNamespaces: true, navUnread: true })

      expect(query(ref, '.shell-topbar-mobile__hamburger-dot')).not.toBeNull()
      expect(query(ref, '.shell-topbar-mobile__hamburger')!.title).toBe('Cases, unread notifications')
    })

    it('falls back on a neutral label while no namespace is selected', () => {
      const ref = makeComponentRef({ allNamespaces: true, selected: false })

      expect(query(ref, '.shell-topbar-mobile__ns-label')!.getAttribute('aria-label')).toBe(
        'Open cases of the namespace'
      )
      expect(query(ref, '.shell-topbar-mobile__ns-label-mark')?.textContent?.trim()).toBe('?')
    })
  })

  describe('New case button', () => {
    it('is offered by default', () => {
      const ref = makeComponentRef()

      expect(query(ref, '.shell-topbar-mobile__new-btn')).not.toBeNull()
    })

    // One component per test: makeComponentRef configures the testing module, which cannot be done twice in a test.
    it('is not rendered when canCreateCase is false, in menu mode', () => {
      const ref = makeComponentRef()
      ref.setInput('canCreateCase', false)
      ref.changeDetectorRef.detectChanges()

      expect(query(ref, '.shell-topbar-mobile__new-btn')).toBeNull()
    })

    it('is not rendered when canCreateCase is false, in "All at once"', () => {
      const ref = makeComponentRef({ allNamespaces: true })
      ref.setInput('canCreateCase', false)
      ref.changeDetectorRef.detectChanges()

      expect(query(ref, '.shell-topbar-mobile__new-btn')).toBeNull()
    })
  })

  describe('Menu mode', () => {
    it('keeps the picker, the gear and the logo, and never shows the unread dot or the label', () => {
      const ref = makeComponentRef({ navUnread: true })

      expect(query(ref, '.shell-topbar-mobile__ns-btn')).not.toBeNull()
      expect(query(ref, '.shell-topbar-mobile__ns-gear')).not.toBeNull()
      expect(query(ref, '.shell-topbar-mobile__logo-img')).not.toBeNull()
      expect(query(ref, '.shell-topbar-mobile__ns-label')).toBeNull()
      expect(query(ref, '.shell-topbar-mobile__hamburger-dot')).toBeNull()
      expect(query(ref, '.shell-topbar-mobile__hamburger')!.title).toBe('Cases')
    })
  })
})
