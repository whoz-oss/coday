import { signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { By } from '@angular/platform-browser'
import { provideRouter } from '@angular/router'
import { Case, NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { CompanionNavigationService } from '../../../services/companion-navigation.service'
import { BrowserNotificationService } from '../../../services/browser-notification.service'
import { CompanionPipService } from '../../../services/companion-pip.service'
import { NotificationInboxStateService } from '../../../services/notification-inbox-state.service'
import { CaseDrawerComponent } from '../../case-drawer/case-drawer.component'
import { NamespaceMenuComponent } from '../namespace-menu/namespace-menu.component'
import { NamespaceSectionsComponent, NamespaceSectionView } from '../namespace-sections/namespace-sections.component'
import { ShellUserMenuComponent } from '../shell-user-menu/shell-user-menu.component'
import { ShellCaseSwitcherMobileComponent } from './shell-case-switcher-mobile.component'

/** A case modified [minutesAgo] minutes ago, so every case of a test falls in the same day group. */
const makeCase = (id: string, overrides: Partial<Case> & { favorite?: boolean } = {}, minutesAgo = 0): Case =>
  ({
    id,
    namespaceId: 'ns',
    title: id,
    modified: new Date(Date.now() - minutesAgo * 60_000).toISOString(),
    ...overrides,
  }) as unknown as Case

/** Mount the drawer open, with the required inputs set. The fixture host is attached to the document. */
function mount(cases: Case[], activeCaseId: string | null = null): ComponentFixture<ShellCaseSwitcherMobileComponent> {
  const fixture = TestBed.createComponent(ShellCaseSwitcherMobileComponent)
  fixture.componentRef.setInput('open', true)
  fixture.componentRef.setInput('cases', cases)
  fixture.componentRef.setInput('activeCaseId', activeCaseId)
  fixture.componentRef.setInput('userInitials', 'AB')
  fixture.componentRef.setInput('userName', 'Alice B')
  fixture.componentRef.setInput('isAdmin', false)
  fixture.componentRef.setInput('isDark', false)
  fixture.componentRef.setInput('showToolCalls', false)
  fixture.detectChanges()
  return fixture
}

function root(fixture: ComponentFixture<ShellCaseSwitcherMobileComponent>): HTMLElement {
  return fixture.nativeElement as HTMLElement
}

function rowTitles(fixture: ComponentFixture<ShellCaseSwitcherMobileComponent>): string[] {
  return Array.from(root(fixture).querySelectorAll('.case-tree-node__name')).map((n) => n.textContent?.trim() ?? '')
}

function drawerOf(fixture: ComponentFixture<ShellCaseSwitcherMobileComponent>): CaseDrawerComponent {
  return fixture.debugElement.query(By.directive(CaseDrawerComponent)).componentInstance as CaseDrawerComponent
}

describe('ShellCaseSwitcherMobileComponent', () => {
  beforeEach(() => {
    // The drawer header holds a notification bell, which starts the inbox state and reads its signals.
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
            start: jest.fn(),
            setOpen: jest.fn(),
          },
        },
        { provide: CompanionNavigationService, useValue: { navigateTo: jest.fn() } },
      ],
    })
  })

  afterEach(() => {
    TestBed.resetTestingModule()
  })

  describe('header', () => {
    const namespace = (id: string, name: string): NamespaceListItem => ({ id, name }) as NamespaceListItem

    it('holds the namespace picker, the notification bell and the close button', () => {
      const fixture = mount([makeCase('a')])
      fixture.componentRef.setInput('selectedNamespace', namespace('ns-1', 'Acme'))
      fixture.detectChanges()

      const header = root(fixture).querySelector('.mobile-drawer__header')!
      expect(header.querySelector('.mobile-drawer__ns-name')?.textContent?.trim()).toBe('Acme')
      expect(header.querySelector('.mobile-drawer__ns-mark')?.textContent?.trim()).toBe('A')
      expect(header.querySelector('agentos-notification-bell')).not.toBeNull()
      expect(header.querySelector('.mobile-drawer__close-btn')).not.toBeNull()
    })

    it('asks the shell to toggle the namespace menu when the picker is clicked', () => {
      const fixture = mount([makeCase('a')])
      const toggles: MouseEvent[] = []
      fixture.componentInstance.nsMenuToggled.subscribe((event) => toggles.push(event))

      root(fixture).querySelector<HTMLButtonElement>('.mobile-drawer__ns-btn')!.click()

      expect(toggles).toHaveLength(1)
    })

    it('shows the namespace menu while it is open, and re-emits its choices', () => {
      const fixture = mount([makeCase('a')])
      const acme = namespace('ns-1', 'Acme')
      fixture.componentRef.setInput('namespaces', [acme, namespace('ns-2', 'Beta')])
      fixture.componentRef.setInput('selectedNamespace', acme)
      expect(root(fixture).querySelector('agentos-namespace-menu')).toBeNull()

      fixture.componentRef.setInput('nsMenuOpen', true)
      fixture.detectChanges()

      const menu = fixture.debugElement.query(By.directive(NamespaceMenuComponent))
      expect(menu).not.toBeNull()
      const selected: NamespaceListItem[] = []
      const closed: Event[] = []
      fixture.componentInstance.namespaceSelected.subscribe((ns) => selected.push(ns))
      fixture.componentInstance.nsMenuClosed.subscribe((event) => closed.push(event))

      const beta = namespace('ns-2', 'Beta')
      ;(menu.componentInstance as NamespaceMenuComponent).namespaceSelected.emit(beta)
      // Escape anywhere in the popover (here, in the filter) asks the shell to close the menu.
      root(fixture)
        .querySelector('.mobile-drawer__ns-menu input[type=search]')!
        .dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }))

      expect(selected).toEqual([beta])
      expect(closed).toHaveLength(1)
    })

    it('offers the Configure row in the open namespace menu, and re-emits it', () => {
      const fixture = mount([makeCase('a')])
      const acme = namespace('ns-1', 'Acme')
      fixture.componentRef.setInput('namespaces', [acme])
      fixture.componentRef.setInput('selectedNamespace', acme)
      fixture.componentRef.setInput('nsMenuOpen', true)
      fixture.detectChanges()
      let configured = 0
      fixture.componentInstance.configureNamespaceRequested.subscribe(() => configured++)

      const row = root(fixture).querySelector<HTMLButtonElement>('.namespace-menu__item--config')!
      expect(row.textContent).toContain('Configure Acme')
      row.click()

      expect(configured).toBe(1)
    })

    it('offers no Configure row in the open namespace menu in project-only mode', () => {
      const fixture = mount([makeCase('a')])
      const acme = namespace('ns-1', 'Acme')
      fixture.componentRef.setInput('namespaces', [acme])
      fixture.componentRef.setInput('selectedNamespace', acme)
      fixture.componentRef.setInput('projectOnly', true)
      fixture.componentRef.setInput('nsMenuOpen', true)
      fixture.detectChanges()

      expect(root(fixture).querySelector('agentos-namespace-menu')).not.toBeNull()
      expect(root(fixture).querySelector('.namespace-menu__item--config')).toBeNull()
    })

    it('closes the namespace menu from its backdrop', () => {
      const fixture = mount([makeCase('a')])
      fixture.componentRef.setInput('nsMenuOpen', true)
      fixture.detectChanges()
      const closed: Event[] = []
      fixture.componentInstance.nsMenuClosed.subscribe((event) => closed.push(event))

      root(fixture).querySelector<HTMLElement>('.mobile-drawer__ns-backdrop')!.click()

      expect(closed).toHaveLength(1)
    })
  })

  it('embeds the shared case drawer in its expanded (non compact) mode', () => {
    const fixture = mount([makeCase('a')])

    expect(fixture.debugElement.query(By.directive(CaseDrawerComponent))).not.toBeNull()
    expect(drawerOf(fixture).compact()).toBe(false)
    expect(root(fixture).querySelector('.case-drawer-compact')).toBeNull()
  })

  it('renders the shared drawer in mobile mode, so star and kebab are always visible', () => {
    const fixture = mount([makeCase('a')])

    expect(drawerOf(fixture).mobile()).toBe(true)
  })

  it('nests a sub-case under its parent instead of listing it as a top-level row', () => {
    const fixture = mount([makeCase('parent'), makeCase('child', { parentCaseId: 'parent' })])

    expect(root(fixture).querySelectorAll('.case-tree-node__row')).toHaveLength(1)
    expect(rowTitles(fixture)).toEqual(['parent'])
    const toggle = root(fixture).querySelector<HTMLButtonElement>('.case-tree-node__toggle')
    expect(toggle).not.toBeNull()

    toggle!.click()
    fixture.detectChanges()

    expect(rowTitles(fixture)).toEqual(['parent', 'child'])
  })

  it('lists the roots newest first, whatever the order of the API', () => {
    const fixture = mount([makeCase('old', {}, 30), makeCase('new', {}, 1), makeCase('mid', {}, 10)])

    expect(rowTitles(fixture)).toEqual(['new', 'mid', 'old'])
  })

  it('groups the favorites under "Favorites", not "Pinned"', () => {
    const fixture = mount([makeCase('plain'), makeCase('fav', { favorite: true })])

    const labels = Array.from(root(fixture).querySelectorAll('.case-drawer-list__group-label')).map((n) =>
      n.textContent?.trim()
    )
    expect(labels[0]).toBe('Favorites')
    expect(labels).not.toContain('Pinned')
  })

  it('expands the parent of the active case', () => {
    const fixture = mount([makeCase('parent'), makeCase('child', { parentCaseId: 'parent' })], 'child')

    expect(rowTitles(fixture)).toEqual(['parent', 'child'])
  })

  it('filters like the fixed menu: a flat list of the matches, at any depth', () => {
    const fixture = mount([
      makeCase('parent', { title: 'Alpha' }),
      makeCase('child', { title: 'Zebra', parentCaseId: 'parent' }),
    ])
    const input = root(fixture).querySelector<HTMLInputElement>('.mobile-drawer__search-input')!

    input.value = 'zebra'
    input.dispatchEvent(new Event('input'))
    fixture.detectChanges()

    expect(rowTitles(fixture)).toEqual(['Zebra'])
  })

  it('names the case filter', () => {
    const fixture = mount([makeCase('a')])
    const input = root(fixture).querySelector<HTMLInputElement>('.mobile-drawer__search-input')!

    expect(input.getAttribute('aria-label')).toBe('Filter cases')
    expect(input.classList).toContain('ds-control--search')
  })

  it('emits caseSelected when a row is clicked', () => {
    const fixture = mount([makeCase('a')])
    const selected: string[] = []
    fixture.componentInstance.caseSelected.subscribe((id) => selected.push(id))

    root(fixture).querySelector<HTMLButtonElement>('.case-tree-node__select')!.click()

    expect(selected).toEqual(['a'])
  })

  describe('user menu', () => {
    function menuItem(
      fixture: ComponentFixture<ShellCaseSwitcherMobileComponent>,
      label: string
    ): HTMLButtonElement | undefined {
      root(fixture).querySelector<HTMLButtonElement>('.mobile-drawer__user-btn')!.click()
      fixture.detectChanges()
      return Array.from(
        root(fixture).querySelectorAll<HTMLButtonElement>('.mobile-drawer__user-menu .ds-menu-item')
      ).find((item) => item.textContent?.includes(label))
    }

    it('opens the user settings page from "User settings"', () => {
      const fixture = mount([makeCase('a')])
      const paths: string[] = []
      fixture.componentInstance.navigateTo.subscribe((path) => paths.push(path))

      menuItem(fixture, 'User settings')!.click()

      expect(paths).toEqual(['/agentos/user'])
    })

    it('has no "Notification preferences" item: they live in the user settings', () => {
      const fixture = mount([makeCase('a')])

      expect(menuItem(fixture, 'User settings')).toBeDefined()
      expect(menuItem(fixture, 'Notification preferences')).toBeUndefined()
    })
  })

  it('re-emits every action of the shared drawer on its own outputs', () => {
    const fixture = mount([makeCase('a')])
    const component = fixture.componentInstance
    const killed: string[] = []
    const renamed: Array<{ id: string; title: string }> = []
    const deleted: string[] = []
    const starred: Array<{ id: string; starred: boolean }> = []
    const subCases: string[] = []
    component.killRequested.subscribe((id) => killed.push(id))
    component.renameRequested.subscribe((e) => renamed.push(e))
    component.deleteRequested.subscribe((id) => deleted.push(id))
    component.starToggled.subscribe((e) => starred.push(e))
    component.subCaseCreateRequested.subscribe((id) => subCases.push(id))

    const drawer = drawerOf(fixture)
    drawer.killRequested.emit('a')
    drawer.renameRequested.emit({ id: 'a', title: 'New' })
    drawer.deleteRequested.emit('a')
    drawer.starToggled.emit({ id: 'a', starred: true })
    drawer.subCaseCreateRequested.emit('a')

    expect(killed).toEqual(['a'])
    expect(renamed).toEqual([{ id: 'a', title: 'New' }])
    expect(deleted).toEqual(['a'])
    expect(starred).toEqual([{ id: 'a', starred: true }])
    expect(subCases).toEqual(['a'])
  })

  describe('All at once', () => {
    // The shared user menu hosts the device toggles (alerts, Companion), which inject their own services.
    beforeEach(() => {
      TestBed.configureTestingModule({
        providers: [
          { provide: BrowserNotificationService, useValue: { isSupported: () => false, enabled: signal(false) } },
          { provide: CompanionPipService, useValue: { isSupported: () => false, companionEnabled: signal(false) } },
        ],
      })
    })

    const ns = (id: string, name: string): NamespaceListItem => ({ id, name }) as NamespaceListItem
    const section = (id: string, name: string, extra: Partial<NamespaceSectionView> = {}): NamespaceSectionView => ({
      namespace: ns(id, name),
      separatorBefore: false,
      expanded: false,
      active: false,
      cases: null,
      workspaces: {},
      canSwitchListMode: false,
      listMode: 'mine',
      ...extra,
    })

    function mountAll(
      sections: NamespaceSectionView[] = [section('a', 'Alpha'), section('b', 'Bravo')]
    ): ComponentFixture<ShellCaseSwitcherMobileComponent> {
      const fixture = mount([])
      fixture.componentRef.setInput('allNamespaces', true)
      fixture.componentRef.setInput('sections', sections)
      fixture.componentRef.setInput('themeVariant', 'default')
      fixture.detectChanges()
      return fixture
    }

    const sectionsOf = (fixture: ComponentFixture<ShellCaseSwitcherMobileComponent>): NamespaceSectionsComponent =>
      fixture.debugElement.query(By.directive(NamespaceSectionsComponent)).componentInstance
    const searchInput = (fixture: ComponentFixture<ShellCaseSwitcherMobileComponent>): HTMLInputElement =>
      root(fixture).querySelector<HTMLInputElement>('.mobile-drawer__search-input')!
    const avatarBtn = (fixture: ComponentFixture<ShellCaseSwitcherMobileComponent>): HTMLButtonElement =>
      root(fixture).querySelector<HTMLButtonElement>('.mobile-drawer__avatar-btn')!

    it('renders the sections in their mobile flavour, instead of one case list', () => {
      const fixture = mountAll()

      expect(sectionsOf(fixture).mobile()).toBe(true)
      expect(
        sectionsOf(fixture)
          .sections()
          .map((item) => item.namespace.name)
      ).toEqual(['Alpha', 'Bravo'])
      expect(root(fixture).querySelector('.mobile-drawer__list--sections')).not.toBeNull()
      // Every case list of the drawer lives inside the sections: none is rendered at the top level.
      const topLevelDrawers = fixture.debugElement
        .queryAll(By.directive(CaseDrawerComponent))
        .filter((node) => !node.nativeElement.closest('agentos-namespace-sections'))
      expect(topLevelDrawers).toHaveLength(0)
    })

    it('has no namespace picker, no Mine / All switch and no footer', () => {
      const fixture = mountAll()
      fixture.componentRef.setInput('canSwitchListMode', true)
      fixture.detectChanges()

      expect(root(fixture).querySelector('.mobile-drawer__ns-btn')).toBeNull()
      expect(root(fixture).querySelector('.mobile-drawer__list-mode')).toBeNull()
      expect(root(fixture).querySelector('.mobile-drawer__footer')).toBeNull()
      expect(root(fixture).querySelector('.mobile-drawer__user-btn')).toBeNull()
    })

    it('puts the close button first, then the search, the bell and the avatar in the header', () => {
      const fixture = mountAll()
      const header = root(fixture).querySelector('.mobile-drawer__header')!
      const children = Array.from(header.children)

      expect(children[0].classList.contains('mobile-drawer__close-btn')).toBe(true)
      expect(children[1].querySelector('.mobile-drawer__search-input')).not.toBeNull()
      expect(children[2].tagName.toLowerCase()).toBe('agentos-notification-bell')
      expect(children[3].querySelector('.mobile-drawer__avatar-btn')).not.toBeNull()
    })

    it('closes from the close button', () => {
      const fixture = mountAll()
      let closed = 0
      fixture.componentInstance.closed.subscribe(() => closed++)

      root(fixture).querySelector<HTMLButtonElement>('.mobile-drawer__close-btn')!.click()

      expect(closed).toBe(1)
    })

    it('searches every namespace, and hands the text to the shell and to the sections', () => {
      const fixture = mountAll()
      const emitted: string[] = []
      fixture.componentInstance.filterQuery.subscribe((value) => emitted.push(value))
      expect(searchInput(fixture).placeholder).toBe('Search all namespaces…')

      searchInput(fixture).value = 'plan'
      searchInput(fixture).dispatchEvent(new Event('input'))
      fixture.detectChanges()

      expect(fixture.componentInstance.filterQuery()).toBe('plan')
      expect(emitted).toEqual(['plan'])
      expect(sectionsOf(fixture).filterQuery()).toBe('plan')
    })

    it('shows the text the shell gives it back in the search box', () => {
      const fixture = mountAll()

      fixture.componentRef.setInput('filterQuery', 'roadmap')
      fixture.detectChanges()

      expect(searchInput(fixture).value).toBe('roadmap')
    })

    it('passes what the sections need: unread, search state and the namespace list line', () => {
      const fixture = mountAll()
      const hidden = [ns('x', 'X')]
      fixture.componentRef.setInput('unreadNamespaceIds', new Set(['a']))
      fixture.componentRef.setInput('unreadCaseIds', new Set(['c-1']))
      fixture.componentRef.setInput('searching', true)
      fixture.componentRef.setInput('hiddenNamespaces', hidden)
      fixture.componentRef.setInput('canShowLess', true)
      fixture.componentRef.setInput('activeCaseId', 'c-1')
      fixture.detectChanges()
      const sections = sectionsOf(fixture)

      expect(sections.unreadNamespaceIds().has('a')).toBe(true)
      expect(sections.unreadCaseIds().has('c-1')).toBe(true)
      expect(sections.searching()).toBe(true)
      expect(sections.hiddenNamespaces()).toEqual(hidden)
      expect(sections.canShowLess()).toBe(true)
      expect(sections.activeCaseId()).toBe('c-1')
    })

    it('re-emits the actions of the sections on sectionAction', () => {
      const fixture = mountAll()
      const actions: unknown[] = []
      fixture.componentInstance.sectionAction.subscribe((action) => actions.push(action))

      sectionsOf(fixture).action.emit({ kind: 'select-case', namespaceId: 'a', caseId: 'c-1' })

      expect(actions).toEqual([{ kind: 'select-case', namespaceId: 'a', caseId: 'c-1' }])
    })

    it('re-emits the Show more / Show less line on namespaceListToggled', () => {
      const fixture = mountAll()
      let toggled = 0
      fixture.componentInstance.namespaceListToggled.subscribe(() => toggled++)

      sectionsOf(fixture).showAllToggled.emit()

      expect(toggled).toBe(1)
    })

    describe('avatar and user menu', () => {
      const menuOf = (fixture: ComponentFixture<ShellCaseSwitcherMobileComponent>): ShellUserMenuComponent =>
        fixture.debugElement.query(By.directive(ShellUserMenuComponent)).componentInstance

      it('opens the shared user menu from the avatar, and closes it with the avatar again', () => {
        const fixture = mountAll()
        expect(avatarBtn(fixture).getAttribute('aria-label')).toBe('User menu')
        expect(avatarBtn(fixture).getAttribute('aria-expanded')).toBe('false')
        expect(root(fixture).querySelector('.shell-user-menu__overlay')).toBeNull()

        avatarBtn(fixture).click()
        fixture.detectChanges()

        expect(avatarBtn(fixture).getAttribute('aria-expanded')).toBe('true')
        expect(menuOf(fixture).open()).toBe(true)
        expect(menuOf(fixture).variant()).toBe('topbar')
        expect(root(fixture).querySelector('.shell-user-menu__overlay')).not.toBeNull()

        avatarBtn(fixture).click()
        fixture.detectChanges()

        expect(menuOf(fixture).open()).toBe(false)
      })

      it('gives the menu the state it displays', () => {
        const fixture = mountAll()
        fixture.componentRef.setInput('isAdmin', true)
        fixture.componentRef.setInput('isDark', true)
        fixture.componentRef.setInput('canToggleMode', false)
        fixture.componentRef.setInput('showToolCalls', true)
        fixture.componentRef.setInput('themeVariant', 'forest')
        fixture.detectChanges()
        const menu = menuOf(fixture)

        expect(menu.isAdmin()).toBe(true)
        expect(menu.isDark()).toBe(true)
        expect(menu.canToggleMode()).toBe(false)
        expect(menu.showToolCalls()).toBe(true)
        expect(menu.themeVariant()).toBe('forest')
      })

      it('navigates, closes the menu and the drawer from a menu entry', () => {
        const fixture = mountAll()
        const paths: string[] = []
        let closed = 0
        fixture.componentInstance.navigateTo.subscribe((path) => paths.push(path))
        fixture.componentInstance.closed.subscribe(() => closed++)
        avatarBtn(fixture).click()
        fixture.detectChanges()

        menuOf(fixture).navigateTo.emit('/agentos/user')
        fixture.detectChanges()

        expect(paths).toEqual(['/agentos/user'])
        expect(closed).toBe(1)
        expect(menuOf(fixture).open()).toBe(false)
      })

      it('closes the menu when its backdrop is used', () => {
        const fixture = mountAll()
        avatarBtn(fixture).click()
        fixture.detectChanges()

        menuOf(fixture).closed.emit(new Event('click'))
        fixture.detectChanges()

        expect(menuOf(fixture).open()).toBe(false)
      })

      it.each([
        { name: 'themeToggled', pick: (c: ShellCaseSwitcherMobileComponent) => c.themeToggled },
        { name: 'toolCallsToggled', pick: (c: ShellCaseSwitcherMobileComponent) => c.toolCallsToggled },
      ])('re-emits $name and closes the menu', ({ name, pick }) => {
        const fixture = mountAll()
        let emitted = 0
        pick(fixture.componentInstance).subscribe(() => emitted++)
        avatarBtn(fixture).click()
        fixture.detectChanges()

        const menu = menuOf(fixture)
        ;(name === 'themeToggled' ? menu.themeToggled : menu.toolCallsToggled).emit()
        fixture.detectChanges()

        expect(emitted).toBe(1)
        expect(menuOf(fixture).open()).toBe(false)
      })

      it('re-emits the theme variant picked and closes the menu', () => {
        const fixture = mountAll()
        const variants: string[] = []
        fixture.componentInstance.themeVariantChanged.subscribe((variant) => variants.push(variant))
        avatarBtn(fixture).click()
        fixture.detectChanges()

        menuOf(fixture).themeVariantChanged.emit('forest')
        fixture.detectChanges()

        expect(variants).toEqual(['forest'])
        expect(menuOf(fixture).open()).toBe(false)
      })
    })

    it('leaves the Menu mode untouched when allNamespaces is off', () => {
      const fixture = mount([makeCase('a')])
      fixture.componentRef.setInput('sections', [section('a', 'Alpha')])
      fixture.detectChanges()

      expect(root(fixture).querySelector('agentos-namespace-sections')).toBeNull()
      expect(root(fixture).querySelector('.mobile-drawer__ns-btn')).not.toBeNull()
      expect(root(fixture).querySelector('.mobile-drawer__footer')).not.toBeNull()
      expect(searchInput(fixture).placeholder).toBe('Filter cases…')
    })
  })

  describe('modal', () => {
    const dialog = (fixture: ComponentFixture<ShellCaseSwitcherMobileComponent>) =>
      root(fixture).querySelector<HTMLElement>('[role="dialog"]')!

    it('is a modal dialog named Cases', () => {
      const fixture = mount([makeCase('a')])

      expect(dialog(fixture).getAttribute('aria-modal')).toBe('true')
      expect(dialog(fixture).getAttribute('aria-label')).toBe('Cases')
    })

    it('closes on Escape typed inside', () => {
      const fixture = mount([makeCase('a')])
      let closed = 0
      fixture.componentInstance.closed.subscribe(() => closed++)

      root(fixture)
        .querySelector<HTMLElement>('.mobile-drawer__ns-btn')!
        .dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))

      expect(closed).toBe(1)
    })

    it('closes the namespace menu only, not the drawer, on Escape typed in the menu', () => {
      const fixture = mount([makeCase('a')])
      fixture.componentRef.setInput('nsMenuOpen', true)
      fixture.detectChanges()
      let closed = 0
      let menuClosed = 0
      fixture.componentInstance.closed.subscribe(() => closed++)
      fixture.componentInstance.nsMenuClosed.subscribe(() => menuClosed++)

      root(fixture)
        .querySelector<HTMLElement>('.mobile-drawer__ns-menu')!
        .dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))

      expect(menuClosed).toBe(1)
      expect(closed).toBe(0)
    })

    it('moves the focus inside on open', async () => {
      // Attached to the document before the first render: a detached element cannot take the focus.
      const fixture = TestBed.createComponent(ShellCaseSwitcherMobileComponent)
      document.body.appendChild(root(fixture))
      try {
        fixture.componentRef.setInput('open', true)
        fixture.componentRef.setInput('cases', [makeCase('a')])
        fixture.componentRef.setInput('activeCaseId', null)
        fixture.componentRef.setInput('userInitials', 'AB')
        fixture.componentRef.setInput('userName', 'Alice B')
        fixture.componentRef.setInput('isAdmin', false)
        fixture.componentRef.setInput('isDark', false)
        fixture.componentRef.setInput('showToolCalls', false)
        fixture.detectChanges()
        await fixture.whenStable()
        fixture.detectChanges()

        expect(dialog(fixture).contains(document.activeElement)).toBe(true)
        expect(document.activeElement).not.toBe(document.body)
      } finally {
        root(fixture).remove()
      }
    })
  })

  describe('Recent (#2158)', () => {
    it('has a title and no + any more: the New case button of the top bar is the way to create a case', () => {
      const fixture = mount([makeCase('a')])
      fixture.componentRef.setInput('showProjects', true)
      fixture.detectChanges()

      expect(root(fixture).querySelector('.mobile-drawer__recent-title')?.textContent?.trim()).toBe('Recent')
      expect(root(fixture).querySelector('.mobile-drawer__recent-new')).toBeNull()
      expect(root(fixture).querySelector('.mobile-drawer__recent-header button')).toBeNull()
    })
  })
})
