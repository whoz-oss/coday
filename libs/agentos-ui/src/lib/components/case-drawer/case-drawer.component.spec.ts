import { ApplicationRef, ComponentRef, createComponent, EnvironmentInjector } from '@angular/core'
import { fakeAsync, flush, TestBed } from '@angular/core/testing'
import { Case, CaseRoleEnum } from '@whoz-oss/agentos-api-client'
import { CaseDrawerComponent, CaseTreeItem, compactGlyphStatus, showsActivity } from './case-drawer.component'

const adminNode = (overrides: Partial<CaseTreeItem> = {}): CaseTreeItem => ({
  id: 'x',
  name: 'x',
  favorite: false,
  canStar: true,
  canDelete: true,
  canRename: true,
  canCreateSubCase: true,
  status: 'IDLE',
  hasRunningDescendant: false,
  children: [],
  ...overrides,
})

const memberNode = (overrides: Partial<CaseTreeItem> = {}): CaseTreeItem =>
  adminNode({ id: 'y', name: 'y', canDelete: false, canRename: false, ...overrides })

/**
 * Instantiate CaseDrawerComponent inside an injection context and wire up
 * signal inputs via ComponentRef.setInput().
 *
 * We use createComponent() + ApplicationRef.attachView() so that signal
 * inputs are properly initialised (input() requires an injection context).
 *
 * The host is appended to the document because focus is only observable on a connected
 * element: HTMLElement.focus() is a no-op on a detached node, so a focus assertion against a
 * floating host silently reads document.body and passes for the wrong reason. [cleanupHosts]
 * removes them again.
 *
 * Returns the ComponentRef so a test can push new inputs afterwards; use [makeComponent]
 * when only the instance is needed.
 */
function makeComponentRef(cases: Case[] = [], activeCaseId: string | null = null): ComponentRef<CaseDrawerComponent> {
  const environmentInjector = TestBed.inject(EnvironmentInjector)
  const appRef = TestBed.inject(ApplicationRef)

  const ref = createComponent(CaseDrawerComponent, { environmentInjector })
  appRef.attachView(ref.hostView)
  document.body.appendChild(ref.location.nativeElement)

  if (cases.length) ref.setInput('cases', cases)
  if (activeCaseId) ref.setInput('activeCaseId', activeCaseId)
  ref.changeDetectorRef.detectChanges()

  return ref
}

function cleanupHosts(): void {
  document.querySelectorAll('agentos-case-drawer').forEach((node) => node.remove())
}

function makeComponent(cases: Case[] = [], activeCaseId: string | null = null): CaseDrawerComponent {
  return makeComponentRef(cases, activeCaseId).instance
}

/**
 * Change detection PLUS the after-render hooks. The rename editor's focus and its
 * abandon-when-the-row-is-gone guard both live in an afterRenderEffect, which detectChanges()
 * alone does not run.
 */
function render(ref: ComponentRef<CaseDrawerComponent>): void {
  ref.changeDetectorRef.detectChanges()
  TestBed.inject(ApplicationRef).tick()
}

function host(ref: ComponentRef<CaseDrawerComponent>): HTMLElement {
  return ref.location.nativeElement as HTMLElement
}

