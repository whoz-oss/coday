import { ComponentFixture, TestBed } from '@angular/core/testing'
import { Case, CaseStatusEnum, NamespaceListItem, NamespaceListItemRoleEnum } from '@whoz-oss/agentos-api-client'
import type { ProjectListItem } from '@whoz-oss/agentos-api-client'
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
  projects: null,
  ...extra,
})

describe('NamespaceSectionsComponent', () => {
  let fixture: ComponentFixture<NamespaceSectionsComponent>
  let actions: NamespaceSectionAction[]

  function render(sections: NamespaceSectionView[], filterQuery = '', activeCaseId: string | null = null): HTMLElement {
    fixture = TestBed.createComponent(NamespaceSectionsComponent)
    fixture.componentRef.setInput('sections', sections)
    fixture.componentRef.setInput('filterQuery', filterQuery)
    fixture.componentRef.setInput('activeCaseId', activeCaseId)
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

      expect(all(el, '.namespace-section__count')[0].textContent?.trim()).toBe('2')
      expect(all(el, '.namespace-section__marker agentos-case-status-glyph.is-running')).toHaveLength(1)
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

    it('shows the loader while a loaded case runs', () => {
      const el = render([
        view(ns('a', 'Alpha'), { cases: [caseWith('c-1', { status: CaseStatusEnum.RUNNING })] }),
        view(ns('b', 'Bravo'), { cases: [caseWith('c-2')] }),
      ])

      expect(all(el, '.namespace-section__marker agentos-case-status-glyph.is-running')).toHaveLength(1)
      expect(all(el, '.namespace-section__unread-dot')).toHaveLength(0)
    })

    describe('marker after the name', () => {
      const markers = (el: HTMLElement) => all(el, '.namespace-section__marker')
      const renderUnread = (sections: NamespaceSectionView[], unread: string[]) => {
        fixture = TestBed.createComponent(NamespaceSectionsComponent)
        fixture.componentRef.setInput('sections', sections)
        fixture.componentRef.setInput('unreadNamespaceIds', new Set(unread))
        fixture.detectChanges()
        return fixture.nativeElement as HTMLElement
      }

      it('shows a breathing dot for a namespace with an unread case, and nothing for the others', () => {
        const el = renderUnread([view(ns('a', 'Alpha')), view(ns('b', 'Bravo'))], ['b'])

        expect(markers(el)).toHaveLength(1)
        expect(markers(el)[0].querySelector('.namespace-section__unread-dot')).not.toBeNull()
        expect(markers(el)[0].querySelector('agentos-case-status-glyph')).toBeNull()
      })

      it('shows the loader, not the dot, when a case runs and another one is unread', () => {
        const el = renderUnread(
          [view(ns('a', 'Alpha'), { cases: [caseWith('c-1', { status: CaseStatusEnum.RUNNING })] })],
          ['a']
        )

        expect(markers(el)).toHaveLength(1)
        expect(markers(el)[0].querySelector('agentos-case-status-glyph.is-running')).not.toBeNull()
        expect(markers(el)[0].querySelector('.namespace-section__unread-dot')).toBeNull()
      })

      it('keeps the dot on a folded namespace, whose cases are not loaded', () => {
        const el = renderUnread([view(ns('a', 'Alpha'), { expanded: false, cases: null })], ['a'])

        expect(markers(el)[0].querySelector('.namespace-section__unread-dot')).not.toBeNull()
      })

      it('hides the marker from assistive technologies, which read "(unread)" in the name', () => {
        const el = renderUnread([view(ns('a', 'Alpha'))], ['a'])

        expect(markers(el)[0].getAttribute('aria-hidden')).toBe('true')
        expect(all(el, '.namespace-section__open')[0].textContent).toContain('(unread)')
      })

      describe('when an agent waits for the user', () => {
        const renderWaiting = (sections: NamespaceSectionView[], waiting: string[], unread: string[] = []) => {
          fixture = TestBed.createComponent(NamespaceSectionsComponent)
          fixture.componentRef.setInput('sections', sections)
          fixture.componentRef.setInput('unreadNamespaceIds', new Set(unread))
          fixture.componentRef.setInput('waitingNamespaceIds', new Set(waiting))
          fixture.detectChanges()
          return fixture.nativeElement as HTMLElement
        }

        it('shows the yellow ring, and only on the namespace that waits', () => {
          const el = renderWaiting([view(ns('a', 'Alpha')), view(ns('b', 'Bravo'))], ['b'])

          expect(markers(el)).toHaveLength(1)
          expect(markers(el)[0].querySelector('agentos-case-status-glyph.is-pending')).not.toBeNull()
        })

        it('wins over the loader of a case that runs', () => {
          const el = renderWaiting(
            [view(ns('a', 'Alpha'), { cases: [caseWith('c-1', { status: CaseStatusEnum.RUNNING })] })],
            ['a']
          )

          expect(markers(el)).toHaveLength(1)
          expect(markers(el)[0].querySelector('agentos-case-status-glyph.is-pending')).not.toBeNull()
          expect(markers(el)[0].querySelector('agentos-case-status-glyph.is-running')).toBeNull()
        })

        it('wins over the dot of an unread answer', () => {
          const el = renderWaiting([view(ns('a', 'Alpha'))], ['a'], ['a'])

          expect(markers(el)).toHaveLength(1)
          expect(markers(el)[0].querySelector('agentos-case-status-glyph.is-pending')).not.toBeNull()
          expect(markers(el)[0].querySelector('.namespace-section__unread-dot')).toBeNull()
        })

        it('stays on a folded namespace, whose cases are not loaded', () => {
          const el = renderWaiting([view(ns('a', 'Alpha'), { expanded: false, cases: null })], ['a'])

          expect(markers(el)[0].querySelector('agentos-case-status-glyph.is-pending')).not.toBeNull()
        })

        it('says so to assistive technologies', () => {
          const el = renderWaiting([view(ns('a', 'Alpha'))], ['a'])

          expect(markers(el)[0].getAttribute('aria-label')).toBe('An agent waits for you')
        })

        it('does nothing on the mobile header either: it shows the same marker', () => {
          fixture = TestBed.createComponent(NamespaceSectionsComponent)
          fixture.componentRef.setInput('mobile', true)
          fixture.componentRef.setInput('sections', [view(ns('a', 'Alpha'))])
          fixture.componentRef.setInput('waitingNamespaceIds', new Set(['a']))
          fixture.detectChanges()

          expect(
            markers(fixture.nativeElement as HTMLElement)[0].querySelector('agentos-case-status-glyph.is-pending')
          ).not.toBeNull()
        })
      })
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

    it('opens the new case page of the namespace on a click on its name', () => {
      const el = render([view(ns('a', 'Alpha'))])

      el.querySelector<HTMLButtonElement>('.namespace-section__open')!.click()

      expect(actions).toEqual([{ kind: 'create', namespaceId: 'a' }])
    })

    it('renders the + of every section as its own focusable button, outside the star/settings group', () => {
      const el = render([view(ns('a', 'Alpha')), view(ns('b', 'Bravo'))])

      // jsdom does not apply the stylesheet: the hover and focus rule that shows it is checked by hand.
      const pluses = all<HTMLButtonElement>(el, '.namespace-section__new')
      expect(pluses).toHaveLength(2)
      expect(pluses.every((plus) => !plus.closest('.namespace-section__actions'))).toBe(true)
      expect(pluses.every((plus) => !plus.disabled)).toBe(true)
      expect(pluses.every((plus) => !plus.hasAttribute('hidden'))).toBe(true)
      expect(pluses.every((plus) => !plus.hasAttribute('aria-hidden'))).toBe(true)
      expect(pluses.every((plus) => plus.getAttribute('tabindex') !== '-1')).toBe(true)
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

  describe('projects', () => {
    const project = (
      id: string,
      name: string,
      accessible = true,
      extra: Partial<ProjectListItem> = {}
    ): ProjectListItem => ({
      id,
      namespaceId: 'a',
      name,
      role: accessible ? 'MEMBER' : null,
      accessible,
      ...extra,
    })
    const apollo = project('p-1', 'Apollo')

    /** The sections, with the component-level inputs of the active namespace. */
    function renderWithProjects(
      sections: NamespaceSectionView[],
      inputs: Record<string, unknown> = { showProjects: true }
    ): HTMLElement {
      const el = render(sections)
      for (const [name, value] of Object.entries(inputs)) fixture.componentRef.setInput(name, value)
      fixture.detectChanges()
      return el
    }

    it('draws the full tree in the active section, and a browse-only one in another section that has projects', () => {
      const el = renderWithProjects([
        view(ns('a', 'Alpha'), { active: true, expanded: true, cases: [], projects: [apollo] }),
        view(ns('b', 'Bravo'), { expanded: true, cases: [], projects: [project('p-2', 'Borealis')] }),
      ])

      expect(all(el, 'agentos-project-tree')).toHaveLength(2)
      expect(el.querySelector('.namespace-section--active agentos-project-tree .project-tree__chevron')).not.toBeNull()
      const other = all(el, '.namespace-section')[1]
      expect(other.querySelector('.project-tree__name')?.textContent?.trim()).toBe('Borealis')
      expect(other.querySelector('.project-tree__chevron')).toBeNull()
      expect(other.querySelector('ds-kebab-menu')).toBeNull()
      expect(other.querySelector('button[aria-label="New project"]')).toBeNull()
    })

    it('draws no tree in a section whose projects are not loaded, empty or closed (another namespace)', () => {
      const el = renderWithProjects([
        view(ns('a', 'Alpha'), { active: true, expanded: true, cases: [], projects: [apollo] }),
        view(ns('b', 'Bravo'), { expanded: true, cases: [], projects: null }),
        view(ns('c', 'Charlie'), { expanded: true, cases: [], projects: [] }),
        view(ns('d', 'Delta'), { expanded: false, projects: [apollo] }),
      ])

      expect(all(el, 'agentos-project-tree')).toHaveLength(1)
    })

    it('draws no tree when the caller reads no namespace projects, or the active section is closed', () => {
      const noProjects = renderWithProjects(
        [view(ns('a', 'Alpha'), { active: true, expanded: true, cases: [], projects: [apollo] })],
        { showProjects: false }
      )
      expect(all(noProjects, 'agentos-project-tree')).toHaveLength(0)

      TestBed.resetTestingModule()
      const closed = renderWithProjects([view(ns('a', 'Alpha'), { active: true, expanded: false, projects: [apollo] })])
      expect(all(closed, 'agentos-project-tree')).toHaveLength(0)
    })

    it('draws the tree of the active section, with its New project action, even with no project yet', () => {
      const el = renderWithProjects([view(ns('a', 'Alpha'), { active: true, expanded: true, cases: [], projects: [] })])

      expect(all(el, 'agentos-project-tree')).toHaveLength(1)
      expect(button(el, 'New project')).not.toBeNull()
    })

    it('reports a click of the tree as one action carrying the namespace', () => {
      const el = renderWithProjects([
        view(ns('a', 'Alpha'), { active: true, expanded: true, cases: [], projects: [apollo] }),
      ])

      el.querySelector<HTMLButtonElement>('button.project-tree__item')!.click()
      el.querySelector<HTMLButtonElement>('button[aria-label="New project"]')!.click()

      expect(actions).toEqual([
        { kind: 'project', namespaceId: 'a', action: { kind: 'open-project', projectId: 'p-1' } },
        { kind: 'project', namespaceId: 'a', action: { kind: 'create-project' } },
      ])
    })

    it('reports the click on a project of another namespace with that namespace', () => {
      const el = renderWithProjects([
        view(ns('a', 'Alpha'), { active: true, expanded: true, cases: [], projects: [] }),
        view(ns('b', 'Bravo'), { expanded: true, cases: [], projects: [project('p-2', 'Borealis')] }),
      ])

      all(el, '.namespace-section')[1].querySelector<HTMLButtonElement>('button.project-tree__item')!.click()

      expect(actions).toEqual([
        { kind: 'project', namespaceId: 'b', action: { kind: 'open-project', projectId: 'p-2' } },
      ])
    })

    it('keeps the New project action out of the project-only mode', () => {
      const el = renderWithProjects(
        [view(ns('a', 'Alpha'), { active: true, expanded: true, cases: [], projects: [apollo] })],
        { showProjects: true, projectOnly: true }
      )

      expect(button(el, 'New project')).toBeNull()
      expect(el.textContent).not.toContain('Namespace')
    })

    it('keeps the Mine / All switch of the active section, which is the one of the namespace level', () => {
      const sections = [
        view(ns('a', 'Alpha'), {
          active: true,
          expanded: true,
          cases: [],
          canSwitchListMode: true,
          projects: [apollo],
        }),
      ]

      const atNamespace = renderWithProjects(sections, { showProjects: true })
      expect(all(atNamespace, '.namespace-section__list-mode')).toHaveLength(1)

      fixture.componentRef.setInput('selectedProjectId', 'p-1')
      fixture.detectChanges()
      expect(all(atNamespace, '.namespace-section__list-mode')).toHaveLength(1)
    })

    describe('Recent title', () => {
      const titles = (el: HTMLElement): string[] =>
        all(el, '.namespace-section__recent-title').map((title) => title.textContent?.trim() ?? '')

      it('sits under the projects of a section that draws them, active or not', () => {
        const el = renderWithProjects([
          view(ns('a', 'Alpha'), { active: true, expanded: true, cases: [], projects: [apollo] }),
          view(ns('b', 'Bravo'), { expanded: true, cases: [], projects: [project('p-2', 'Borealis')] }),
        ])

        expect(titles(el)).toEqual(['Recent', 'Recent'])
        const body = all(el, '.namespace-section__body')[0]
        const children = Array.from(body.children).map((child) => child.tagName.toLowerCase())
        expect(children.indexOf('div')).toBeGreaterThan(children.indexOf('agentos-project-tree'))
      })

      it('is at the level of the Projects title: same class of look, same header height row', () => {
        const el = renderWithProjects([
          view(ns('a', 'Alpha'), { active: true, expanded: true, cases: [], projects: [apollo] }),
        ])

        expect(el.querySelector('.project-tree__title')?.textContent?.trim()).toBe('Projects')
        expect(el.querySelector('.namespace-section__recent-header')).not.toBeNull()
      })

      it('is not drawn for a section with no projects group', () => {
        const el = renderWithProjects([
          view(ns('b', 'Bravo'), { expanded: true, cases: [], projects: [] }),
          view(ns('c', 'Charlie'), { expanded: true, cases: [], projects: null }),
        ])

        expect(titles(el)).toEqual([])
      })

      it('is not drawn for the active section in project-only mode: the guest reads no namespace level', () => {
        const el = renderWithProjects(
          [view(ns('a', 'Alpha'), { active: true, expanded: true, cases: [], projects: [apollo] })],
          { showProjects: true, projectOnly: true }
        )

        expect(titles(el)).toEqual([])
      })
    })

    describe('counter', () => {
      const counts = (el: HTMLElement): string[] =>
        all(el, '.namespace-section__count').map((count) => count.textContent?.trim() ?? '')

      it('is the root cases plus the projects that are not archived', () => {
        const el = render([
          view(ns('a', 'Alpha'), {
            expanded: true,
            cases: [caseWith('c-1'), caseWith('c-2'), caseWith('sub', { parentCaseId: 'c-1' } as Partial<Case>)],
            projects: [project('p-1', 'One'), project('p-2', 'Two'), project('p-3', 'Three', true, { archived: true })],
          }),
        ])

        // 2 root cases (the sub-case is not counted) + 2 projects (the archived one is not).
        expect(counts(el)).toEqual(['4'])
      })

      it('counts the cases alone while the projects are not loaded', () => {
        const el = render([view(ns('a', 'Alpha'), { expanded: true, cases: [caseWith('c-1')], projects: null })])

        expect(counts(el)).toEqual(['1'])
      })

      it('says nothing while the cases are not loaded, whatever the projects', () => {
        const el = render([view(ns('a', 'Alpha'), { expanded: true, cases: null, projects: [apollo] })])

        expect(counts(el)).toEqual([])
      })

      it('counts the projects of the sections on the mobile layout as well', () => {
        fixture = TestBed.createComponent(NamespaceSectionsComponent)
        fixture.componentRef.setInput('mobile', true)
        fixture.componentRef.setInput('sections', [
          view(ns('a', 'Alpha'), { expanded: true, cases: [caseWith('c-1')], projects: [apollo] }),
        ])
        fixture.detectChanges()

        expect(counts(fixture.nativeElement as HTMLElement)).toEqual(['2'])
      })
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

  describe('recency limit', () => {
    // Monday 9 June 2025, noon: the window starts on Friday 6 June, the last day of activity before today.
    const NOW = new Date(2025, 5, 9, 12)
    const dated = (id: string, when: Date): Case => caseWith(id, { modified: when.toISOString() } as Partial<Case>)
    const friday = (id: string): Case => dated(id, new Date(2025, 5, 6, 10))
    const thursday = (id: string): Case => dated(id, new Date(2025, 5, 5, 10))
    const stale = (id: string): Case => dated(id, new Date(2025, 4, 1, 10))

    const bodies = (el: HTMLElement): HTMLElement[] => all(el, '.namespace-section__body')
    const rows = (body: HTMLElement): string[] =>
      all(body, '.case-tree-node__name').map((name) => name.textContent?.trim() ?? '')
    const moreButtons = (body: HTMLElement): HTMLButtonElement[] =>
      all<HTMLButtonElement>(body, '.case-drawer-list__more-btn')
    const label = (button: HTMLButtonElement): string => button.textContent?.replace(/\s+/g, ' ').trim() ?? ''

    beforeEach(() => jest.useFakeTimers().setSystemTime(NOW))
    afterEach(() => jest.useRealTimers())

    it('computes the window from the cases of all the sections, not of each one', () => {
      const el = render([
        view(ns('a', 'Alpha'), { expanded: true, cases: [friday('a-fri')] }),
        view(ns('b', 'Bravo'), { expanded: true, cases: [thursday('b-thu')] }),
        view(ns('c', 'Charlie'), { expanded: true, cases: [friday('c-fri')] }),
      ])
      const [alpha, bravo, charlie] = bodies(el)

      expect(rows(alpha)).toEqual(['title a-fri'])
      expect(rows(charlie)).toEqual(['title c-fri'])
      // Thursday is before the window of the whole sidebar: Bravo shows its header and one line.
      expect(rows(bravo)).toEqual([])
      expect(label(moreButtons(bravo)[0])).toMatch(/^1 older case · last activity /)
    })

    it('reveals the hidden cases of one section only, and folds them back with Show less', () => {
      const staleCases = (prefix: string): Case[] => Array.from({ length: 12 }, (_, i) => stale(`${prefix}${i}`))
      const el = render([
        view(ns('a', 'Alpha'), { expanded: true, cases: [friday('a-fri'), ...staleCases('a')] }),
        view(ns('b', 'Bravo'), { expanded: true, cases: [friday('b-fri'), ...staleCases('b')] }),
      ])
      const section = (index: number): HTMLElement => bodies(el)[index]

      expect(rows(section(0))).toHaveLength(1)
      expect(label(moreButtons(section(0))[0])).toBe('Show 10 older cases')

      moreButtons(section(0))[0].click()
      fixture.detectChanges()
      expect(rows(section(0))).toHaveLength(11)
      expect(rows(section(1))).toHaveLength(1)
      expect(moreButtons(section(0)).map(label)).toEqual(['Show 2 older cases', 'Show less'])

      moreButtons(section(0))[1].click()
      fixture.detectChanges()
      expect(rows(section(0))).toHaveLength(1)
      expect(moreButtons(section(0)).map(label)).toEqual(['Show 10 older cases'])
    })

    it('keeps counting every root case in the header', () => {
      const el = render([
        view(ns('a', 'Alpha'), { expanded: true, cases: [friday('a-fri'), stale('a-1'), stale('a-2')] }),
      ])

      expect(rows(bodies(el)[0])).toHaveLength(1)
      expect(el.querySelector('.namespace-section__count')?.textContent?.trim()).toBe('3')
    })

    it('lists at least the floor in the active section', () => {
      // The Friday case of the other section sets the window of the whole sidebar: the stale cases fall outside it.
      const el = render([
        view(ns('a', 'Alpha'), {
          expanded: true,
          active: true,
          cases: Array.from({ length: 8 }, (_, i) => stale(`a${i}`)),
        }),
        view(ns('b', 'Bravo'), { expanded: true, cases: [friday('b-fri')] }),
      ])

      expect(rows(bodies(el)[0])).toHaveLength(5)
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
    function renderWithHidden(
      hidden: NamespaceListItem[],
      filterQuery = '',
      unread: string[] = [],
      canShowLess = false
    ): HTMLElement {
      fixture = TestBed.createComponent(NamespaceSectionsComponent)
      fixture.componentRef.setInput('sections', [view(ns('a', 'Alpha'))])
      fixture.componentRef.setInput('hiddenNamespaces', hidden)
      fixture.componentRef.setInput('filterQuery', filterQuery)
      fixture.componentRef.setInput('unreadNamespaceIds', new Set(unread))
      fixture.componentRef.setInput('canShowLess', canShowLess)
      fixture.detectChanges()
      return fixture.nativeElement as HTMLElement
    }
    const more = (el: HTMLElement) => el.querySelector<HTMLButtonElement>('.namespace-sections__more')

    it('counts the hidden namespaces by name, and asks to show them on a click', () => {
      const el = renderWithHidden([ns('x', 'X'), ns('y', 'Y')])
      let toggled = 0
      fixture.componentInstance.showAllToggled.subscribe(() => toggled++)

      expect(more(el)?.textContent?.replace(/\s+/g, ' ')).toContain('Show 2 more namespaces')
      expect(more(el)?.getAttribute('aria-expanded')).toBe('false')
      more(el)!.click()
      expect(toggled).toBe(1)
    })

    it('says namespace, not namespaces, for a single hidden one', () => {
      const el = renderWithHidden([ns('x', 'X')])

      expect(more(el)?.textContent?.replace(/\s+/g, ' ')).toContain('Show 1 more namespace')
      expect(more(el)?.textContent).not.toContain('namespaces')
    })

    it('has no Search hint any more', () => {
      const el = renderWithHidden([ns('x', 'X')])

      expect(el.querySelector('.namespace-sections__more-hint')).toBeNull()
      expect(more(el)?.textContent).not.toContain('Search')
    })

    it('is absent when nothing is hidden', () => {
      expect(more(renderWithHidden([]))).toBeNull()
    })

    it('offers Show less when the list is expanded, and asks to collapse on a click', () => {
      const el = renderWithHidden([], '', [], true)
      let toggled = 0
      fixture.componentInstance.showAllToggled.subscribe(() => toggled++)

      expect(more(el)?.textContent).toContain('Show less')
      expect(more(el)?.getAttribute('aria-expanded')).toBe('true')
      more(el)!.click()
      expect(toggled).toBe(1)
    })

    it('is absent while a search runs', () => {
      expect(more(renderWithHidden([ns('x', 'X')], 'alpha'))).toBeNull()
      expect(more(renderWithHidden([], 'alpha', [], true))).toBeNull()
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

  describe('mobile', () => {
    function renderMobile(sections: NamespaceSectionView[]): HTMLElement {
      fixture = TestBed.createComponent(NamespaceSectionsComponent)
      fixture.componentRef.setInput('sections', sections)
      fixture.componentRef.setInput('mobile', true)
      actions = []
      fixture.componentInstance.action.subscribe((action) => actions.push(action))
      fixture.detectChanges()
      return fixture.nativeElement as HTMLElement
    }
    const row = (el: HTMLElement) => el.querySelector<HTMLButtonElement>('.namespace-section__row')!
    const moreBtn = (el: HTMLElement) => el.querySelector<HTMLButtonElement>('.namespace-section__more-btn')!
    const sheet = (el: HTMLElement) => el.querySelector<HTMLElement>('.namespace-sections__sheet')
    const sheetItems = (el: HTMLElement): string[] =>
      all(el, '.namespace-sections__sheet-item').map((item) => item.textContent?.replace(/\s+/g, ' ').trim() ?? '')
    const sheetItem = (el: HTMLElement, label: string): HTMLButtonElement =>
      all<HTMLButtonElement>(el, '.namespace-sections__sheet-item').find((item) => item.textContent?.includes(label))!
    const open = (el: HTMLElement): void => {
      moreBtn(el).click()
      fixture.detectChanges()
    }

    it('marks the host as mobile, and only then', () => {
      const mobileEl = renderMobile([view(ns('a', 'Alpha'))])
      expect(mobileEl.classList.contains('namespace-sections--mobile')).toBe(true)

      TestBed.resetTestingModule()
      const desktopEl = render([view(ns('a', 'Alpha'))])
      expect(desktopEl.classList.contains('namespace-sections--mobile')).toBe(false)
    })

    it('makes the whole header one button that folds the section, and does not create', () => {
      const el = renderMobile([view(ns('a', 'Alpha'), { expanded: true, cases: [] })])
      const toggle = row(el)

      expect(toggle.getAttribute('aria-expanded')).toBe('true')
      expect(toggle.getAttribute('aria-label')).toBe('Collapse Alpha')
      expect(toggle.querySelector('.namespace-section__mark')).not.toBeNull()
      expect(toggle.querySelector('.namespace-section__name')?.textContent?.trim()).toBe('Alpha')
      expect(el.querySelector(`#${toggle.getAttribute('aria-controls')}`)).not.toBeNull()

      toggle.click()

      expect(actions).toEqual([{ kind: 'toggle', namespaceId: 'a' }])
    })

    it('marks the row of the active section as current', () => {
      const el = renderMobile([view(ns('a', 'Alpha'), { active: true }), view(ns('b', 'Bravo'))])
      const [alpha, bravo] = all<HTMLButtonElement>(el, '.namespace-section__row')

      expect(alpha.getAttribute('aria-current')).toBe('true')
      expect(bravo.hasAttribute('aria-current')).toBe(false)
    })

    it('keeps the count, the running dot and the unread state in the row', () => {
      fixture = TestBed.createComponent(NamespaceSectionsComponent)
      fixture.componentRef.setInput('mobile', true)
      fixture.componentRef.setInput('unreadNamespaceIds', new Set(['a']))
      fixture.componentRef.setInput('sections', [
        view(ns('a', 'Alpha'), { cases: [caseWith('c-1', { status: CaseStatusEnum.RUNNING }), caseWith('c-2')] }),
      ])
      fixture.detectChanges()
      const toggle = row(fixture.nativeElement as HTMLElement)

      expect(toggle.querySelector('.namespace-section__count')?.textContent?.trim()).toBe('2')
      expect(toggle.querySelector('.namespace-section__marker agentos-case-status-glyph.is-running')).not.toBeNull()
      expect(toggle.querySelector('.namespace-section__name--unread')).not.toBeNull()
      expect(toggle.textContent).toContain('(unread)')
    })

    it('has the + always rendered, and it asks for a new case without folding the section', () => {
      const el = renderMobile([view(ns('a', 'Alpha'))])

      button(el, 'New case in Alpha')!.click()

      expect(actions).toEqual([{ kind: 'create', namespaceId: 'a' }])
    })

    it('has no star, no settings and no desktop name/chevron buttons in the header', () => {
      const el = renderMobile([view(ns('a', 'Alpha'), { canConfigure: true })])

      expect(button(el, 'Star Alpha')).toBeNull()
      expect(button(el, 'Configure Alpha')).toBeNull()
      expect(el.querySelector('.namespace-section__actions')).toBeNull()
      expect(el.querySelector('.namespace-section__toggle')).toBeNull()
      expect(el.querySelector('.namespace-section__open')).toBeNull()
    })

    it('opens a sheet titled with the namespace name from the ... button', () => {
      const el = renderMobile([view(ns('a', 'Alpha'))])
      expect(sheet(el)).toBeNull()
      expect(moreBtn(el).getAttribute('aria-label')).toBe('More actions for Alpha')

      open(el)

      expect(sheet(el)).not.toBeNull()
      expect(sheet(el)!.getAttribute('role')).toBe('dialog')
      expect(sheet(el)!.getAttribute('aria-label')).toBe('Alpha')
      expect(el.querySelector('.namespace-sections__sheet-title')?.textContent?.trim()).toBe('Alpha')
    })

    it('does not open a sheet with the desktop flavour', () => {
      const el = render([view(ns('a', 'Alpha'))])

      expect(el.querySelector('.namespace-section__more-btn')).toBeNull()
      expect(sheet(el)).toBeNull()
    })

    it('offers New case, favorite and Collapse, in that order, for an ordinary namespace', () => {
      const el = renderMobile([view(ns('a', 'Alpha'), { expanded: true, cases: [] })])

      open(el)

      expect(sheetItems(el)).toEqual(['add New case in Alpha', 'star_border Add to favorites', 'unfold_less Collapse'])
    })

    it('offers Configure only where the caller may, between favorite and Collapse', () => {
      const el = renderMobile([view(ns('a', 'Alpha'), { canConfigure: true })])

      open(el)

      expect(sheetItems(el)).toEqual([
        'add New case in Alpha',
        'star_border Add to favorites',
        'settings Configure Alpha',
        'unfold_more Expand',
      ])
    })

    it('offers no favorite for the personal namespace', () => {
      const el = renderMobile([view(ns('me', 'Me', { personal: true }))])

      open(el)

      expect(sheetItems(el).some((item) => item.includes('favorites'))).toBe(false)
    })

    it('reads the favorite label from the namespace, and unstars a starred one', () => {
      const el = renderMobile([view(ns('a', 'Alpha', { favorite: true }))])

      open(el)
      expect(sheetItems(el)[1]).toBe('star Remove from favorites')
      sheetItem(el, 'Remove from favorites').click()

      expect(actions).toEqual([{ kind: 'star-namespace', namespaceId: 'a', starred: false }])
    })

    it('follows a new favorite state while the sheet is open', () => {
      const el = renderMobile([view(ns('a', 'Alpha'))])
      open(el)
      expect(sheetItems(el)[1]).toBe('star_border Add to favorites')

      fixture.componentRef.setInput('sections', [view(ns('a', 'Alpha', { favorite: true }))])
      fixture.detectChanges()

      expect(sheetItems(el)[1]).toBe('star Remove from favorites')
    })

    it.each([
      { label: 'New case in Alpha', action: { kind: 'create', namespaceId: 'a' } },
      { label: 'Add to favorites', action: { kind: 'star-namespace', namespaceId: 'a', starred: true } },
      { label: 'Configure Alpha', action: { kind: 'configure', namespaceId: 'a' } },
      { label: 'Expand', action: { kind: 'toggle', namespaceId: 'a' } },
    ])('emits the action of "$label" and closes the sheet', ({ label, action }) => {
      const el = renderMobile([view(ns('a', 'Alpha'), { canConfigure: true })])
      open(el)

      sheetItem(el, label).click()
      fixture.detectChanges()

      expect(actions).toEqual([action])
      expect(sheet(el)).toBeNull()
    })

    it('collapses an expanded section from the sheet', () => {
      const el = renderMobile([view(ns('a', 'Alpha'), { expanded: true, cases: [] })])
      open(el)

      sheetItem(el, 'Collapse').click()

      expect(actions).toEqual([{ kind: 'toggle', namespaceId: 'a' }])
    })

    it('closes the sheet from its backdrop without emitting', () => {
      const el = renderMobile([view(ns('a', 'Alpha'))])
      open(el)

      el.querySelector<HTMLButtonElement>('.namespace-sections__sheet-backdrop')!.click()
      fixture.detectChanges()

      expect(sheet(el)).toBeNull()
      expect(actions).toEqual([])
    })

    it('closes the sheet on Escape without emitting', () => {
      const el = renderMobile([view(ns('a', 'Alpha'))])
      open(el)

      sheet(el)!.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
      fixture.detectChanges()

      expect(sheet(el)).toBeNull()
      expect(actions).toEqual([])
    })

    it('gives the embedded case list the mobile mode, and the desktop flavour does not', () => {
      const mobileSections = [view(ns('a', 'Alpha'), { expanded: true, cases: [caseWith('c-1')] })]
      renderMobile(mobileSections)
      const mobileDrawer = fixture.debugElement.query((node) => node.name === 'agentos-case-drawer').componentInstance
      expect(mobileDrawer.mobile()).toBe(true)

      TestBed.resetTestingModule()
      render(mobileSections)
      const desktopDrawer = fixture.debugElement.query((node) => node.name === 'agentos-case-drawer').componentInstance
      expect(desktopDrawer.mobile()).toBe(false)
    })
  })
})
