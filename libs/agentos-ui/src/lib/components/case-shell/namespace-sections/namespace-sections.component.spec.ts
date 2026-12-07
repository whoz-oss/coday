import { ComponentFixture, TestBed } from '@angular/core/testing'
import { Case, CaseStatusEnum, NamespaceListItem, NamespaceListItemRoleEnum } from '@whoz-oss/agentos-api-client'
import {
  NamespaceSectionAction,
  NamespaceSectionsComponent,
  NamespaceSectionView,
} from './namespace-sections.component'

const ns = (id: string, name: string, extra: Partial<NamespaceListItem> = {}): NamespaceListItem => ({
  id,
  name,
  role: NamespaceListItemRoleEnum.MEMBER,
  favorite: false,
  personal: false,
  ...extra,
})

const caseWith = (id: string, extra: Partial<Case> = {}): Case =>
  ({
    id,
    namespaceId: 'ns',
    title: `title ${id}`,
    status: CaseStatusEnum.IDLE,
    favorite: false,
    ...extra,
  }) as unknown as Case

const view = (namespace: NamespaceListItem, extra: Partial<NamespaceSectionView> = {}): NamespaceSectionView => ({
  namespace,
  separatorBefore: false,
  expanded: false,
  active: false,
  cases: null,
  workspaces: {},
  canConfigure: false,
  canSwitchListMode: false,
  listMode: 'mine',
  ...extra,
})