describe('CaseDrawerComponent', () => {
  afterEach(() => {
    cleanupHosts()
    TestBed.resetTestingModule()
  })

  it('emits deleteRequested with the case id when a delete is requested', () => {
    const component = makeComponent()
    const emitted: string[] = []
    component.deleteRequested.subscribe((id) => emitted.push(id))

    component['onDeleteRequested']('case-42')

    expect(emitted).toEqual(['case-42'])
  })

  it('emits starToggled with the opposite state when a star is toggled', () => {
    const component = makeComponent()
    const emitted: Array<{ id: string; starred: boolean }> = []
    component.starToggled.subscribe((e) => emitted.push(e))

    component['onStarToggled']({
      id: 'case-9',
      name: 'case-9',
      favorite: false,
      canStar: true,
      canDelete: false,
      canRename: false,
    })

    expect(emitted).toEqual([{ id: 'case-9', starred: true }])
  })

  it('emits starToggled with starred=false when un-starring a favorited case', () => {
    const component = makeComponent()
    const emitted: Array<{ id: string; starred: boolean }> = []
    component.starToggled.subscribe((e) => emitted.push(e))

    component['onStarToggled']({
      id: 'case-9',
      name: 'case-9',
      favorite: true,
      canStar: true,
      canDelete: false,
      canRename: false,
    })

    expect(emitted).toEqual([{ id: 'case-9', starred: false }])
  })

  it('does not mutate the node on toggle (optimism lives in CaseStateService)', () => {
    const component = makeComponent()
    const item = { id: 'case-9', name: 'case-9', favorite: false, canStar: true, canDelete: false, canRename: false }

    component['onStarToggled'](item)

    expect(item.favorite).toBe(false)
  })

  it('nests child cases under their parent (tree from parentCaseId)', () => {
    const cases: Case[] = [
      { id: 'parent', namespaceId: 'ns', title: 'Parent' } as unknown as Case,
      { id: 'child', namespaceId: 'ns', title: 'Child', parentCaseId: 'parent' } as unknown as Case,
    ]
    const component = makeComponent(cases)

    const roots = component['rootItems']()
    expect(roots.map((i) => i.id)).toEqual(['parent'])
    expect(roots[0].children.map((i) => i.id)).toEqual(['child'])
  })

  it('offers sub-case creation only for writable root cases and emits the parent without selecting it', () => {
    const ref = makeComponentRef(
      [
        { id: 'root', namespaceId: 'ns', title: 'Root', role: CaseRoleEnum.ADMIN } as Case,
        { id: 'member', namespaceId: 'ns', title: 'Member', role: CaseRoleEnum.MEMBER } as Case,
        { id: 'child', namespaceId: 'ns', title: 'Child', role: CaseRoleEnum.ADMIN, parentCaseId: 'root' } as Case,
        { id: 'orphan', namespaceId: 'ns', title: 'Orphan', role: CaseRoleEnum.ADMIN, parentCaseId: 'hidden' } as Case,
      ],
      'child'
    )
    const created: string[] = []
    const selected: string[] = []
    ref.instance.subCaseCreateRequested.subscribe((id) => created.push(id))
    ref.instance.caseSelected.subscribe((id) => selected.push(id))
    render(ref)

    const buttons = host(ref).querySelectorAll<HTMLButtonElement>('button[title="Create sub-case"]')
    expect(buttons).toHaveLength(1)
    buttons[0].click()
    expect(created).toEqual(['root'])
    expect(selected).toEqual([])
  })

  it('carries favorite, canDelete and canRename onto each tree node', () => {
    const cases: Case[] = [
      { id: 'admin-fav', namespaceId: 'ns', favorite: true, role: CaseRoleEnum.ADMIN } as unknown as Case,
      { id: 'member', namespaceId: 'ns', favorite: false, role: CaseRoleEnum.MEMBER } as unknown as Case,
    ]
    const component = makeComponent(cases)

    const byId = (id: string) => component['rootItems']().find((i) => i.id === id)!
    expect(byId('admin-fav').canDelete).toBe(true)
    expect(byId('admin-fav').canRename).toBe(true)
    expect(byId('admin-fav').favorite).toBe(true)
    expect(byId('member').canDelete).toBe(false)
    expect(byId('member').canRename).toBe(false)
  })

  it('groups favorited roots under a Favorites section (favorites first)', () => {
    const cases: Case[] = [
      { id: 'plain', namespaceId: 'ns', favorite: false } as unknown as Case,
      { id: 'fav', namespaceId: 'ns', favorite: true } as unknown as Case,
    ]
    const component = makeComponent(cases)

    const roots = component['rootItems']()
    // Favorites are promoted to the top under a "Favorites" group.
    expect(roots[0].id).toBe('fav')
    expect(roots[0].groupKey).toBe('favorites')
    expect(roots[0].groupLabel).toBe('Favorites')
    // Non-favorites are grouped by date below (no date = 'older').
    expect(roots[1].id).toBe('plain')
    expect(roots[1].groupKey).toBe('older')
  })

  it('keeps a favorited sub-case nested under its favorited parent (not flattened)', () => {
    const cases: Case[] = [
      { id: 'parent', namespaceId: 'ns', title: 'Parent', favorite: true } as unknown as Case,
      {
        id: 'child-fav',
        namespaceId: 'ns',
        title: 'Child fav',
        parentCaseId: 'parent',
        favorite: true,
      } as unknown as Case,
      {
        id: 'child-plain',
        namespaceId: 'ns',
        title: 'Child plain',
        parentCaseId: 'parent',
        favorite: false,
      } as unknown as Case,
    ]
    const component = makeComponent(cases)

    const roots = component['rootItems']()
    // Only the parent is a top-level Favorites entry — the favorited child is NOT flattened beside it.
    expect(roots.map((i) => i.id)).toEqual(['parent'])
    expect(roots[0].groupKey).toBe('favorites')
    // Both children (favorited and not) stay nested under the favorited parent.
    expect(roots[0].children.map((i) => i.id).sort()).toEqual(['child-fav', 'child-plain'])
  })

  it('groups by date when nothing is favorited', () => {
    const cases: Case[] = [{ id: 'a', namespaceId: 'ns', favorite: false } as unknown as Case]
    const component = makeComponent(cases)

    // No favorites: cases are grouped by recency (no date = falls into "older").
    expect(component['rootItems']()[0].groupKey).toBe('older')
  })

  it('builds overflow-menu items: create sub-case, star, rename, then stop and delete behind a separator', () => {
    const component = makeComponent()

    const admin = component['menuItemsFor'](adminNode())
    expect(admin.map((i) => i.key)).toEqual(['subCase', 'star', 'rename', 'sep', 'stop', 'delete'])
    expect(admin.find((i) => i.key === 'star')?.label).toBe('Add to favorites')
    expect(admin.find((i) => i.key === 'sep')?.variant).toBe('separator')
    expect(admin.find((i) => i.key === 'stop')?.variant).toBe('danger')
    expect(admin.find((i) => i.key === 'delete')?.variant).toBe('danger')
    expect(admin.find((i) => i.key === 'delete')?.label).toBe('Delete case')

    const favMember = component['menuItemsFor'](memberNode({ favorite: true, canCreateSubCase: false }))
    expect(favMember.map((i) => i.key)).toEqual(['star'])
    expect(favMember[0].label).toBe('Remove from favorites')
  })

  it('dispatches overflow-menu actions: star emits, delete only asks for a confirmation', () => {
    const component = makeComponent()
    const stars: Array<{ id: string; starred: boolean }> = []
    const deletes: string[] = []
    component.starToggled.subscribe((e) => stars.push(e))
    component.deleteRequested.subscribe((id) => deletes.push(id))
    const node = adminNode({ id: 'case-1', name: 'case-1' })

    component['onMenuAction'](node, 'star')
    component['onMenuAction'](node, 'delete')

    expect(stars).toEqual([{ id: 'case-1', starred: true }])
    expect(deletes).toEqual([])

    component['onConfirmPending']()

    expect(deletes).toEqual(['case-1'])
  })

  describe('cases without a direct relation (namespace admin, All cases)', () => {
    // No role: the caller reaches the case through namespace-ADMIN transitivity only.
    const NO_ROLE = { id: 'n', namespaceId: 'ns', title: 'Not mine', favorite: false } as unknown as Case
    const MEMBER = { id: 'm', namespaceId: 'ns', title: 'Member', favorite: false, role: CaseRoleEnum.MEMBER } as Case
    const ADMIN = { id: 'a', namespaceId: 'ns', title: 'Admin', favorite: false, role: CaseRoleEnum.ADMIN } as Case

    it('can star only a case the caller has a direct relation on', () => {
      const component = makeComponent([NO_ROLE, MEMBER, ADMIN])

      const byId = (id: string) => component['rootItems']().find((i) => i.id === id)!
      expect(byId('n').canStar).toBe(false)
      expect(byId('m').canStar).toBe(true)
      expect(byId('a').canStar).toBe(true)
    })

    it('hides the star action of a case with no role, keeps it for the others', () => {
      const ref = makeComponentRef([NO_ROLE, MEMBER])
      render(ref)

      const rows = Array.from(host(ref).querySelectorAll<HTMLElement>('.case-tree-node__row'))
      const rowOf = (name: string) => rows.find((row) => row.textContent?.includes(name))!
      expect(rowOf('Not mine').querySelector('[title="Add to favorites"]')).toBeNull()
      expect(rowOf('Member').querySelector('[title="Add to favorites"]')).not.toBeNull()
    })

    it('offers no rename, delete, stop or sub-case on a case with no role', () => {
      const ref = makeComponentRef([NO_ROLE])
      render(ref)

      const root = host(ref)
      expect(root.querySelector('[title="Rename case"]')).toBeNull()
      expect(root.querySelector('[title="Delete case"]')).toBeNull()
      expect(root.querySelector('[title^="Stop case"]')).toBeNull()
      expect(root.querySelector('[title="Create sub-case"]')).toBeNull()
    })

    it('still lets the caller open such a case', () => {
      const ref = makeComponentRef([NO_ROLE])
      const selected: string[] = []
      ref.instance.caseSelected.subscribe((id) => selected.push(id))
      render(ref)

      host(ref).querySelector<HTMLButtonElement>('.case-tree-node__select')!.click()

      expect(selected).toEqual(['n'])
    })

    it('does not emit a star for such a case through the menu action', () => {
      const component = makeComponent()
      const stars: Array<{ id: string; starred: boolean }> = []
      component.starToggled.subscribe((e) => stars.push(e))

      component['onMenuAction'](adminNode({ canStar: false }), 'star')

      expect(stars).toEqual([])
      expect(component['menuItemsFor'](adminNode({ canStar: false })).map((i) => i.key)).toEqual([
        'subCase',
        'rename',
        'sep',
        'stop',
        'delete',
      ])
    })
  })

  // Touch mode (burger drawer below 900px): 44px targets and one '⋯' menu per row. Without the input, the
  // drawer is the desktop one, which every other spec of this file guards.
  describe('touch mode', () => {
    const mk = (id: string, extra: Record<string, unknown> = {}): Case =>
      ({
        id,
        namespaceId: 'ns',
        title: `Title ${id}`,
        role: CaseRoleEnum.ADMIN,
        status: 'IDLE',
        ...extra,
      }) as unknown as Case
    const CASE_A = mk('a')

    function touchRef(cases: Case[], touch = true): ComponentRef<CaseDrawerComponent> {
      const ref = makeComponentRef(cases)
      ref.setInput('touch', touch)
      render(ref)
      return ref
    }

    const trigger = (ref: ComponentRef<CaseDrawerComponent>, id: string) =>
      host(ref).querySelector<HTMLButtonElement>(`[data-track="CaseDrawer-menu_${id}"]`)

    /** Opens the menu of a row: its panel is in the CDK overlay, outside the host. */
    function openMenu(ref: ComponentRef<CaseDrawerComponent>, id: string): void {
      trigger(ref, id)!.click()
      render(ref)
    }

    const menuItem = (key: string, id: string) =>
      document.querySelector<HTMLButtonElement>(`[data-track="CaseDrawer-${key}_${id}"]`)

    describe('desktop guard', () => {
      it('keeps the hover actions and renders no menu without the touch input', () => {
        const ref = touchRef([CASE_A], false)

        expect(host(ref).classList).not.toContain('case-drawer--touch')
        expect(host(ref).querySelector('.case-tree-node__actions')).not.toBeNull()
        expect(host(ref).querySelector('ds-kebab-menu')).toBeNull()
      })
    })

    describe('rendering', () => {
      it('marks the host, drops the hover actions and gives each admin row one named trigger', () => {
        const ref = touchRef([CASE_A, mk('b')])

        expect(host(ref).classList).toContain('case-drawer--touch')
        expect(host(ref).querySelector('.case-tree-node__actions')).toBeNull()
        expect(host(ref).querySelectorAll('.case-tree-node__row')).toHaveLength(2)
        expect(host(ref).querySelectorAll('ds-kebab-menu')).toHaveLength(2)
        expect(trigger(ref, 'a')!.getAttribute('aria-label')).toBe('Actions for Title a')
        expect(trigger(ref, 'b')!.getAttribute('aria-label')).toBe('Actions for Title b')
      })

      it('keeps the status label on every row', () => {
        const ref = touchRef([CASE_A, mk('b', { status: 'RUNNING' })])

        const labels = Array.from(host(ref).querySelectorAll('.case-tree-node__status-label')).map((n) =>
          n.textContent?.trim()
        )
        expect(labels.sort()).toEqual(['idle', 'running'])
      })

      it('renders no trigger on a case with no role, which can still be opened', () => {
        const noRole = { id: 'n', namespaceId: 'ns', title: 'Not mine' } as unknown as Case
        const ref = touchRef([noRole])
        const selected: string[] = []
        ref.instance.caseSelected.subscribe((id) => selected.push(id))

        expect(ref.instance['menuItemsFor'](ref.instance['rootItems']()[0])).toEqual([])
        expect(host(ref).querySelector('ds-kebab-menu')).toBeNull()

        host(ref).querySelector<HTMLButtonElement>('.case-tree-node__select')!.click()
        expect(selected).toEqual(['n'])
      })
    })

    describe('menu content', () => {
      it('lists the actions of an admin root, with stop and delete as danger items behind a separator', () => {
        const ref = touchRef([CASE_A])
        openMenu(ref, 'a')

        const items = Array.from(document.querySelectorAll<HTMLElement>('.mat-mdc-menu-panel [role="menuitem"]'))
        expect(items.map((i) => i.getAttribute('data-track'))).toEqual([
          'CaseDrawer-subCase_a',
          'CaseDrawer-star_a',
          'CaseDrawer-rename_a',
          'CaseDrawer-stop_a',
          'CaseDrawer-delete_a',
        ])
        expect(document.querySelectorAll('.mat-mdc-menu-panel mat-divider')).toHaveLength(1)
        expect(menuItem('stop', 'a')!.getAttribute('data-variant')).toBe('danger')
        expect(menuItem('delete', 'a')!.getAttribute('data-variant')).toBe('danger')
        expect(menuItem('star', 'a')!.textContent).toContain('Add to favorites')
      })

      it.each(['KILLED', 'ERROR'])('offers no stop on a %s case', (status) => {
        const items = makeComponent()['menuItemsFor'](adminNode({ status }))

        expect(items.map((i) => i.key)).toEqual(['subCase', 'star', 'rename', 'sep', 'delete'])
      })

      it('offers no sub-case on a child case', () => {
        const ref = touchRef([mk('p'), mk('c', { parentCaseId: 'p' })], true)
        const child = ref.instance['rootItems']()[0].children[0]

        const keys = ref.instance['menuItemsFor'](child).map((i) => i.key)

        expect(keys).toEqual(['star', 'rename', 'sep', 'stop', 'delete'])
      })

      it('offers the star only to a member, with no separator', () => {
        const ref = touchRef([mk('m', { role: CaseRoleEnum.MEMBER })])
        const member = ref.instance['rootItems']()[0]

        expect(ref.instance['menuItemsFor'](member).map((i) => i.key)).toEqual(['star'])
      })

      it('offers to remove a favorite from the favorites', () => {
        const ref = touchRef([mk('f', { favorite: true })])
        const fav = ref.instance['rootItems']()[0]

        expect(ref.instance['menuItemsFor'](fav).find((i) => i.key === 'star')?.label).toBe('Remove from favorites')
      })
    })

    describe('actions', () => {
      it('does not select the case when the trigger is tapped', () => {
        const ref = touchRef([CASE_A])
        const selected: string[] = []
        ref.instance.caseSelected.subscribe((id) => selected.push(id))

        openMenu(ref, 'a')

        expect(selected).toEqual([])
      })

      it('emits starToggled with the opposite state', () => {
        const ref = touchRef([CASE_A])
        const stars: Array<{ id: string; starred: boolean }> = []
        ref.instance.starToggled.subscribe((e) => stars.push(e))
        openMenu(ref, 'a')

        menuItem('star', 'a')!.click()

        expect(stars).toEqual([{ id: 'a', starred: true }])
      })

      it('emits subCaseCreateRequested for the parent, without selecting it', () => {
        const ref = touchRef([CASE_A])
        const created: string[] = []
        const selected: string[] = []
        ref.instance.subCaseCreateRequested.subscribe((id) => created.push(id))
        ref.instance.caseSelected.subscribe((id) => selected.push(id))
        openMenu(ref, 'a')

        menuItem('subCase', 'a')!.click()

        expect(created).toEqual(['a'])
        expect(selected).toEqual([])
      })

      const dialog = (ref: ComponentRef<CaseDrawerComponent>) => host(ref).querySelector('[role="dialog"]')
      const confirmButton = (ref: ComponentRef<CaseDrawerComponent>) =>
        host(ref).querySelector<HTMLButtonElement>('.ds-confirm-dialog__button--confirm')!
      const cancelButton = (ref: ComponentRef<CaseDrawerComponent>) =>
        host(ref).querySelector<HTMLButtonElement>('.ds-confirm-dialog__button--cancel')!

      it('asks before stopping, then emits killRequested once on confirm', () => {
        const ref = touchRef([CASE_A])
        const killed: string[] = []
        ref.instance.killRequested.subscribe((id) => killed.push(id))
        openMenu(ref, 'a')

        menuItem('stop', 'a')!.click()
        render(ref)

        expect(dialog(ref)?.getAttribute('aria-label')).toBe('Stop this case?')
        expect(killed).toEqual([])

        confirmButton(ref).click()
        render(ref)

        expect(killed).toEqual(['a'])
        expect(dialog(ref)).toBeNull()
      })

      it('emits nothing when the stop is cancelled', () => {
        const ref = touchRef([CASE_A])
        const killed: string[] = []
        ref.instance.killRequested.subscribe((id) => killed.push(id))
        openMenu(ref, 'a')
        menuItem('stop', 'a')!.click()
        render(ref)

        cancelButton(ref).click()
        render(ref)

        expect(killed).toEqual([])
        expect(dialog(ref)).toBeNull()
      })

      it('asks before deleting, then emits deleteRequested once on confirm', () => {
        const ref = touchRef([CASE_A])
        const deleted: string[] = []
        ref.instance.deleteRequested.subscribe((id) => deleted.push(id))
        openMenu(ref, 'a')

        menuItem('delete', 'a')!.click()
        render(ref)

        expect(dialog(ref)?.getAttribute('aria-label')).toBe('Delete this case?')
        expect(dialog(ref)?.textContent).toContain('"Title a" and its history will be deleted')
        expect(deleted).toEqual([])

        confirmButton(ref).click()
        render(ref)

        expect(deleted).toEqual(['a'])
        expect(dialog(ref)).toBeNull()
      })

      it('emits nothing when the delete is cancelled, and the row stays', () => {
        const ref = touchRef([CASE_A])
        const deleted: string[] = []
        ref.instance.deleteRequested.subscribe((id) => deleted.push(id))
        openMenu(ref, 'a')
        menuItem('delete', 'a')!.click()
        render(ref)

        cancelButton(ref).click()
        render(ref)

        expect(deleted).toEqual([])
        expect(dialog(ref)).toBeNull()
        expect(trigger(ref, 'a')).not.toBeNull()
      })
    })

    // The menu gives the focus back to its trigger when it closes: the editor must keep the one it takes.
    describe('rename from the menu', () => {
      it('opens the editor focused, hides the trigger while editing and brings it back after', fakeAsync(() => {
        const ref = touchRef([CASE_A])
        openMenu(ref, 'a')

        menuItem('rename', 'a')!.click()
        render(ref)
        flush()

        const input = host(ref).querySelector<HTMLInputElement>('.case-tree-node__name-input')
        expect(input).not.toBeNull()
        expect(document.activeElement).toBe(input)
        expect(ref.instance['editingCaseId']()).toBe('a')
        expect(trigger(ref, 'a')).toBeNull()

        input!.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter' }))
        render(ref)
        flush()

        expect(ref.instance['editingCaseId']()).toBeNull()
        expect(trigger(ref, 'a')).not.toBeNull()
      }))
    })
  })

  it('lets the user collapse an auto-expanded ancestor of the active case', () => {
    // Parent P with child C; C is the active case, so P is auto-expanded as an ancestor.
    const cases = [
      { id: 'p', title: 'Parent', favorite: false } as Case,
      { id: 'c', title: 'Child', favorite: false, parentCaseId: 'p' } as Case,
    ]
    const component = makeComponent(cases, 'c')

    expect(component['isExpanded']('p')).toBe(true)

    // The user can now collapse it despite the auto-expand, and re-expand it.
    component['toggleExpand'](new Event('click'), 'p')
    expect(component['isExpanded']('p')).toBe(false)

    component['toggleExpand'](new Event('click'), 'p')
    expect(component['isExpanded']('p')).toBe(true)
  })

  describe('case summary', () => {
    const CASES = [
      {
        id: 'a',
        namespaceId: 'ns',
        title: 'Billing',
        summary: 'Migration of the invoicing service to Kotlin.',
      } as Case,
      { id: 'b', namespaceId: 'ns', title: 'Holidays', summary: '  ' } as Case,
      { id: 'c', namespaceId: 'ns', title: 'Plain' } as Case,
    ]

    it('carries the summary onto the tree nodes, blank summaries becoming undefined', () => {
      const component = makeComponent(CASES)

      const byId = (id: string) => component['rootItems']().find((i) => i.id === id)!
      expect(byId('a').summary).toBe('Migration of the invoicing service to Kotlin.')
      expect(byId('b').summary).toBeUndefined()
      expect(byId('c').summary).toBeUndefined()
    })

    it('matches a search on the summary, case-insensitively, as well as on the title and id', () => {
      const ref = makeComponentRef(CASES)

      ref.setInput('filterQuery', 'INVOICING')
      expect(ref.instance['flatFilteredItems']().map((i) => i.id)).toEqual(['a'])

      ref.setInput('filterQuery', 'holi')
      expect(ref.instance['flatFilteredItems']().map((i) => i.id)).toEqual(['b'])

      ref.setInput('filterQuery', 'c')
      expect(ref.instance['flatFilteredItems']().map((i) => i.id)).toContain('c')
    })

    it('matches the summary of a sub-case at any depth', () => {
      const ref = makeComponentRef([
        { id: 'p', namespaceId: 'ns', title: 'Parent' } as Case,
        { id: 'k', namespaceId: 'ns', title: 'Child', parentCaseId: 'p', summary: 'Rollback of the deploy' } as Case,
      ])

      ref.setInput('filterQuery', 'rollback')

      expect(ref.instance['flatFilteredItems']().map((i) => i.id)).toEqual(['k'])
    })

    it('shows the summary as the row tooltip, and only a row that has one', () => {
      const ref = makeComponentRef(CASES)

      const rows = host(ref).querySelectorAll<HTMLElement>('.case-tree-node__row')
      const titles = Array.from(rows).map((row) => row.getAttribute('title'))

      expect(titles.filter((t) => t !== null)).toEqual(['Migration of the invoicing service to Kotlin.'])
    })

    it('shows the summary under the title in search results only', () => {
      const ref = makeComponentRef(CASES)
      render(ref)
      expect(host(ref).querySelector('.case-tree-node__summary')).toBeNull()

      ref.setInput('filterQuery', 'invoicing')
      render(ref)

      const summary = host(ref).querySelector('.case-tree-node__summary')
      expect(summary?.textContent).toContain('Migration of the invoicing service')
    })
  })

  // An ancestor of a running sub-case shows the running spinner, collapsed or not (#1892).
  describe('activity of a branch', () => {
    const mk = (id: string, status: string, parentCaseId?: string, extra: Partial<Case> = {}): Case =>
      ({ id, namespaceId: 'ns', title: id, status, parentCaseId, ...extra }) as unknown as Case

    /** R › C › G (running) and a quiet sibling branch S › T. */
    const family = (grandchildStatus = 'RUNNING'): Case[] => [
      mk('R', 'IDLE'),
      mk('C', 'IDLE', 'R'),
      mk('G', grandchildStatus, 'C'),
      mk('S', 'IDLE'),
      mk('T', 'IDLE', 'S'),
    ]

    const nodeOf = (items: CaseTreeItem[], id: string): CaseTreeItem => {
      for (const item of items) {
        if (item.id === id) return item
        const found = item.children.length ? nodeOf(item.children, id) : undefined
        if (found) return found
      }
      return undefined as unknown as CaseTreeItem
    }

    const rowOf = (ref: ComponentRef<CaseDrawerComponent>, id: string): HTMLElement =>
      Array.from(host(ref).querySelectorAll<HTMLElement>('.case-tree-node__row')).find(
        (row) => row.querySelector('.case-tree-node__name')?.textContent?.trim() === id
      )!

    const runningGlyphs = (row: HTMLElement) => row.querySelectorAll('agentos-case-status-glyph.is-running')

    it('flags every ancestor of a running sub-case, at any depth, and nothing else', () => {
      const roots = makeComponent(family())['rootItems']()

      expect(nodeOf(roots, 'R').hasRunningDescendant).toBe(true)
      expect(nodeOf(roots, 'C').hasRunningDescendant).toBe(true)
      expect(nodeOf(roots, 'G').hasRunningDescendant).toBe(false)
      expect(nodeOf(roots, 'S').hasRunningDescendant).toBe(false)
      expect(nodeOf(roots, 'T').hasRunningDescendant).toBe(false)
    })

    it('keeps the flag while one running descendant is left, and drops it when the last one stops', () => {
      const two = [mk('R', 'IDLE'), mk('A', 'RUNNING', 'R'), mk('B', 'RUNNING', 'R')]
      const ref = makeComponentRef(two)
      expect(nodeOf(ref.instance['rootItems'](), 'R').hasRunningDescendant).toBe(true)

      ref.setInput('cases', [mk('R', 'IDLE'), mk('A', 'IDLE', 'R'), mk('B', 'RUNNING', 'R')])
      expect(nodeOf(ref.instance['rootItems'](), 'R').hasRunningDescendant).toBe(true)

      ref.setInput('cases', [mk('R', 'IDLE'), mk('A', 'IDLE', 'R'), mk('B', 'IDLE', 'R')])
      expect(nodeOf(ref.instance['rootItems'](), 'R').hasRunningDescendant).toBe(false)
    })

    it('shows the spinner on the collapsed ancestor only, and removes it when the last sub-case stops', () => {
      const ref = makeComponentRef(family())
      render(ref)

      expect(ref.instance['isExpanded']('R')).toBe(false)
      expect(runningGlyphs(rowOf(ref, 'R'))).toHaveLength(1)
      expect(runningGlyphs(rowOf(ref, 'S'))).toHaveLength(0)

      ref.setInput('cases', family('IDLE'))
      render(ref)

      expect(runningGlyphs(rowOf(ref, 'R'))).toHaveLength(0)
    })

    it('keeps the spinner on the ancestor once its branch is expanded, and shows it on every level', () => {
      const ref = makeComponentRef(family())
      ref.instance['toggleExpand'](new Event('click'), 'R')
      ref.instance['toggleExpand'](new Event('click'), 'C')
      render(ref)

      expect(runningGlyphs(rowOf(ref, 'R'))).toHaveLength(1)
      expect(runningGlyphs(rowOf(ref, 'C'))).toHaveLength(1)
      // The running leaf keeps its own glyph, one and only one.
      expect(rowOf(ref, 'G').querySelectorAll('agentos-case-status-glyph')).toHaveLength(1)
      expect(runningGlyphs(rowOf(ref, 'G'))).toHaveLength(1)
    })

    it('shows the spinner on a parent that runs itself, not on an idle parent with idle children', () => {
      const ref = makeComponentRef([mk('P', 'RUNNING'), mk('K', 'IDLE', 'P'), mk('Q', 'IDLE'), mk('L', 'IDLE', 'Q')])
      render(ref)

      expect(runningGlyphs(rowOf(ref, 'P'))).toHaveLength(1)
      expect(runningGlyphs(rowOf(ref, 'Q'))).toHaveLength(0)
    })

    it('leaves the glyph of the active leaf sub-case unchanged', () => {
      const ref = makeComponentRef(family(), 'G')
      render(ref)

      const leaf = rowOf(ref, 'G')
      expect(leaf.querySelectorAll('agentos-case-status-glyph')).toHaveLength(1)
      expect(runningGlyphs(leaf)).toHaveLength(1)
    })

    it('keeps a running sub-case nested under a favorited parent, whose row shows the spinner', () => {
      const ref = makeComponentRef([mk('F', 'IDLE', undefined, { favorite: true }), mk('K', 'RUNNING', 'F')])
      render(ref)

      const roots = ref.instance['rootItems']()
      expect(roots.map((i) => i.id)).toEqual(['F'])
      expect(roots[0].children.map((i) => i.id)).toEqual(['K'])
      expect(roots[0].hasRunningDescendant).toBe(true)
      expect(runningGlyphs(rowOf(ref, 'F'))).toHaveLength(1)
    })

    describe('compact rail', () => {
      const glyphOf = (ref: ComponentRef<CaseDrawerComponent>, id: string) =>
        Array.from(host(ref).querySelectorAll<HTMLElement>('.case-drawer-compact__badge'))
          .find((badge) => badge.getAttribute('aria-label')?.startsWith(id + ' '))!
          .querySelector('agentos-case-status-glyph')!

      it('shows the running glyph on a root whose family runs', () => {
        const ref = makeComponentRef(family())
        ref.setInput('compact', true)
        render(ref)

        expect(glyphOf(ref, 'R').classList).toContain('is-running')
        expect(glyphOf(ref, 'S').classList).not.toContain('is-running')
      })

      it('keeps an ERROR or KILLED root visible even when its family runs', () => {
        const ref = makeComponentRef([
          mk('E', 'ERROR'),
          mk('EK', 'RUNNING', 'E'),
          mk('X', 'KILLED'),
          mk('XK', 'RUNNING', 'X'),
        ])
        ref.setInput('compact', true)
        render(ref)

        expect(glyphOf(ref, 'E').classList).toContain('is-error')
        expect(glyphOf(ref, 'X').classList).toContain('is-killed')
      })
    })

    describe('helpers', () => {
      it.each([
        ['RUNNING', false, true],
        ['RUNNING', true, true],
        ['IDLE', true, true],
        ['IDLE', false, false],
        ['PENDING', false, false],
        ['ERROR', true, true],
      ])('showsActivity(%s, descendant=%s) is %s', (status, hasRunningDescendant, expected) => {
        expect(showsActivity({ status, hasRunningDescendant })).toBe(expected)
      })

      it.each([
        ['IDLE', true, 'RUNNING'],
        ['PENDING', true, 'RUNNING'],
        ['RUNNING', false, 'RUNNING'],
        ['ERROR', true, 'ERROR'],
        ['KILLED', true, 'KILLED'],
        ['IDLE', false, 'IDLE'],
        ['PENDING', false, 'PENDING'],
      ])('compactGlyphStatus(%s, descendant=%s) is %s', (status, hasRunningDescendant, expected) => {
        expect(compactGlyphStatus({ status, hasRunningDescendant })).toBe(expected)
      })
    })
  })

  describe('inline rename', () => {
    const CASE_A = { id: 'a', namespaceId: 'ns', title: 'Old name', role: CaseRoleEnum.ADMIN } as unknown as Case
    const editedNode = (name = 'Old name') => adminNode({ id: 'a', name })

    /** Collect renameRequested emissions for the assertions below. */
    function captureRenames(component: CaseDrawerComponent): Array<{ id: string; title: string }> {
      const emitted: Array<{ id: string; title: string }> = []
      component.renameRequested.subscribe((e) => emitted.push(e))
      return emitted
    }

    it('opens the editor seeded with the row label when rename is picked', () => {
      const component = makeComponent([CASE_A])

      component['startRename'](editedNode())

      expect(component['editingCaseId']()).toBe('a')
      expect(component['editingTitle']()).toBe('Old name')
      expect(component['renameError']()).toBeNull()
    })

    it('emits the trimmed title and leaves edit mode on commit', () => {
      const component = makeComponent([CASE_A])
      const emitted = captureRenames(component)

      component['startRename'](editedNode())
      component['onRenameInput']('  New name  ')
      component['commitRename']()

      expect(emitted).toEqual([{ id: 'a', title: 'New name' }])
      expect(component['editingCaseId']()).toBeNull()
    })

    it('does not emit when the title is unchanged (nothing to persist)', () => {
      const component = makeComponent([CASE_A])
      const emitted = captureRenames(component)

      component['startRename'](editedNode())
      component['commitRename']()

      expect(emitted).toEqual([])
      expect(component['editingCaseId']()).toBeNull()
    })

    it('rejects an empty title, keeps the editor open and emits nothing', () => {
      const component = makeComponent([CASE_A])
      const emitted = captureRenames(component)

      component['startRename'](editedNode())
      component['onRenameInput']('   ')
      component['commitRename']()

      expect(emitted).toEqual([])
      expect(component['renameError']()).toBe('Name cannot be empty')
      expect(component['editingCaseId']()).toBe('a')
    })

    it('rejects a title over the maximum length', () => {
      const component = makeComponent([CASE_A])
      const emitted = captureRenames(component)

      component['startRename'](editedNode())
      component['onRenameInput']('x'.repeat(201))
      component['commitRename']()

      expect(emitted).toEqual([])
      expect(component['renameError']()).toContain('too long')
    })

    it('clears the error as soon as the user edits the draft again', () => {
      const component = makeComponent([CASE_A])

      component['startRename'](editedNode())
      component['onRenameInput']('')
      component['commitRename']()
      expect(component['renameError']()).not.toBeNull()

      component['onRenameInput']('New name')

      expect(component['renameError']()).toBeNull()
    })

    it('emits once when commit is called twice', () => {
      const component = makeComponent([CASE_A])
      const emitted = captureRenames(component)

      component['startRename'](editedNode())
      component['onRenameInput']('New name')
      component['commitRename']()
      component['commitRename']()

      expect(emitted).toHaveLength(1)
    })

    it('emits once when the teardown blur follows a commit', () => {
      const component = makeComponent([CASE_A])
      const emitted = captureRenames(component)

      component['startRename'](editedNode())
      component['onRenameInput']('New name')
      component['commitRename']()
      component['onRenameBlur']()

      expect(emitted).toHaveLength(1)
    })

    it('emits nothing when a blur follows a cancel', () => {
      const component = makeComponent([CASE_A])
      const emitted = captureRenames(component)

      component['startRename'](editedNode())
      component['onRenameInput']('New name')
      component['cancelRename']()
      component['onRenameBlur']()

      expect(emitted).toEqual([])
    })

    it('discards an invalid draft on blur rather than leaving the row stuck in edit mode', () => {
      const component = makeComponent([CASE_A])
      const emitted = captureRenames(component)

      component['startRename'](editedNode())
      component['onRenameInput']('')
      component['onRenameBlur']()

      expect(emitted).toEqual([])
      expect(component['editingCaseId']()).toBeNull()
    })

    it('commits on Enter and cancels on Escape', () => {
      const component = makeComponent([CASE_A])
      const emitted = captureRenames(component)

      component['startRename'](editedNode())
      component['onRenameInput']('Renamed')
      component['onRenameKeydown'](new KeyboardEvent('keydown', { key: 'Enter' }))
      expect(emitted).toEqual([{ id: 'a', title: 'Renamed' }])

      component['startRename'](editedNode('Renamed'))
      component['onRenameInput']('Another')
      component['onRenameKeydown'](new KeyboardEvent('keydown', { key: 'Escape' }))

      expect(emitted).toHaveLength(1)
      expect(component['editingCaseId']()).toBeNull()
    })

    it('keeps the editor open when the tree is rebuilt around it', () => {
      // The optimistic title patch replaces every tree node object, hence the id keying.
      const ref = makeComponentRef([CASE_A])
      ref.instance['startRename'](editedNode())

      ref.setInput('cases', [{ ...CASE_A, title: 'Patched' } as unknown as Case])
      render(ref)

      expect(ref.instance['editingCaseId']()).toBe('a')
    })

    // The editor is abandoned whenever its row stops being rendered. The guard checks the
    // input's presence rather than enumerating the reasons a row can disappear, so every one
    // of these is covered by the same code path. (blur) never fires when Angular destroys the
    // view, so without the guard the draft would survive and re-open on stale state.
    it.each([
      ['the case leaves the list', (ref: ComponentRef<CaseDrawerComponent>) => ref.setInput('cases', [])],
      ['a search hides the row', (ref: ComponentRef<CaseDrawerComponent>) => ref.setInput('filterQuery', 'zzz')],
      ['compact mode replaces the tree', (ref: ComponentRef<CaseDrawerComponent>) => ref.setInput('compact', true)],
    ])('abandons the edit when %s', (_label, mutate) => {
      const ref = makeComponentRef([CASE_A])
      ref.instance['startRename'](editedNode())
      render(ref)
      expect(ref.instance['editingCaseId']()).toBe('a')

      mutate(ref)
      render(ref)

      expect(ref.instance['editingCaseId']()).toBeNull()
    })

    it('abandons the edit when an ancestor collapses because the active case changed', () => {
      // Renaming a sub-case then navigating away collapses its parent, destroying the row.
      const parent = { id: 'p', namespaceId: 'ns', title: 'Parent', role: CaseRoleEnum.ADMIN } as unknown as Case
      const child = {
        id: 'c',
        namespaceId: 'ns',
        title: 'Child',
        parentCaseId: 'p',
        role: CaseRoleEnum.ADMIN,
      } as unknown as Case
      const other = { id: 'o', namespaceId: 'ns', title: 'Other', role: CaseRoleEnum.ADMIN } as unknown as Case
      const ref = makeComponentRef([parent, child, other], 'c')

      ref.instance['startRename'](adminNode({ id: 'c', name: 'Child' }))
      render(ref)
      expect(host(ref).querySelector('.case-tree-node__name-input')).not.toBeNull()

      ref.setInput('activeCaseId', 'o')
      render(ref)

      expect(ref.instance['isExpanded']('p')).toBe(false)
      expect(ref.instance['editingCaseId']()).toBeNull()
    })
  })

  // The harness renders a real host element, so the template wiring can be asserted directly
  // rather than only through the protected handlers.
  describe('inline rename, rendered', () => {
    const CASE_A = { id: 'a', namespaceId: 'ns', title: 'Old name', role: CaseRoleEnum.ADMIN } as unknown as Case

    it('shows a rename action only when the caller may rename', () => {
      const admin = makeComponentRef([CASE_A])
      expect(host(admin).querySelector('[title="Rename case"]')).not.toBeNull()

      const member = makeComponentRef([{ ...CASE_A, role: CaseRoleEnum.MEMBER } as unknown as Case])
      expect(host(member).querySelector('[title="Rename case"]')).toBeNull()
    })

    it('swaps the title button for an input seeded with the current name when the action is clicked', () => {
      const ref = makeComponentRef([CASE_A])

      host(ref).querySelector<HTMLButtonElement>('[title="Rename case"]')!.click()
      render(ref)

      const input = host(ref).querySelector<HTMLInputElement>('.case-tree-node__name-input')
      expect(input).not.toBeNull()
      expect(input!.value).toBe('Old name')
      expect(host(ref).querySelector('.case-tree-node__select')).toBeNull()
    })

    it('commits through the template wiring on blur', () => {
      const ref = makeComponentRef([CASE_A])
      const emitted: Array<{ id: string; title: string }> = []
      ref.instance.renameRequested.subscribe((e) => emitted.push(e))

      host(ref).querySelector<HTMLButtonElement>('[title="Rename case"]')!.click()
      render(ref)
      const input = host(ref).querySelector<HTMLInputElement>('.case-tree-node__name-input')!
      input.value = 'New name'
      input.dispatchEvent(new Event('input'))
      input.dispatchEvent(new Event('blur'))

      expect(emitted).toEqual([{ id: 'a', title: 'New name' }])
    })

    it('renders the validation message as an alert tied to the input', () => {
      const ref = makeComponentRef([CASE_A])

      host(ref).querySelector<HTMLButtonElement>('[title="Rename case"]')!.click()
      render(ref)
      const input = host(ref).querySelector<HTMLInputElement>('.case-tree-node__name-input')!
      input.value = '  '
      input.dispatchEvent(new Event('input'))
      input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter' }))
      render(ref)

      const error = host(ref).querySelector('.case-tree-node__rename-error')
      expect(error?.getAttribute('role')).toBe('alert')
      expect(error?.textContent).toContain('cannot be empty')
      expect(input.getAttribute('aria-invalid')).toBe('true')
      expect(input.getAttribute('aria-describedby')).toBe(error?.id)
    })

    it('renders one row per case while a search is active, so one editor opens', () => {
      // The filtered list already contains every matching descendant, so the row template must
      // not also recurse into children: a second copy of the same case would give the singular
      // renameInput query the wrong element and duplicate the error node's DOM id.
      const parent = { id: 'p', namespaceId: 'ns', title: 'Alpha parent', role: CaseRoleEnum.ADMIN } as unknown as Case
      const child = {
        id: 'c',
        namespaceId: 'ns',
        title: 'Alpha child',
        parentCaseId: 'p',
        role: CaseRoleEnum.ADMIN,
      } as unknown as Case
      const ref = makeComponentRef([parent, child], 'c')
      ref.setInput('filterQuery', 'alpha')
      render(ref)

      expect(host(ref).querySelectorAll('.case-tree-node__row')).toHaveLength(2)

      host(ref).querySelectorAll<HTMLButtonElement>('[title="Rename case"]')[1].click()
      render(ref)

      expect(host(ref).querySelectorAll('.case-tree-node__name-input')).toHaveLength(1)
    })
  })

  // Focus only behaves on a connected element, hence the host being appended to the document,
  // and the editor focuses through a setTimeout, hence fakeAsync + flush.
  describe('inline rename, focus', () => {
    const CASE_A = { id: 'a', namespaceId: 'ns', title: 'Old name', role: CaseRoleEnum.ADMIN } as unknown as Case

    function openEditor(ref: ComponentRef<CaseDrawerComponent>): HTMLInputElement {
      host(ref).querySelector<HTMLButtonElement>('[title="Rename case"]')!.click()
      render(ref)
      flush()
      return host(ref).querySelector<HTMLInputElement>('.case-tree-node__name-input')!
    }

    it('focuses the editor and pre-selects the current name', fakeAsync(() => {
      const ref = makeComponentRef([CASE_A])

      const input = openEditor(ref)

      expect(document.activeElement).toBe(input)
      expect(input.selectionStart).toBe(0)
      expect(input.selectionEnd).toBe('Old name'.length)
    }))

    it('pre-selects again on a later open, so the reset is not sticky', fakeAsync(() => {
      const ref = makeComponentRef([CASE_A])
      const first = openEditor(ref)
      first.value = 'Half typed'
      first.dispatchEvent(new Event('input'))
      first.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
      render(ref)
      flush()

      const second = openEditor(ref)

      expect(second.value).toBe('Old name')
      expect(second.selectionEnd).toBe('Old name'.length)
    }))

    it('does not commit on a blur that leaves the input focused (window deactivation)', fakeAsync(() => {
      const ref = makeComponentRef([CASE_A])
      const emitted: Array<{ id: string; title: string }> = []
      ref.instance.renameRequested.subscribe((e) => emitted.push(e))
      const input = openEditor(ref)
      input.value = 'Half typed'
      input.dispatchEvent(new Event('input'))

      // Alt-tab: the browser fires blur but leaves the input as document.activeElement.
      expect(document.activeElement).toBe(input)
      input.dispatchEvent(new Event('blur'))
      render(ref)

      expect(emitted).toEqual([])
      expect(ref.instance['editingCaseId']()).toBe('a')
    }))
  })
})
