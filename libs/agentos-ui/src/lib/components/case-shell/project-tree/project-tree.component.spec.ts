import { ComponentFixture, TestBed } from '@angular/core/testing'
import type { Case, ProjectListItem } from '@whoz-oss/agentos-api-client'
import { ProjectTreeAction, ProjectTreeComponent } from './project-tree.component'

describe('ProjectTreeComponent', () => {
  const item = (id: string, accessible = true, over: Partial<ProjectListItem> = {}): ProjectListItem => ({
    id,
    namespaceId: 'ns-1',
    name: id,
    accessible,
    role: accessible ? 'MEMBER' : null,
    ...over,
  })
  const caseOf = (id: string, title = id, extra: Partial<Case> = {}): Case =>
    ({ id, namespaceId: 'ns-1', title, favorite: false, role: 'ADMIN', ...extra }) as unknown as Case

  let fixture: ComponentFixture<ProjectTreeComponent>
  let actions: ProjectTreeAction[]

  function render(inputs: Record<string, unknown> = {}): void {
    TestBed.configureTestingModule({ imports: [ProjectTreeComponent] })
    fixture = TestBed.createComponent(ProjectTreeComponent)
    actions = []
    fixture.componentInstance.action.subscribe((action) => actions.push(action))
    for (const [name, value] of Object.entries(inputs)) fixture.componentRef.setInput(name, value)
    fixture.detectChanges()
  }

  const host = () => fixture.nativeElement as HTMLElement
  const rows = () => Array.from(host().querySelectorAll<HTMLButtonElement>('.project-tree__item'))
  /** The visible label of a row: the name, without the icon ligature that sits in the same button. */
  const names = () => rows().map((row) => row.querySelector('.project-tree__name')?.textContent?.trim())
  const chevrons = () => Array.from(host().querySelectorAll<HTMLButtonElement>('.project-tree__chevron'))
  const caseTitles = () =>
    Array.from(host().querySelectorAll('.case-tree-node__name')).map((node) => node.textContent?.trim())

  afterEach(() => TestBed.resetTestingModule())

  describe('the projects', () => {
    it('lists every project, accessible or not, and no Namespace row', () => {
      render({ projects: [item('a'), item('b', false)] })

      expect(names()).toEqual(['a', 'b'])
      expect(host().textContent).not.toContain('Namespace')
    })

    it('sorts them by activity, then the empty ones, then the locked ones', () => {
      render({
        projects: [
          item('locked', false),
          item('empty'),
          item('old', true, { lastActivityAt: '2026-12-01T10:00:00Z' }),
          item('new', true, { lastActivityAt: '2026-12-10T10:00:00Z' }),
        ],
      })

      expect(names()).toEqual(['new', 'old', 'empty', 'locked'])
    })

    it('locks a project the caller is not a member of: disabled, with the reason', () => {
      render({ projects: [item('secret', false)] })
      const locked = rows()[0]

      expect(locked.disabled).toBe(true)
      expect(locked.getAttribute('title')).toBe('You are not a member of this project')
      expect(locked.textContent).toContain('lock')
      expect(chevrons()[0].disabled).toBe(true)
    })

    it('says there is no project yet', () => {
      render({ projects: [] })

      expect(host().textContent).toContain('No project yet.')
    })

    it('marks a private project, with a tooltip and a text for screen readers', () => {
      render({ projects: [item('secret', true, { visibility: 'PRIVATE' })] })
      const marker = rows()[0].querySelector('.project-tree__private') as HTMLElement

      expect(marker).not.toBeNull()
      expect(marker.getAttribute('title')).toBe(
        'Private: only members of the project and namespace admins see that it exists'
      )
      expect(rows()[0].textContent).toContain('private project')
    })

    it('shows no marker on a public project, nor on one with no visibility', () => {
      render({ projects: [item('a', true, { visibility: 'PUBLIC' }), item('b')] })

      expect(host().querySelector('.project-tree__private')).toBeNull()
    })

    it('does not filter: every project it is given is listed, private ones included', () => {
      render({ projects: [item('a'), item('secret', true, { visibility: 'PRIVATE' })] })

      expect(names()).toEqual(['a', 'secret'])
    })
  })

  describe('folding', () => {
    const projectCases = { 'p-1': [caseOf('c-1', 'First case'), caseOf('c-2', 'Second case')] }

    it('folds every project by default: no case is drawn', () => {
      render({ projects: [item('p-1')], projectCases })

      expect(caseTitles()).toEqual([])
      expect(chevrons()[0].getAttribute('aria-expanded')).toBe('false')
    })

    it('unfolds the project in view', () => {
      render({ projects: [item('p-1')], projectCases, selectedProjectId: 'p-1' })

      expect(caseTitles()).toEqual(expect.arrayContaining(['First case', 'Second case']))
      expect(chevrons()[0].getAttribute('aria-expanded')).toBe('true')
    })

    it('lets an explicit fold win over the project in view', () => {
      render({
        projects: [item('p-1')],
        projectCases,
        selectedProjectId: 'p-1',
        expandedOverrides: { 'p-1': false },
      })

      expect(caseTitles()).toEqual([])
    })

    it('unfolds a project the user opened', () => {
      render({ projects: [item('p-1')], projectCases, expandedOverrides: { 'p-1': true } })

      expect(caseTitles()).toHaveLength(2)
    })

    it('says so while the cases of an unfolded project load, and when it has none', () => {
      render({ projects: [item('p-1')], projectCases: { 'p-1': null }, expandedOverrides: { 'p-1': true } })
      expect(host().textContent).toContain('Loading')

      fixture.componentRef.setInput('projectCases', { 'p-1': [] })
      fixture.detectChanges()
      expect(host().textContent).toContain('No cases yet.')
    })

    it('never unfolds a locked project', () => {
      render({ projects: [item('p-1', false)], expandedOverrides: { 'p-1': true } })

      expect(host().querySelector('.project-tree__cases')).toBeNull()
    })

    it('lists the cases of a node without Favorites or recency group labels, newest first', () => {
      render({
        projects: [item('p-1')],
        selectedProjectId: 'p-1',
        projectCases: {
          'p-1': [
            caseOf('old', 'Old one', { modified: '2026-01-01T00:00:00Z' }),
            caseOf('fav', 'Starred', { favorite: true, modified: '2026-01-02T00:00:00Z' }),
            caseOf('new', 'New one', { modified: '2026-03-01T00:00:00Z' }),
          ],
        },
      })

      expect(caseTitles()).toEqual(['New one', 'Starred', 'Old one'])
      expect(host().querySelector('.case-drawer-list__group-label')).toBeNull()
    })
  })

  describe('clicks', () => {
    it('the name opens the project; the chevron only folds', () => {
      render({ projects: [item('a')] })

      rows()[0].click()
      chevrons()[0].click()

      expect(actions).toEqual([
        { kind: 'open-project', projectId: 'a' },
        { kind: 'toggle', projectId: 'a' },
      ])
    })

    it('does not emit for a locked project', () => {
      render({ projects: [item('secret', false)] })

      rows()[0].click()
      chevrons()[0].click()

      expect(actions).toEqual([])
    })

    it('highlights the project in view', () => {
      render({ projects: [item('a'), item('b')], selectedProjectId: 'b' })

      expect(rows()[0].classList).not.toContain('project-tree__item--active')
      expect(rows()[1].classList).toContain('project-tree__item--active')
      expect(rows()[1].getAttribute('aria-current')).toBe('true')
    })

    it('offers the settings gear on the project in view, for an admin only', () => {
      render({ projects: [item('a')], selectedProjectId: 'a', canAdministerSelected: false })
      expect(host().querySelector('.project-tree__gear')).toBeNull()

      fixture.componentRef.setInput('canAdministerSelected', true)
      fixture.detectChanges()
      ;(host().querySelector('.project-tree__gear') as HTMLButtonElement).click()

      expect(actions).toEqual([{ kind: 'configure', projectId: 'a' }])
    })

    it('offers New project to a namespace member, and hides it otherwise', () => {
      render({ projects: [] })
      ;(host().querySelector('.project-tree__new') as HTMLButtonElement).click()
      expect(actions).toEqual([{ kind: 'create-project' }])

      fixture.componentRef.setInput('canCreate', false)
      fixture.detectChanges()
      expect(host().querySelector('.project-tree__new')).toBeNull()
    })

    it('opening a case reports it with the project of its node', () => {
      render({
        projects: [item('p-1')],
        selectedProjectId: 'p-1',
        projectCases: { 'p-1': [caseOf('c-1', 'First case')] },
      })
      ;(host().querySelector('.case-tree-node__select') as HTMLButtonElement).click()

      expect(actions).toEqual([{ kind: 'select-case', projectId: 'p-1', caseId: 'c-1' }])
    })
  })

  describe('under a search', () => {
    const projects = [item('alpha'), item('beta'), item('gamma')]
    const projectCases = {
      alpha: [caseOf('c-a', 'Billing migration')],
      beta: [caseOf('c-b', 'Holiday planning')],
      gamma: [caseOf('c-g', 'Roadmap')],
    }

    it('is not a search while the text is too short', () => {
      render({ projects, projectCases, filterQuery: 'b' })

      expect(names()).toEqual(['alpha', 'beta', 'gamma'])
      expect(caseTitles()).toEqual([])
    })

    it('unfolds the projects that have a matching case and hides the others', () => {
      render({ projects, projectCases, filterQuery: 'billing' })

      expect(names()).toEqual(['alpha'])
      expect(caseTitles()).toEqual(['Billing migration'])
    })

    it('shows every case of a project whose name matches', () => {
      render({
        projects,
        projectCases: { ...projectCases, beta: [caseOf('c-b', 'Holiday planning'), caseOf('c-b2', 'Other')] },
        filterQuery: 'beta',
      })

      expect(names()).toEqual(['beta'])
      expect(caseTitles()).toEqual(expect.arrayContaining(['Holiday planning', 'Other']))
    })

    it('restores the fold state when the search ends', () => {
      render({ projects, projectCases, filterQuery: 'billing' })

      fixture.componentRef.setInput('filterQuery', '')
      fixture.detectChanges()

      expect(names()).toEqual(['alpha', 'beta', 'gamma'])
      expect(caseTitles()).toEqual([])
    })
  })
})
