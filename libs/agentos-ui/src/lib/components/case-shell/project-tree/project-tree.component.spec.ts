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

    it('shows an accessible project with a folder icon, and a locked one with a lock', () => {
      render({ projects: [item('a'), item('b', false)] })

      const icon = (row: HTMLElement) => row.querySelector('.project-tree__icon')?.textContent?.trim()
      expect(rows().map(icon).sort()).toEqual(['folder', 'lock'])
    })
  })

  describe('browse only (#2158)', () => {
    const projectCases = { a: [caseOf('c-1', 'First case')] }

    it('has no fold chevron and no 3-dot menu, and keeps the names', () => {
      render({ projects: [item('a', true, { role: 'ADMIN' }), item('b')], browseOnly: true })

      expect(chevrons()).toHaveLength(0)
      expect(host().querySelector('ds-kebab-menu')).toBeNull()
      expect(host().querySelectorAll('.project-tree__chevron-spacer')).toHaveLength(2)
      expect(names()).toEqual(['a', 'b'])
    })

    it('opens a project from its name, and unfolds nothing, not even the project in view', () => {
      render({ projects: [item('a')], projectCases, selectedProjectId: 'a', browseOnly: true })

      rows()[0].click()

      expect(actions).toEqual([{ kind: 'open-project', projectId: 'a' }])
      expect(caseTitles()).toEqual([])
      expect(host().textContent).not.toContain('Loading')
    })

    it('still lists the archived projects under the Archives folder', () => {
      render({ projects: [item('a'), item('old', true, { archived: true })], browseOnly: true })

      expect(names()).toEqual(['a'])
      host().querySelector<HTMLButtonElement>('.project-tree__archives-toggle')!.click()
      fixture.detectChanges()

      expect(names()).toEqual(['a', 'old'])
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

  describe('row layout (#2165)', () => {
    const rowsBox = () => Array.from(host().querySelectorAll<HTMLElement>('.project-tree__row'))

    it('puts the selected fill on the whole row of the project in view, menu included', () => {
      render({
        projects: [item('a', true, { role: 'ADMIN' }), item('b', true, { role: 'ADMIN' })],
        selectedProjectId: 'b',
      })

      const [rowA, rowB] = rowsBox()
      expect(rowA.classList).not.toContain('project-tree__row--active')
      expect(rowB.classList).toContain('project-tree__row--active')
      expect(rowB.querySelector('.project-tree__item--active')).not.toBeNull()
      expect(rowB.querySelector('ds-kebab-menu')).not.toBeNull()
    })

    it('marks the row of a locked project, so that it takes no hover fill', () => {
      render({ projects: [item('a'), item('l', false)] })

      const [rowA, rowL] = rowsBox()
      expect(rowA.classList).not.toContain('project-tree__row--locked')
      expect(rowL.classList).toContain('project-tree__row--locked')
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

    it('has no settings gear any more: the settings are an entry of the menu of the project', () => {
      render({ projects: [item('a', true, { role: 'ADMIN' })], selectedProjectId: 'a' })

      expect(host().querySelector('.project-tree__gear')).toBeNull()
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

  describe('favorites', () => {
    it('pins the starred projects at the top, sorted by name, ahead of the more active ones', () => {
      render({
        projects: [
          item('busy', true, { lastActivityAt: '2026-12-10T10:00:00Z' }),
          item('zulu', true, { favorite: true }),
          item('alpha', true, { favorite: true }),
          item('quiet'),
        ],
      })

      expect(names()).toEqual(['alpha', 'zulu', 'busy', 'quiet'])
    })

    it('marks a starred project with a star, and says so to screen readers', () => {
      render({ projects: [item('a', true, { favorite: true }), item('b')] })

      expect(rows()[0].querySelector('.project-tree__star')).not.toBeNull()
      expect(rows()[0].textContent).toContain('favorite')
      expect(rows()[1].querySelector('.project-tree__star')).toBeNull()
    })
  })

  describe('archives', () => {
    const archivesToggle = () => host().querySelector<HTMLButtonElement>('.project-tree__archives-toggle')
    const archivedRows = () =>
      Array.from(host().querySelectorAll('.project-tree__nodes--archived .project-tree__name')).map((node) =>
        node.textContent?.trim()
      )

    it('has no Archives folder when nothing is archived', () => {
      render({ projects: [item('a')] })

      expect(archivesToggle()).toBeNull()
    })

    it('takes an archived project out of the tree and puts it under a folded Archives folder with its count', () => {
      render({ projects: [item('a'), item('old', true, { archived: true }), item('older', true, { archived: true })] })

      expect(names()).toEqual(['a'])
      expect(archivesToggle()?.textContent).toContain('Archives')
      expect(archivesToggle()?.querySelector('.project-tree__count')?.textContent?.trim()).toBe('2')
      expect(archivesToggle()?.getAttribute('aria-expanded')).toBe('false')
      expect(archivedRows()).toEqual([])
    })

    it('opens on a click, lists the archived projects by name, and folds on another', () => {
      render({ projects: [item('b', true, { archived: true }), item('a', true, { archived: true })] })

      archivesToggle()?.click()
      fixture.detectChanges()
      expect(archivesToggle()?.getAttribute('aria-expanded')).toBe('true')
      expect(archivedRows()).toEqual(['a', 'b'])

      archivesToggle()?.click()
      fixture.detectChanges()
      expect(archivedRows()).toEqual([])
    })

    it('opens by itself when the project in view is archived', () => {
      render({ projects: [item('a'), item('old', true, { archived: true })], selectedProjectId: 'old' })

      expect(archivesToggle()?.getAttribute('aria-expanded')).toBe('true')
      expect(archivedRows()).toEqual(['old'])
    })

    it('stays folded when the project in view is not archived', () => {
      render({ projects: [item('a'), item('old', true, { archived: true })], selectedProjectId: 'a' })

      expect(archivesToggle()?.getAttribute('aria-expanded')).toBe('false')
    })

    it('lets the user fold it even though the project in view is archived', () => {
      render({ projects: [item('old', true, { archived: true })], selectedProjectId: 'old' })

      archivesToggle()?.click()
      fixture.detectChanges()

      expect(archivedRows()).toEqual([])
    })

    it('shows a project that is both starred and archived under Archives only', () => {
      render({ projects: [item('both', true, { favorite: true, archived: true })], selectedProjectId: 'both' })

      // The project in view is archived, so Archives is open: the rows of the main list are the ones outside of it.
      const mainList = Array.from(
        host().querySelectorAll('.project-tree__nodes:not(.project-tree__nodes--archived) .project-tree__name')
      )
      expect(mainList).toEqual([])
      expect(archivedRows()).toEqual(['both'])
    })

    it('does not say there is no project when every project is archived', () => {
      render({ projects: [item('old', true, { archived: true })] })

      expect(host().textContent).not.toContain('No project yet.')
    })

    it('opens under a search, to find what it matches', () => {
      render({
        projects: [item('a'), item('old billing', true, { archived: true })],
        filterQuery: 'billing',
      })

      expect(archivedRows()).toEqual(['old billing'])
    })
  })

  describe('the menu of a project', () => {
    const menuOf = (index: number) => host().querySelectorAll<HTMLElement>('ds-kebab-menu')[index]
    const menuCount = () => host().querySelectorAll('ds-kebab-menu').length

    it('is offered on every project the caller can open, and on none they cannot', () => {
      render({ projects: [item('a'), item('b'), item('secret', false)] })

      expect(menuCount()).toBe(2)
    })

    it('is offered on an archived project too, which is how it is unarchived', () => {
      render({ projects: [item('old', true, { archived: true })], selectedProjectId: 'old' })

      expect(menuCount()).toBe(1)
    })

    it('names the project it acts on', () => {
      render({ projects: [item('Roadmap')] })

      expect(menuOf(0).querySelector('button')?.getAttribute('aria-label')).toBe('Actions for Roadmap')
    })

    it('reports the entry picked, with the project it belongs to', () => {
      render({ projects: [item('a', true, { role: 'ADMIN' })] })
      const tree = fixture.componentInstance as unknown as { onMenu(project: ProjectListItem, key: string): void }

      tree.onMenu(item('a', true, { role: 'ADMIN' }), 'archive')
      tree.onMenu(item('a', true, { role: 'ADMIN' }), 'settings')

      expect(actions).toEqual([
        { kind: 'project-menu', projectId: 'a', key: 'archive' },
        { kind: 'project-menu', projectId: 'a', key: 'settings' },
      ])
    })

    it('ignores a separator or any key that is not an entry', () => {
      render({ projects: [item('a')] })
      const tree = fixture.componentInstance as unknown as { onMenu(project: ProjectListItem, key: string): void }

      tree.onMenu(item('a'), 'sep-1')
      tree.onMenu(item('a'), 'nonsense')

      expect(actions).toEqual([])
    })

    it('builds its entries from the rights of the project: an admin gets archive and delete, a member does not', () => {
      render({ projects: [item('admin', true, { role: 'ADMIN' }), item('member', true, { role: 'MEMBER' })] })
      const tree = fixture.componentInstance as unknown as {
        menuItemsOf(project: ProjectListItem): { key: string }[]
      }
      const keysOf = (project: ProjectListItem) => tree.menuItemsOf(project).map((entry) => entry.key)

      expect(keysOf(item('admin', true, { role: 'ADMIN' }))).toEqual(
        expect.arrayContaining(['members', 'files', 'favorite', 'settings', 'copyLink', 'archive', 'delete'])
      )
      expect(keysOf(item('member', true, { role: 'MEMBER' }))).toEqual(
        expect.arrayContaining(['members', 'files', 'favorite', 'settings', 'copyLink'])
      )
      expect(keysOf(item('member', true, { role: 'MEMBER' }))).not.toContain('archive')
      expect(keysOf(item('member', true, { role: 'MEMBER' }))).not.toContain('delete')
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