describe('NamespaceSectionsComponent', () => {
  let fixture: ComponentFixture<NamespaceSectionsComponent>
  let actions: NamespaceSectionAction[]

  function render(
    sections: NamespaceSectionView[],
    filterQuery = '',
    activeCaseId: string | null = null,
    sharedCases: Case[] = [],
    sharedView = false
  ): HTMLElement {
    fixture = TestBed.createComponent(NamespaceSectionsComponent)
    fixture.componentRef.setInput('sections', sections)
    fixture.componentRef.setInput('filterQuery', filterQuery)
    fixture.componentRef.setInput('activeCaseId', activeCaseId)
    fixture.componentRef.setInput('sharedCases', sharedCases)
    fixture.componentRef.setInput('sharedView', sharedView)
    actions = []
    fixture.componentInstance.action.subscribe((action) => actions.push(action))
    fixture.detectChanges()
    return fixture.nativeElement as HTMLElement
  }

  const all = <T extends HTMLElement>(el: HTMLElement, selector: string): T[] =>
    Array.from(el.querySelectorAll<T>(selector))
  const names = (el: HTMLElement): string[] =>
    all(el, '.namespace-section__name').map((name) => name.textContent?.trim() ?? '')
  const button = (el: HTMLElement, label: string): HTMLButtonElement | null =>
    el.querySelector<HTMLButtonElement>(`button[aria-label="${label}"]`)

  afterEach(() => TestBed.resetTestingModule())

  describe('layout', () => {
    it('draws the sections in the order it is given, with a divider before a section that opens a group', () => {
      const el = render([
        view(ns('me', 'Me', { personal: true })),
        view(ns('s', 'Starred', { favorite: true }), { separatorBefore: true }),
        view(ns('o', 'Other'), { separatorBefore: true }),
      ])

      expect(names(el)).toEqual(['Me', 'Starred', 'Other'])
      expect(all(el, '.namespace-sections__sep')).toHaveLength(2)
    })

    it('draws no divider while a filter is active', () => {
      const el = render([view(ns('a', 'Alpha team')), view(ns('b', 'Alpha two'), { separatorBefore: true })], 'alpha')

      expect(names(el)).toEqual(['Alpha team', 'Alpha two'])
      expect(all(el, '.namespace-sections__sep')).toHaveLength(0)
    })

    it('shows the initials of the namespace in its badge', () => {
      const el = render([view(ns('a', 'whoz-sprint'))])

      expect(el.querySelector('.namespace-section__mark')?.textContent?.trim()).toBe('WS')
    })

    it('shows shared cases in a dedicated section after the namespace sections', () => {
      const el = render([view(ns('a', 'Alpha'))], '', null, [caseWith('shared-1', { title: 'Shared case' })])

      expect(names(el)).toEqual(['Alpha', 'Shared with me'])
      expect(el.querySelector('.case-tree-node__name')?.textContent?.trim()).toBe('Shared case')
    })

    it('shows only the shared section when Shared with me is selected', () => {
      const el = render([view(ns('a', 'Alpha'))], '', null, [caseWith('shared-1', { title: 'Shared case' })], true)

      expect(names(el)).toEqual(['Shared with me'])
      expect(el.querySelector('.namespace-section--shared.namespace-section--active')).not.toBeNull()
    })
  })

  describe('header', () => {
    it('exposes the expanded state, and controls its body', () => {
      const el = render([
        view(ns('a', 'Alpha'), { expanded: true, cases: [] }),
        view(ns('b', 'Bravo'), { expanded: false }),
      ])
      const [open, closed] = all<HTMLButtonElement>(el, '.namespace-section__toggle')

      expect(open.getAttribute('aria-expanded')).toBe('true')
      expect(closed.getAttribute('aria-expanded')).toBe('false')
      expect(el.querySelector(`#${open.getAttribute('aria-controls')}`)).not.toBeNull()
    })

    it('renders the body of an expanded section only', () => {
      const el = render([
        view(ns('a', 'Alpha'), { expanded: true, cases: [caseWith('c-1')] }),
        view(ns('b', 'Bravo'), { expanded: false, cases: [caseWith('c-2')] }),
      ])

      expect(all(el, '.namespace-section__body')).toHaveLength(1)
      expect(all(el, 'agentos-case-drawer')).toHaveLength(1)
    })

    it('marks the active section, and only that one', () => {
      const el = render([view(ns('a', 'Alpha'), { active: true, expanded: true, cases: [] }), view(ns('b', 'Bravo'))])
      const [alpha, bravo] = all<HTMLButtonElement>(el, '.namespace-section__open')

      expect(alpha.getAttribute('aria-current')).toBe('true')
      expect(bravo.hasAttribute('aria-current')).toBe(false)
      expect(all(el, '.namespace-section--active')).toHaveLength(1)
    })

    it('tints the header of the active section only while it is collapsed', () => {
      const tinted = (el: HTMLElement): boolean[] =>
        all(el, 'section.namespace-section').map((item) =>
          item.classList.contains('namespace-section--active-collapsed')
        )
      const toggles = (el: HTMLElement): HTMLButtonElement[] => all<HTMLButtonElement>(el, '.namespace-section__open')

      let el = render([
        view(ns('a', 'Alpha'), { active: true, expanded: false, cases: [] }),
        view(ns('b', 'Bravo'), { active: false, expanded: false }),
      ])
      expect(tinted(el)).toEqual([true, false])
      expect(toggles(el)[0].getAttribute('aria-current')).toBe('true')

      TestBed.resetTestingModule()
      el = render([
        view(ns('a', 'Alpha'), { active: true, expanded: true, cases: [] }),
        view(ns('b', 'Bravo'), { active: false, expanded: false }),
      ])
      expect(tinted(el)).toEqual([false, false])
      expect(toggles(el)[0].getAttribute('aria-current')).toBe('true')
    })

    it('keeps the count and the running dot on a collapsed active section', () => {
      const el = render([
        view(ns('a', 'Alpha'), {
          active: true,
          expanded: false,
          cases: [caseWith('c-1', { status: CaseStatusEnum.RUNNING }), caseWith('c-2')],
        }),
      ])

      expect(el.querySelector('.namespace-section__count')?.textContent?.trim()).toBe('2')
      expect(all(el, '.namespace-section__running')).toHaveLength(1)
      expect(all(el, '.namespace-section__body')).toHaveLength(0)
    })

    it('shows the count of root cases once loaded, and nothing before', () => {
      const el = render([
        view(ns('a', 'Alpha'), {
          expanded: true,
          cases: [caseWith('root'), caseWith('child', { parentCaseId: 'root' } as Partial<Case>), caseWith('other')],
        }),
        view(ns('b', 'Bravo')),
      ])
      const counts = all(el, '.namespace-section__count')

      expect(counts).toHaveLength(1)
      expect(counts[0].textContent?.trim()).toBe('2')
    })

    it('shows a dot while a loaded case runs', () => {
      const el = render([
        view(ns('a', 'Alpha'), { cases: [caseWith('c-1', { status: CaseStatusEnum.RUNNING })] }),
        view(ns('b', 'Bravo'), { cases: [caseWith('c-2')] }),
      ])

      expect(all(el, '.namespace-section__running')).toHaveLength(1)
    })

    it('says Loading while an expanded section has no list yet', () => {
      const el = render([view(ns('a', 'Alpha'), { expanded: true, cases: null })])

      expect(el.querySelector('.namespace-section__loading')).not.toBeNull()
      expect(el.querySelector('agentos-case-drawer')).toBeNull()
    })
  })

  describe('actions', () => {
    it('asks to toggle on a click on the chevron', () => {
      const el = render([view(ns('a', 'Alpha'))])

      el.querySelector<HTMLButtonElement>('.namespace-section__toggle')!.click()

      expect(actions).toEqual([{ kind: 'toggle', namespaceId: 'a' }])
    })

    it('opens the shared view from its section header and selects a shared case from its list', () => {
      const el = render([], '', null, [caseWith('shared-1')])

      el.querySelector<HTMLButtonElement>('.namespace-section--shared .namespace-section__toggle')!.click()
      el.querySelector<HTMLButtonElement>('.case-tree-node__select')!.click()

      expect(actions).toEqual([{ kind: 'select-shared-view' }, { kind: 'select-shared-case', caseId: 'shared-1' }])
    })

    it('opens the new case page of the namespace on a click on its name', () => {
      const el = render([view(ns('a', 'Alpha'))])

      el.querySelector<HTMLButtonElement>('.namespace-section__open')!.click()

      expect(actions).toEqual([{ kind: 'create', namespaceId: 'a' }])
    })

    it('always renders the + of every section, outside the hover-only actions', () => {
      const el = render([view(ns('a', 'Alpha')), view(ns('b', 'Bravo'))])

      const pluses = all<HTMLButtonElement>(el, '.namespace-section__new')
      expect(pluses).toHaveLength(2)
      expect(pluses.every((plus) => !plus.closest('.namespace-section__actions'))).toBe(true)
    })

    it('asks for a new case in that namespace', () => {
      const el = render([view(ns('a', 'Alpha'))])

      button(el, 'New case in Alpha')!.click()

      expect(actions).toEqual([{ kind: 'create', namespaceId: 'a' }])
    })

    it.each([
      { favorite: false, label: 'Star Alpha', starred: true },
      { favorite: true, label: 'Unstar Alpha', starred: false },
    ])('asks to star or unstar the namespace ($label)', ({ favorite, label, starred }) => {
      const el = render([view(ns('a', 'Alpha', { favorite }))])

      const star = button(el, label)!
      expect(star.getAttribute('aria-pressed')).toBe(String(favorite))
      star.click()

      expect(actions).toEqual([{ kind: 'star-namespace', namespaceId: 'a', starred }])
    })

    it('offers no star on the personal namespace', () => {
      const el = render([view(ns('me', 'Me', { personal: true }))])

      expect(button(el, 'Star Me')).toBeNull()
      expect(button(el, 'Unstar Me')).toBeNull()
    })

    it('offers the settings only where the caller may configure the namespace', () => {
      const el = render([view(ns('a', 'Alpha'), { canConfigure: true }), view(ns('b', 'Bravo'))])

      expect(button(el, 'Configure Bravo')).toBeNull()
      button(el, 'Configure Alpha')!.click()

      expect(actions).toEqual([{ kind: 'configure', namespaceId: 'a' }])
    })

    it('offers the Mine / All switch only where the namespace allows it, and reports a pick', () => {
      const el = render([
        view(ns('a', 'Alpha'), { expanded: true, cases: [], canSwitchListMode: true }),
        view(ns('b', 'Bravo'), { expanded: true, cases: [] }),
      ])

      expect(all(el, '.namespace-section__list-mode')).toHaveLength(1)

      fixture.componentInstance['emit']({ kind: 'list-mode', namespaceId: 'a', mode: 'all' })
      expect(actions).toEqual([{ kind: 'list-mode', namespaceId: 'a', mode: 'all' }])
    })
  })

  describe('case list', () => {
    const drawer = (): { cases: Case[]; filterQuery: string; activeCaseId: string | null } => {
      const instance = fixture.debugElement.query((node) => node.name === 'agentos-case-drawer').componentInstance
      return { cases: instance.cases(), filterQuery: instance.filterQuery(), activeCaseId: instance.activeCaseId() }
    }
    const drawerInstance = () =>
      fixture.debugElement.query((node) => node.name === 'agentos-case-drawer').componentInstance

    it('gives each expanded section its cases, the open case and the filter', () => {
      render(
        [view(ns('a', 'Alpha'), { expanded: true, cases: [caseWith('c-1', { title: 'Fix login' })] })],
        'login',
        'c-1'
      )

      expect(drawer().cases.map((item) => item.id)).toEqual(['c-1'])
      expect(drawer().filterQuery).toBe('login')
      expect(drawer().activeCaseId).toBe('c-1')
    })

    it('hands no filter to a section whose namespace name matches, so it keeps all its cases', () => {
      render([view(ns('a', 'whoz-sprint'), { expanded: true, cases: [caseWith('c-1')] })], 'sprint')

      expect(drawer().filterQuery).toBe('')
    })

    it('maps every drawer output to one action carrying its namespace', () => {
      render([view(ns('a', 'Alpha'), { expanded: true, cases: [caseWith('c-1')] })])
      const instance = drawerInstance()

      instance.caseSelected.emit('c-1')
      instance.createRequested.emit()
      instance.subCaseCreateRequested.emit('c-1')
      instance.deleteRequested.emit('c-1')
      instance.killRequested.emit('c-1')
      instance.starToggled.emit({ id: 'c-1', starred: true })
      instance.renameRequested.emit({ id: 'c-1', title: 'New' })

      expect(actions).toEqual([
        { kind: 'select-case', namespaceId: 'a', caseId: 'c-1' },
        { kind: 'create', namespaceId: 'a' },
        { kind: 'create-sub-case', namespaceId: 'a', parentCaseId: 'c-1' },
        { kind: 'delete-case', namespaceId: 'a', caseId: 'c-1' },
        { kind: 'kill-case', namespaceId: 'a', caseId: 'c-1' },
        { kind: 'star-case', namespaceId: 'a', caseId: 'c-1', starred: true },
        { kind: 'rename-case', namespaceId: 'a', caseId: 'c-1', title: 'New' },
      ])
    })
  })

  describe('unread', () => {
    it('shows the name of a namespace with an unread case in bold, loaded or not, and says so to screen readers', () => {
      fixture = TestBed.createComponent(NamespaceSectionsComponent)
      fixture.componentRef.setInput('sections', [view(ns('a', 'Alpha')), view(ns('b', 'Bravo'))])
      fixture.componentRef.setInput('unreadNamespaceIds', new Set(['b']))
      fixture.detectChanges()
      const el = fixture.nativeElement as HTMLElement
      const bold = all(el, '.namespace-section__name').map((name) =>
        name.classList.contains('namespace-section__name--unread')
      )

      expect(bold).toEqual([false, true])
      expect(all(el, '.namespace-section__toggle')[1].textContent).not.toContain('(unread)')
      expect(all(el, '.namespace-section__open')[1].textContent).toContain('(unread)')
      expect(all(el, '.namespace-section__open')[0].textContent).not.toContain('(unread)')
    })

    it('hands the unread cases to the case list of each section', () => {
      fixture = TestBed.createComponent(NamespaceSectionsComponent)
      fixture.componentRef.setInput('sections', [view(ns('a', 'Alpha'), { expanded: true, cases: [caseWith('c-1')] })])
      fixture.componentRef.setInput('unreadCaseIds', new Set(['c-1']))
      fixture.detectChanges()
      const el = fixture.nativeElement as HTMLElement

      expect(el.querySelector('.case-tree-node__name--unread')?.textContent).toContain('title c-1')
    })
  })

  describe('filter', () => {
    it('keeps the sections whose name matches, even collapsed', () => {
      const el = render([view(ns('a', 'whoz-sprint')), view(ns('b', 'core'))], 'sprint')

      expect(names(el)).toEqual(['whoz-sprint'])
    })

    it('keeps a section when one of its loaded cases matches', () => {
      const el = render(
        [
          view(ns('a', 'Alpha'), { expanded: true, cases: [caseWith('c-1', { title: 'Fix login' })] }),
          view(ns('b', 'Bravo'), { expanded: true, cases: [caseWith('c-2', { title: 'Other' })] }),
        ],
        'login'
      )

      expect(names(el)).toEqual(['Alpha'])
    })

    it('says that no case matches when every section is filtered out', () => {
      const el = render([view(ns('a', 'Alpha'), { expanded: true, cases: [caseWith('c-1')] })], 'zzz')

      expect(names(el)).toEqual([])
      expect(el.querySelector('.namespace-sections__empty')?.textContent).toContain('No case matches')
    })

    it('says it is still searching, not that nothing matches, while the lists it needs are loading', () => {
      fixture = TestBed.createComponent(NamespaceSectionsComponent)
      fixture.componentRef.setInput('sections', [view(ns('a', 'Alpha'), { expanded: true, cases: null })])
      fixture.componentRef.setInput('filterQuery', 'zzz')
      fixture.componentRef.setInput('searching', true)
      fixture.detectChanges()
      const el = fixture.nativeElement as HTMLElement

      expect(el.querySelector('.namespace-sections__empty')?.textContent).toContain('Searching')
      expect(el.textContent).not.toContain('No case matches')
    })

    it('keeps saying it is searching under the matches already found', () => {
      fixture = TestBed.createComponent(NamespaceSectionsComponent)
      fixture.componentRef.setInput('sections', [
        view(ns('a', 'Alpha'), { expanded: true, cases: [caseWith('c-1', { title: 'Fix login' })] }),
        view(ns('b', 'Bravo'), { expanded: true, cases: null }),
      ])
      fixture.componentRef.setInput('filterQuery', 'login')
      fixture.componentRef.setInput('searching', true)
      fixture.detectChanges()
      const el = fixture.nativeElement as HTMLElement

      expect(names(el)).toEqual(['Alpha'])
      expect(el.querySelector('.namespace-sections__empty')?.textContent).toContain('Searching')
    })

    it('says nothing for an empty list without a filter', () => {
      const el = render([])

      expect(el.querySelector('.namespace-sections__empty')).toBeNull()
    })

    it('does not filter with a single letter: every section stays and no list is filtered', () => {
      const el = render(
        [
          view(ns('a', 'Alpha'), { expanded: true, cases: [caseWith('c-1', { title: 'Fix login' })] }),
          view(ns('b', 'Bravo'), { expanded: false }),
        ],
        'z'
      )

      expect(names(el)).toEqual(['Alpha', 'Bravo'])
      const drawer = fixture.debugElement.query((node) => node.name === 'agentos-case-drawer')
      expect(drawer.componentInstance.filterQuery()).toBe('')
    })
  })

  describe('more namespaces', () => {
    function renderWithHidden(hidden: NamespaceListItem[], filterQuery = '', unread: string[] = []): HTMLElement {
      fixture = TestBed.createComponent(NamespaceSectionsComponent)
      fixture.componentRef.setInput('sections', [view(ns('a', 'Alpha'))])
      fixture.componentRef.setInput('hiddenNamespaces', hidden)
      fixture.componentRef.setInput('filterQuery', filterQuery)
      fixture.componentRef.setInput('unreadNamespaceIds', new Set(unread))
      fixture.detectChanges()
      return fixture.nativeElement as HTMLElement
    }
    const more = (el: HTMLElement) => el.querySelector<HTMLButtonElement>('.namespace-sections__more')

    it('counts the hidden namespaces, and asks for the search on a click', () => {
      const el = renderWithHidden([ns('x', 'X'), ns('y', 'Y')])
      let requested = 0
      fixture.componentInstance.moreRequested.subscribe(() => requested++)

      expect(more(el)?.textContent).toContain('2 more namespaces')
      more(el)!.click()
      expect(requested).toBe(1)
    })

    it('says namespace in the singular for one', () => {
      expect(more(renderWithHidden([ns('x', 'X')]))?.textContent).toContain('1 more namespace')
    })

    it('is absent when nothing is hidden', () => {
      expect(more(renderWithHidden([]))).toBeNull()
    })

    it('is absent while a search runs', () => {
      expect(more(renderWithHidden([ns('x', 'X')], 'alpha'))).toBeNull()
    })

    it('shows a dot when a hidden namespace has an unread case', () => {
      expect(
        renderWithHidden([ns('x', 'X')], '', ['x']).querySelector('.namespace-sections__more-unread')
      ).not.toBeNull()
    })

    it('shows no dot when the unread case is in a shown namespace', () => {
      expect(renderWithHidden([ns('x', 'X')], '', ['a']).querySelector('.namespace-sections__more-unread')).toBeNull()
    })
  })
})
