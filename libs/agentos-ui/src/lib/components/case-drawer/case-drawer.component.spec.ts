import { ApplicationRef, ComponentRef, createComponent, EnvironmentInjector } from '@angular/core'
import { fakeAsync, flush, TestBed } from '@angular/core/testing'
import { Case, CaseRoleEnum } from '@whoz-oss/agentos-api-client'
import {
  awaitedStatus,
  CaseDrawerComponent,
  CaseRowAction,
  caseHeat,
  caseMatchesQuery,
  caseRowActions,
  caseRowLead,
  caseRowMeta,
  CaseTreeItem,
  compactGlyphStatus,
  HOT_WINDOW_MS,
  rowGlyphStatus,
  showsActivity,
} from './case-drawer.component'
import { WorkspaceView } from '../../services/case-workspace.service'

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

/** Row of the case showing [name], among the rendered rows. */
function rowByName(ref: ComponentRef<CaseDrawerComponent>, name: string): HTMLElement {
  return Array.from(host(ref).querySelectorAll<HTMLElement>('.case-tree-node__row')).find(
    (row) => row.querySelector('.case-tree-node__name')?.textContent?.trim() === name
  )!
}

/**
 * Rename as the kebab menu drives it: the entry is picked, then the menu closes (and gives the focus back to its
 * trigger) before the editor opens.
 */
function pickRename(ref: ComponentRef<CaseDrawerComponent>, node: CaseTreeItem): void {
  ref.instance['onMenuAction'](node, 'rename')
  ref.instance['onMenuClosed']()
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

  it('offers sub-case creation only for writable root cases, from the menu, and emits the parent without selecting it', () => {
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

    const nodes = ref.instance['rootItems']()
    const root = nodes.find((n) => n.id === 'root')!
    const keysOf = (node: CaseTreeItem) => ref.instance['menuItemsFor'](node).map((i) => i.key)
    expect(keysOf(root)).toContain('subCase')
    expect(keysOf(nodes.find((n) => n.id === 'member')!)).not.toContain('subCase')
    expect(keysOf(root.children[0])).not.toContain('subCase')
    expect(keysOf(nodes.find((n) => n.id === 'orphan')!)).not.toContain('subCase')
    // The row no longer carries an inline sub-case button.
    expect(host(ref).querySelector('button[title="Create sub-case"]')).toBeNull()

    ref.instance['onMenuAction'](root, 'subCase')
    ref.instance['onMenuAction'](nodes.find((n) => n.id === 'member')!, 'subCase')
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

  describe('ungrouped list (a project node of the sidebar)', () => {
    const today = new Date().toISOString()
    const cases = [
      { id: 'fav', namespaceId: 'ns', favorite: true, modified: '2026-01-01T00:00:00Z' } as unknown as Case,
      { id: 'recent', namespaceId: 'ns', favorite: false, modified: today } as unknown as Case,
      { id: 'older', namespaceId: 'ns', favorite: false, modified: '2026-02-01T00:00:00Z' } as unknown as Case,
    ]

    it('gives no group label and no Favorites promotion: the plain tree, newest first', () => {
      const ref = makeComponentRef(cases)
      ref.setInput('grouped', false)
      ref.changeDetectorRef.detectChanges()

      const roots = ref.instance['rootItems']()

      expect(roots.map((item) => item.id)).toEqual(['recent', 'older', 'fav'])
      expect(roots.every((item) => !item.groupKey && !item.groupLabel)).toBe(true)
      expect(host(ref).querySelector('.case-drawer-list__group-label')).toBeNull()
    })

    it('still shows a starred case as starred', () => {
      const ref = makeComponentRef(cases)
      ref.setInput('grouped', false)
      ref.changeDetectorRef.detectChanges()

      expect(ref.instance['rootItems']().find((item) => item.id === 'fav')?.favorite).toBe(true)
    })

    it('is grouped by default, as before', () => {
      const ref = makeComponentRef(cases)

      expect(ref.instance['rootItems']()[0].groupKey).toBe('favorites')
    })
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

  it('builds the menu items of a row from what the caller may do', () => {
    const component = makeComponent()

    const admin = component['menuItemsFor'](adminNode())
    expect(admin.map((i) => i.key)).toEqual(['subCase', 'rename', 'copyId', 'stop'])
    expect(admin.map((i) => i.label)).toEqual(['Create sub-case', 'Rename', 'Copy case ID', 'Stop case'])
    expect(admin.find((i) => i.key === 'stop')?.variant).toBe('danger')
    // Delete is a bar button on desktop, and the star is never a menu entry.
    expect(admin.map((i) => i.key)).not.toContain('delete')
    expect(admin.map((i) => i.key)).not.toContain('star')

    // A member may neither rename, nor stop, nor delete: Copy case ID stays, and the sub-case right comes from the node.
    expect(component['menuItemsFor'](memberNode({ canCreateSubCase: false })).map((i) => i.key)).toEqual(['copyId'])
    expect(component['menuItemsFor'](memberNode()).map((i) => i.key)).toEqual(['subCase', 'copyId'])
  })

  it('dispatches menu actions: sub-case, rename (deferred), stop and delete (confirmed first)', () => {
    const component = makeComponent()
    const stars: Array<{ id: string; starred: boolean }> = []
    const deletes: string[] = []
    const kills: string[] = []
    const subCases: string[] = []
    component.starToggled.subscribe((e) => stars.push(e))
    component.deleteRequested.subscribe((id) => deletes.push(id))
    component.killRequested.subscribe((id) => kills.push(id))
    component.subCaseCreateRequested.subscribe((id) => subCases.push(id))
    const node = adminNode({ id: 'case-1', name: 'case-1' })

    component['onMenuAction'](node, 'subCase')
    component['onMenuAction'](node, 'stop')
    component['onMenuAction'](node, 'delete')
    component['onMenuAction'](node, 'star')
    component['onMenuAction'](node, 'unknown')

    // Stop and delete only open their inline confirmation: nothing is emitted yet.
    expect(subCases).toEqual(['case-1'])
    expect(stars).toEqual([])
    expect(deletes).toEqual([])
    expect(kills).toEqual([])
    expect(component['expandedConfirmingDeleteId']()).toBe('case-1')
  })

  it('opens one confirmation at a time on a row', () => {
    const component = makeComponent()

    component['askKill']('a')
    expect(component['expandedConfirmingKillId']()).toBe('a')
    expect(component['isConfirming']('a')).toBe(true)
    expect(component['isConfirming']('b')).toBe(false)

    component['askDelete']('a')
    expect(component['expandedConfirmingKillId']()).toBeNull()
    expect(component['expandedConfirmingDeleteId']()).toBe('a')

    component['askKill']('a')
    expect(component['expandedConfirmingDeleteId']()).toBeNull()
    expect(component['expandedConfirmingKillId']()).toBe('a')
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

    it('offers no rename, delete, stop or sub-case on a case with no role, only Copy case ID in its kebab', () => {
      const ref = makeComponentRef([NO_ROLE])
      render(ref)

      const root = host(ref)
      expect(root.querySelector('[title="Rename case"]')).toBeNull()
      expect(root.querySelector('[title="Delete case"]')).toBeNull()
      expect(root.querySelector('[title^="Stop case"]')).toBeNull()
      expect(root.querySelector('[title="Create sub-case"]')).toBeNull()
      // The menu holds Copy case ID and nothing else.
      expect(root.querySelectorAll('ds-kebab-menu')).toHaveLength(1)
      const node = ref.instance['rootItems']()[0]
      expect(ref.instance['menuItemsFor'](node).map((i) => i.key)).toEqual(['copyId'])
    })

    it('still lets the caller open such a case', () => {
      const ref = makeComponentRef([NO_ROLE])
      const selected: string[] = []
      ref.instance.caseSelected.subscribe((id) => selected.push(id))
      render(ref)

      host(ref).querySelector<HTMLButtonElement>('.case-tree-node__select')!.click()

      expect(selected).toEqual(['n'])
    })

    it('has no star menu entry, and offers no star for a case with no role', () => {
      const component = makeComponent()
      const stars: Array<{ id: string; starred: boolean }> = []
      component.starToggled.subscribe((e) => stars.push(e))

      component['onMenuAction'](adminNode({ canStar: false }), 'star')

      expect(stars).toEqual([])
      expect(component['menuItemsFor'](adminNode({ canStar: false })).map((i) => i.key)).not.toContain('star')
      expect(caseRowActions(adminNode({ canStar: false }), false).bar).not.toContain('star')
    })
  })

  // What a row offers is one pure rule, so that the template and these tests read the same thing.
  describe('caseRowActions', () => {
    const STATUSES = ['IDLE', 'PENDING', 'RUNNING', 'KILLED', 'ERROR']
    const without = (actions: CaseRowAction[], removed: CaseRowAction) => actions.filter((a) => a !== removed)

    it.each(STATUSES)('offers the same desktop actions on a %s admin case, Stop apart', (status) => {
      const { bar, menu } = caseRowActions(adminNode({ status }), false)

      expect(without(bar, 'stop')).toEqual(['star', 'delete'])
      expect(without(menu, 'stop')).toEqual(['subCase', 'rename', 'copyId'])
    })

    it.each([
      ['IDLE', { bar: false, menu: true }],
      ['PENDING', { bar: false, menu: true }],
      ['RUNNING', { bar: true, menu: false }],
      ['KILLED', { bar: false, menu: false }],
      ['ERROR', { bar: false, menu: false }],
    ])('puts Stop of a %s case where the status says on desktop', (status, where) => {
      const { bar, menu } = caseRowActions(adminNode({ status }), false)

      expect(bar.includes('stop')).toBe(where.bar)
      expect(menu.includes('stop')).toBe(where.menu)
    })

    it.each(STATUSES)('puts every available action in the menu on mobile for a %s case', (status) => {
      const { bar, menu } = caseRowActions(adminNode({ status }), true)
      const ended = status === 'KILLED' || status === 'ERROR'

      expect(bar).toEqual([])
      expect(menu).toEqual(
        ended
          ? ['subCase', 'star', 'rename', 'copyId', 'delete']
          : ['subCase', 'star', 'rename', 'copyId', 'stop', 'delete']
      )
    })

    it('offers a member the star, the sub-case entry and Copy case ID only', () => {
      expect(caseRowActions(memberNode(), false)).toEqual({ bar: ['star'], menu: ['subCase', 'copyId'] })
      expect(caseRowActions(memberNode({ status: 'RUNNING' }), false)).toEqual({
        bar: ['star'],
        menu: ['subCase', 'copyId'],
      })
    })

    it.each(STATUSES)(
      'offers Copy case ID on a %s case, desktop and mobile, for every combination of rights',
      (status) => {
        for (const canStar of [true, false])
          for (const canDelete of [true, false])
            for (const canRename of [true, false])
              for (const canCreateSubCase of [true, false])
                for (const mobile of [true, false]) {
                  const { menu } = caseRowActions(
                    adminNode({ status, canStar, canDelete, canRename, canCreateSubCase }),
                    mobile
                  )
                  expect(menu).toContain('copyId')
                }
      }
    )

    it('puts Copy case ID after Rename and before Stop, on desktop and on mobile', () => {
      const desktop = caseRowActions(adminNode({ status: 'IDLE' }), false).menu
      const mobile = caseRowActions(adminNode({ status: 'IDLE' }), true).menu

      expect(desktop.indexOf('copyId')).toBe(desktop.indexOf('rename') + 1)
      expect(desktop.indexOf('copyId')).toBeLessThan(desktop.indexOf('stop'))
      expect(mobile.indexOf('copyId')).toBe(mobile.indexOf('rename') + 1)
      expect(mobile.indexOf('copyId')).toBeLessThan(mobile.indexOf('stop'))
    })

    it('offers only Copy case ID on a case with no role, whatever the mode', () => {
      const noRole = adminNode({
        canStar: false,
        canDelete: false,
        canRename: false,
        canCreateSubCase: false,
        status: 'RUNNING',
      })

      expect(caseRowActions(noRole, false)).toEqual({ bar: [], menu: ['copyId'] })
      expect(caseRowActions(noRole, true)).toEqual({ bar: [], menu: ['copyId'] })
    })
  })

  describe('Move to… (#2121)', () => {
    const root = (overrides: Partial<CaseTreeItem> = {}) => adminNode({ isRoot: true, ...overrides })

    it('is offered on a root case to a caller who can move cases, after Rename and before Copy case ID', () => {
      const desktop = caseRowActions(root(), false, true).menu
      const mobile = caseRowActions(root(), true, true).menu

      expect(desktop).toContain('move')
      expect(desktop.indexOf('move')).toBe(desktop.indexOf('rename') + 1)
      expect(desktop.indexOf('copyId')).toBe(desktop.indexOf('move') + 1)
      expect(mobile.indexOf('move')).toBe(mobile.indexOf('rename') + 1)
      expect(mobile.indexOf('copyId')).toBe(mobile.indexOf('move') + 1)
    })

    it('is not offered to a caller who cannot move cases, which is the default', () => {
      expect(caseRowActions(root(), false).menu).not.toContain('move')
      expect(caseRowActions(root(), false, false).menu).not.toContain('move')
      expect(caseRowActions(root(), true, false).menu).not.toContain('move')
    })

    it('is not offered on a sub-case: its root is what moves', () => {
      expect(caseRowActions(adminNode({ isRoot: false }), false, true).menu).not.toContain('move')
      expect(caseRowActions(adminNode(), false, true).menu).not.toContain('move')
    })

    it('is offered whatever the rights on the case itself: a namespace admin moves any case', () => {
      const noRole = root({ canStar: false, canDelete: false, canRename: false, canCreateSubCase: false })

      expect(caseRowActions(noRole, false, true).menu).toEqual(['move', 'copyId'])
    })

    it('marks a root case and not its sub-case in the tree', () => {
      const ref = makeComponentRef([
        { id: 'r', namespaceId: 'ns', title: 'Root', role: CaseRoleEnum.ADMIN } as unknown as Case,
        { id: 'c', namespaceId: 'ns', title: 'Child', parentCaseId: 'r', role: CaseRoleEnum.ADMIN } as unknown as Case,
      ])
      const roots = ref.instance['rootItems']() as CaseTreeItem[]
      const flat = roots.flatMap((item) => [item, ...item.children])

      expect(flat.find((item) => item.id === 'r')?.isRoot).toBe(true)
      expect(flat.find((item) => item.id === 'c')?.isRoot).toBe(false)
    })

    it('asks the host to open the dialog from the menu, for a root case only and only when allowed', () => {
      const ref = makeComponentRef()
      const asked: string[] = []
      ref.instance.moveRequested.subscribe((id) => asked.push(id))

      ref.instance['onMenuAction'](root({ id: 'r' }), 'move')
      expect(asked).toEqual([])

      ref.setInput('canMoveCases', true)
      ref.changeDetectorRef.detectChanges()
      ref.instance['onMenuAction'](root({ id: 'r' }), 'move')
      ref.instance['onMenuAction'](adminNode({ id: 'c', isRoot: false }), 'move')

      expect(asked).toEqual(['r'])
    })
  })

  describe('row actions, rendered', () => {
    const IDLE = {
      id: 'i',
      namespaceId: 'ns',
      title: 'Idle one',
      status: 'IDLE',
      role: CaseRoleEnum.ADMIN,
    } as unknown as Case
    const RUNNING = {
      id: 'r',
      namespaceId: 'ns',
      title: 'Running one',
      status: 'RUNNING',
      role: CaseRoleEnum.ADMIN,
    } as unknown as Case

    it('gives a running and an idle case the same bar: star, delete and a kebab, plus Stop when running', () => {
      const ref = makeComponentRef([IDLE, RUNNING])
      render(ref)

      for (const name of ['Idle one', 'Running one']) {
        const row = rowByName(ref, name)
        expect(row.querySelector('[title="Add to favorites"]')).not.toBeNull()
        expect(row.querySelector('[title="Delete case"]')).not.toBeNull()
        expect(row.querySelector(`button[title="Actions for ${name}"]`)).not.toBeNull()
        // Rename and sub-case moved into the menu.
        expect(row.querySelector('[title="Rename case"]')).toBeNull()
        expect(row.querySelector('[title="Create sub-case"]')).toBeNull()
      }
      expect(rowByName(ref, 'Running one').querySelector('[title^="Stop case"]')).not.toBeNull()
      expect(rowByName(ref, 'Idle one').querySelector('[title^="Stop case"]')).toBeNull()
    })

    it('lists sub-case, rename, copy case ID and stop in the menu of an idle case, once opened', () => {
      const ref = makeComponentRef([IDLE])
      render(ref)

      rowByName(ref, 'Idle one').querySelector<HTMLButtonElement>('ds-kebab-menu button')!.click()
      render(ref)

      const tracks = Array.from(document.querySelectorAll('.mat-mdc-menu-panel [data-track]')).map((el) =>
        el.getAttribute('data-track')
      )
      expect(tracks).toEqual(['CaseDrawer-subCase', 'CaseDrawer-rename', 'CaseDrawer-copyId', 'CaseDrawer-stop'])
    })

    it('leaves Stop out of the menu of a running case, where it is a bar button', () => {
      const component = makeComponent([RUNNING])
      const node = component['rootItems']()[0]

      expect(component['menuItemsFor'](node).map((i) => i.key)).toEqual(['subCase', 'rename', 'copyId'])
    })

    it('confirms a delete picked in the menu before emitting it', () => {
      const ref = makeComponentRef([IDLE])
      const deleted: string[] = []
      ref.instance.deleteRequested.subscribe((id) => deleted.push(id))
      render(ref)
      const node = ref.instance['rootItems']()[0]

      ref.instance['onMenuAction'](node, 'delete')
      render(ref)

      const row = rowByName(ref, 'Idle one')
      expect(deleted).toEqual([])
      expect(row.classList).toContain('case-tree-node__row--confirming')
      row.querySelector<HTMLButtonElement>('[title="Confirm delete"]')!.click()
      render(ref)
      expect(deleted).toEqual(['i'])
      expect(rowByName(ref, 'Idle one').classList).not.toContain('case-tree-node__row--confirming')
    })

    it('confirms a stop picked in the menu before emitting it, and a delete asked after replaces it', () => {
      const ref = makeComponentRef([IDLE])
      const killed: string[] = []
      ref.instance.killRequested.subscribe((id) => killed.push(id))
      render(ref)
      const node = ref.instance['rootItems']()[0]

      ref.instance['onMenuAction'](node, 'stop')
      render(ref)
      expect(killed).toEqual([])
      expect(rowByName(ref, 'Idle one').classList).toContain('case-tree-node__row--confirming')

      ref.instance['onMenuAction'](node, 'delete')
      render(ref)
      expect(rowByName(ref, 'Idle one').querySelector('[title="Confirm stop"]')).toBeNull()
      expect(rowByName(ref, 'Idle one').querySelector('[title="Confirm delete"]')).not.toBeNull()

      ref.instance['onMenuAction'](node, 'stop')
      render(ref)
      rowByName(ref, 'Idle one').querySelector<HTMLButtonElement>('[title="Confirm stop"]')!.click()
      expect(killed).toEqual(['i'])
    })

    it('opens the stop and delete confirmations from the bar buttons too', () => {
      const ref = makeComponentRef([RUNNING])
      render(ref)

      rowByName(ref, 'Running one').querySelector<HTMLButtonElement>('[title^="Stop case"]')!.click()
      render(ref)
      expect(rowByName(ref, 'Running one').querySelector('[title="Confirm stop"]')).not.toBeNull()

      rowByName(ref, 'Running one').querySelector<HTMLButtonElement>('[title="Cancel"]')!.click()
      render(ref)
      rowByName(ref, 'Running one').querySelector<HTMLButtonElement>('[title="Delete case"]')!.click()
      render(ref)
      expect(rowByName(ref, 'Running one').querySelector('[title="Confirm delete"]')).not.toBeNull()
    })

    describe('mobile', () => {
      it('marks the host and keeps one kebab trigger on a row, running or not', () => {
        const ref = makeComponentRef([IDLE, RUNNING])
        ref.setInput('mobile', true)
        render(ref)

        expect(host(ref).classList).toContain('case-drawer--mobile')
        for (const name of ['Idle one', 'Running one']) {
          const row = rowByName(ref, name)
          expect(row.querySelector('[title="Add to favorites"]')).toBeNull()
          expect(row.querySelector(`button[title="Actions for ${name}"]`)).not.toBeNull()
          expect(row.querySelector('[title="Delete case"]')).toBeNull()
          expect(row.querySelector('[title^="Stop case"]')).toBeNull()
        }
      })

      it('puts sub-case, star, rename, copy case ID, stop and delete in the menu', () => {
        const ref = makeComponentRef([RUNNING])
        ref.setInput('mobile', true)
        render(ref)
        const node = ref.instance['rootItems']()[0]

        expect(ref.instance['menuItemsFor'](node).map((i) => i.key)).toEqual([
          'subCase',
          'star',
          'rename',
          'copyId',
          'sep',
          'stop',
          'delete',
        ])
      })

      it('is off by default', () => {
        const ref = makeComponentRef([IDLE])

        expect(ref.instance.mobile()).toBe(false)
        expect(host(ref).classList).not.toContain('case-drawer--mobile')
      })
    })
  })

  describe('Copy case ID', () => {
    const ID = '0b6f3f5e-3c1a-4a43-9a6e-7d0c5b1f2a11'
    let writeText: jest.Mock

    beforeEach(() => {
      writeText = jest.fn().mockResolvedValue(undefined)
      Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })
    })

    afterEach(() => jest.useRealTimers())

    it('copies the reference of the case, whatever the rights of the caller', async () => {
      const component = makeComponent()

      component['onMenuAction'](memberNode({ id: ID }), 'copyId')
      await Promise.resolve()

      expect(writeText).toHaveBeenCalledWith(`agentos://case/${ID}`)
    })

    it('announces the copy to assistive technologies, then clears the announcement', async () => {
      jest.useFakeTimers()
      const ref = makeComponentRef()

      ref.instance['onMenuAction'](adminNode({ id: ID }), 'copyId')
      for (let i = 0; i < 10; i++) await Promise.resolve()
      render(ref)

      const live = host(ref).querySelector('[aria-live="polite"]')
      expect(live?.textContent?.trim()).toBe('Case ID copied')

      jest.advanceTimersByTime(2000)
      render(ref)
      expect(live?.textContent?.trim()).toBe('')
    })

    it('says so when the copy failed', async () => {
      writeText.mockRejectedValue(new Error('denied'))
      const component = makeComponent()
      // The legacy fallback has nothing to copy with either in this environment.
      document.execCommand = jest.fn().mockReturnValue(false)

      component['onMenuAction'](adminNode({ id: ID }), 'copyId')
      await new Promise((resolve) => setTimeout(resolve))

      expect(component['copyAnnouncement']()).toBe('Copy failed')
    })
  })

  describe('search by reference', () => {
    const ID = '0b6f3f5e-3c1a-4a43-9a6e-7d0c5b1f2a11'
    const OTHER = '9c1d2e3f-4a5b-4c6d-8e7f-a1b2c3d4e5f6'

    it('finds a case from its pasted reference, like the bare id does', () => {
      const item = { id: ID, name: 'Billing', summary: null }

      expect(caseMatchesQuery(item, `agentos://case/${ID}`.toLowerCase())).toBe(true)
      expect(caseMatchesQuery(item, ID)).toBe(true)
      expect(caseMatchesQuery({ id: OTHER, name: 'Other' }, `agentos://case/${ID}`)).toBe(false)
    })

    it('matches the reference on the id only, not on a title that happens to contain it', () => {
      expect(caseMatchesQuery({ id: OTHER, name: `agentos://case/${ID}` }, `agentos://case/${ID}`)).toBe(false)
    })

    it('keeps the plain behaviour for any other query', () => {
      expect(caseMatchesQuery({ id: ID, name: 'Billing migration' }, 'billing')).toBe(true)
      expect(caseMatchesQuery({ id: ID, name: 'Billing migration' }, 'zzz')).toBe(false)
    })

    it('filters the list by a reference given to the search', () => {
      const ref = makeComponentRef([
        { id: ID, namespaceId: 'ns', title: 'Billing' } as Case,
        { id: OTHER, namespaceId: 'ns', title: 'Holidays' } as Case,
      ])

      ref.setInput('filterQuery', `agentos://case/${ID}`)

      expect(ref.instance['flatFilteredItems']().map((i) => i.id)).toEqual([ID])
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

    it('shows an expanded parent its own status and the running leaf its spinner, one glyph at most per row', () => {
      const ref = makeComponentRef(family())
      ref.instance['toggleExpand'](new Event('click'), 'R')
      ref.instance['toggleExpand'](new Event('click'), 'C')
      render(ref)

      // R and C are IDLE themselves: expanded, they show their own status, so no glyph and no column.
      for (const id of ['R', 'C']) {
        expect(rowOf(ref, id).querySelector('.case-tree-node__glyph')).toBeNull()
        expect(rowOf(ref, id).querySelectorAll('agentos-case-status-glyph')).toHaveLength(0)
      }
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

    describe('row status', () => {
      const glyphsOf = (row: HTMLElement) => row.querySelectorAll('agentos-case-status-glyph')
      const selectOf = (row: HTMLElement) => row.querySelector('.case-tree-node__select')!

      it('renders a glyph only on non-idle rows, before the title and inside its button, and no status label', () => {
        const ref = makeComponentRef(family())
        ref.instance['toggleExpand'](new Event('click'), 'R')
        ref.instance['toggleExpand'](new Event('click'), 'C')
        render(ref)

        const rows = Array.from(host(ref).querySelectorAll<HTMLElement>('.case-tree-node__row'))
        expect(rows.length).toBeGreaterThan(0)
        for (const row of rows) expect(row.querySelector('.case-tree-node__glyph-slot')).toBeNull()
        // Every case is idle but G, and the expanded parents show their own status.
        expect(host(ref).querySelectorAll('.case-tree-node__glyph')).toHaveLength(1)
        expect(host(ref).querySelectorAll('agentos-case-status-glyph')).toHaveLength(1)
        expect(glyphsOf(rowOf(ref, 'G'))).toHaveLength(1)
        expect(host(ref).querySelector('.case-tree-node__status-label')).toBeNull()

        const row = rowOf(ref, 'G')
        const select = selectOf(row)
        const marker = select.querySelector('.case-tree-node__glyph')!
        const name = select.querySelector('.case-tree-node__name')!
        // In the title button (a click on it opens the case), and before the name.
        expect(marker).not.toBeNull()
        expect(marker.compareDocumentPosition(name) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
        expect(Array.from(row.children).some((child) => child.classList.contains('case-tree-node__glyph'))).toBe(false)
      })

      it('keeps the git badge, then the actions, after the title button, the glyph being before the title', () => {
        const ref = makeComponentRef([mk('Run', 'RUNNING')])
        ref.setInput('workspaces', { Run: { equipped: true } as WorkspaceView })
        render(ref)

        const row = rowOf(ref, 'Run')
        const children = Array.from(row.children)
        const indexOf = (cls: string) => children.findIndex((el) => el.classList.contains(cls))
        expect(indexOf('case-tree-node__select')).toBeGreaterThanOrEqual(0)
        expect(indexOf('case-tree-node__statuses')).toBeGreaterThan(indexOf('case-tree-node__select'))
        expect(indexOf('case-tree-node__actions')).toBeGreaterThan(indexOf('case-tree-node__statuses'))
        expect(selectOf(row).querySelector('.case-tree-node__glyph')).not.toBeNull()
      })

      it('holds exactly one status glyph in an aria-hidden wrapper', () => {
        const ref = makeComponentRef([mk('Run', 'RUNNING')])
        render(ref)

        const wrapper = rowOf(ref, 'Run').querySelector('.case-tree-node__glyph')!
        expect(wrapper.getAttribute('aria-hidden')).toBe('true')
        expect(wrapper.querySelectorAll('agentos-case-status-glyph')).toHaveLength(1)
      })

      it('draws no glyph on an idle leaf, and reserves no column', () => {
        const ref = makeComponentRef([mk('Idle', 'IDLE')])
        render(ref)

        const row = rowOf(ref, 'Idle')
        expect(row.querySelector('.case-tree-node__glyph')).toBeNull()
        expect(glyphsOf(row)).toHaveLength(0)
      })

      it('draws no glyph on an idle parent whose children are idle, and reserves no column', () => {
        const ref = makeComponentRef([mk('Q', 'IDLE'), mk('L', 'IDLE', 'Q')])
        render(ref)

        const row = rowOf(ref, 'Q')
        expect(row.querySelector('.case-tree-node__glyph')).toBeNull()
        expect(glyphsOf(row)).toHaveLength(0)
      })

      it('draws the kebab of a desktop row as an inline button', () => {
        const ref = makeComponentRef([mk('Idle', 'IDLE')])
        render(ref)

        const row = rowOf(ref, 'Idle')
        expect(row.querySelector('ds-kebab-menu button.ds-kebab__inline')).not.toBeNull()
        expect(row.querySelector('ds-kebab-menu ds-icon-button')).toBeNull()
      })

      it('shows a collapsed parent the running status of its family, with its chevron', () => {
        const ref = makeComponentRef(family())
        render(ref)

        const row = rowOf(ref, 'R')
        expect(row.querySelector('.case-tree-node__toggle')).not.toBeNull()
        expect(glyphsOf(row)).toHaveLength(1)
        expect(runningGlyphs(row)).toHaveLength(1)
        expect(selectOf(row).querySelector('.sr-only')?.textContent?.trim()).toBe('(running)')
      })

      it('shows an expanded parent its own status, not the one of its family', () => {
        const ref = makeComponentRef([mk('P', 'PENDING'), mk('K', 'RUNNING', 'P')])
        ref.instance['toggleExpand'](new Event('click'), 'P')
        render(ref)

        const row = rowOf(ref, 'P')
        expect(row.querySelector('.case-tree-node__toggle')).not.toBeNull()
        const glyphs = glyphsOf(row)
        expect(glyphs).toHaveLength(1)
        expect(glyphs[0].classList).toContain('is-pending')
        expect(glyphs[0].classList).not.toContain('is-running')
        expect(selectOf(row).querySelector('.sr-only')?.textContent?.trim()).toBe('(pending)')
      })

      it('shows no glyph and no status text on an expanded idle parent of a running child', () => {
        const ref = makeComponentRef([mk('P', 'IDLE'), mk('K', 'RUNNING', 'P')])
        ref.instance['toggleExpand'](new Event('click'), 'P')
        render(ref)

        const row = rowOf(ref, 'P')
        expect(glyphsOf(row)).toHaveLength(0)
        expect(selectOf(row).querySelector('.sr-only')).toBeNull()
        expect(runningGlyphs(rowOf(ref, 'K'))).toHaveLength(1)
      })

      it('treats a parent as collapsed while a search is active, as the list is flat then', () => {
        const ref = makeComponentRef(family())
        ref.instance['toggleExpand'](new Event('click'), 'R')
        ref.setInput('filterQuery', 'R')
        render(ref)

        const row = rowOf(ref, 'R')
        expect(glyphsOf(row)).toHaveLength(1)
        expect(runningGlyphs(row)).toHaveLength(1)
      })

      it('keeps an ERROR or KILLED collapsed parent visible even when a child runs', () => {
        const ref = makeComponentRef([
          mk('E', 'ERROR'),
          mk('EK', 'RUNNING', 'E'),
          mk('X', 'KILLED'),
          mk('XK', 'RUNNING', 'X'),
        ])
        render(ref)

        const error = glyphsOf(rowOf(ref, 'E'))
        expect(rowOf(ref, 'E').querySelector('.case-tree-node__toggle')).not.toBeNull()
        expect(error).toHaveLength(1)
        expect(error[0].classList).toContain('is-error')
        expect(error[0].classList).not.toContain('is-running')
        const killed = glyphsOf(rowOf(ref, 'X'))
        expect(rowOf(ref, 'X').querySelector('.case-tree-node__toggle')).not.toBeNull()
        expect(killed).toHaveLength(1)
        expect(killed[0].classList).toContain('is-killed')
        expect(killed[0].classList).not.toContain('is-running')
      })

      it('gives a parent a chevron and a leaf neither a chevron nor a placeholder', () => {
        const ref = makeComponentRef(family())
        render(ref)
        const parent = rowOf(ref, 'R')
        expect(parent.querySelector('.case-tree-node__toggle')).not.toBeNull()
        expect(parent.classList).not.toContain('case-tree-node__row--leaf')

        ref.instance['toggleExpand'](new Event('click'), 'R')
        ref.instance['toggleExpand'](new Event('click'), 'C')
        render(ref)
        const leaf = rowOf(ref, 'G')
        expect(leaf.querySelector('.case-tree-node__toggle')).toBeNull()
        expect(leaf.querySelector('.case-tree-node__toggle-slot')).toBeNull()
        // No modifier either: the leaf pads like any row, the chevron hangs out of flow
        expect(leaf.classList).not.toContain('case-tree-node__row--leaf')
        expect(host(ref).querySelector('.case-tree-node__row--leaf')).toBeNull()
      })

      it('exposes the status as a text for assistive technologies, except IDLE', () => {
        const ref = makeComponentRef([mk('Run', 'RUNNING'), mk('Idle', 'IDLE')])
        render(ref)

        expect(selectOf(rowOf(ref, 'Run')).querySelector('.sr-only')?.textContent?.trim()).toBe('(running)')
        expect(selectOf(rowOf(ref, 'Idle')).querySelector('.sr-only')).toBeNull()
      })

      it('announces the status of the glyph shown: a collapsed idle parent whose family runs is running', () => {
        const ref = makeComponentRef(family())
        render(ref)

        expect(selectOf(rowOf(ref, 'R')).querySelector('.sr-only')?.textContent?.trim()).toBe('(running)')
      })

      it('renders the statuses area only for a case with a workspace view', () => {
        const ref = makeComponentRef([mk('A', 'IDLE'), mk('B', 'IDLE')])
        ref.setInput('workspaces', { A: { equipped: true } as WorkspaceView })
        render(ref)

        expect(rowOf(ref, 'A').querySelector('.case-tree-node__statuses')).not.toBeNull()
        expect(rowOf(ref, 'B').querySelector('.case-tree-node__statuses')).toBeNull()
      })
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

      it.each([
        // status, hasRunningDescendant, hasChildren, expanded, expected
        ['IDLE', false, false, false, 'IDLE'],
        ['RUNNING', false, false, false, 'RUNNING'],
        ['ERROR', false, false, false, 'ERROR'],
        ['PENDING', false, false, false, 'PENDING'],
        ['IDLE', false, false, true, 'IDLE'],
        ['IDLE', true, true, false, 'RUNNING'],
        ['PENDING', true, true, false, 'RUNNING'],
        ['RUNNING', false, true, false, 'RUNNING'],
        ['ERROR', true, true, false, 'ERROR'],
        ['KILLED', true, true, false, 'KILLED'],
        ['IDLE', false, true, false, 'IDLE'],
        ['PENDING', false, true, false, 'PENDING'],
        ['IDLE', true, true, true, 'IDLE'],
        ['PENDING', true, true, true, 'PENDING'],
        ['ERROR', true, true, true, 'ERROR'],
        ['RUNNING', false, true, true, 'RUNNING'],
      ])(
        'rowGlyphStatus(%s, descendant=%s, hasChildren=%s, expanded=%s) is %s',
        (status, hasRunningDescendant, hasChildren, expanded, expected) => {
          const children = hasChildren ? [adminNode()] : []
          expect(rowGlyphStatus({ status, hasRunningDescendant, children }, expanded)).toBe(expected)
        }
      )

      it.each([
        // status, hasRunningDescendant, hasChildren, expanded, expected lead
        ['IDLE', false, false, false, { toggle: false, status: 'IDLE', glyph: false }],
        ['RUNNING', false, false, false, { toggle: false, status: 'RUNNING', glyph: true }],
        ['IDLE', true, true, false, { toggle: true, status: 'RUNNING', glyph: true }],
        ['IDLE', true, true, true, { toggle: true, status: 'IDLE', glyph: false }],
        ['KILLED', true, true, false, { toggle: true, status: 'KILLED', glyph: true }],
        ['PENDING', true, true, true, { toggle: true, status: 'PENDING', glyph: true }],
      ])(
        'caseRowLead(%s, descendant=%s, hasChildren=%s, expanded=%s) is %j',
        (status, hasRunningDescendant, hasChildren, expanded, expected) => {
          const children = hasChildren ? [adminNode()] : []
          expect(caseRowLead({ status, hasRunningDescendant, children }, expanded)).toEqual(expected)
        }
      )
    })
  })

  describe('unread', () => {
    const mk = (id: string, parentCaseId?: string): Case =>
      ({ id, namespaceId: 'ns', title: id, status: 'IDLE', parentCaseId }) as unknown as Case
    const nameOf = (ref: ComponentRef<CaseDrawerComponent>, id: string): HTMLElement =>
      Array.from(host(ref).querySelectorAll<HTMLElement>('.case-tree-node__name')).find(
        (name) => name.textContent?.trim() === id
      )!

    it('shows the title of an unread case in bold, and only that one, with a text for assistive technologies', () => {
      const ref = makeComponentRef([mk('a'), mk('b')])
      ref.setInput('unreadCaseIds', new Set(['a']))
      render(ref)

      expect(nameOf(ref, 'a').classList).toContain('case-tree-node__name--unread')
      expect(nameOf(ref, 'b').classList).not.toContain('case-tree-node__name--unread')
      expect(nameOf(ref, 'a').closest('.case-tree-node__select')?.textContent).toContain('(unread)')
      expect(nameOf(ref, 'b').closest('.case-tree-node__select')?.textContent).not.toContain('(unread)')
    })

    it('shows nothing in bold by default', () => {
      const ref = makeComponentRef([mk('a')])
      render(ref)

      expect(host(ref).querySelector('.case-tree-node__name--unread')).toBeNull()
    })

    it('follows the ids live: a case read is not bold any more', () => {
      const ref = makeComponentRef([mk('a')])
      ref.setInput('unreadCaseIds', new Set(['a']))
      render(ref)
      expect(nameOf(ref, 'a').classList).toContain('case-tree-node__name--unread')

      ref.setInput('unreadCaseIds', new Set<string>())
      render(ref)

      expect(nameOf(ref, 'a').classList).not.toContain('case-tree-node__name--unread')
    })

    it('flags every ancestor of an unread sub-case, at any depth, and nothing else', () => {
      const ref = makeComponentRef([mk('R'), mk('C', 'R'), mk('G', 'C'), mk('S')])
      ref.setInput('unreadCaseIds', new Set(['G']))
      const nodeOf = (items: CaseTreeItem[], id: string): CaseTreeItem | undefined => {
        for (const entry of items) {
          if (entry.id === id) return entry
          const found = nodeOf(entry.children, id)
          if (found) return found
        }
        return undefined
      }
      const roots = ref.instance['rootItems']()

      expect(nodeOf(roots, 'R')?.hasUnreadDescendant).toBe(true)
      expect(nodeOf(roots, 'C')?.hasUnreadDescendant).toBe(true)
      expect(nodeOf(roots, 'G')?.unread).toBe(true)
      expect(nodeOf(roots, 'G')?.hasUnreadDescendant).toBe(false)
      expect(nodeOf(roots, 'S')?.unread).toBe(false)
      expect(nodeOf(roots, 'S')?.hasUnreadDescendant).toBe(false)
    })

    it('shows a collapsed parent in bold for an unread sub-case, and not once its branch is open', () => {
      const ref = makeComponentRef([mk('R'), mk('K', 'R')])
      ref.setInput('unreadCaseIds', new Set(['K']))
      render(ref)
      expect(nameOf(ref, 'R').classList).toContain('case-tree-node__name--unread')

      ref.instance['toggleExpand'](new Event('click'), 'R')
      render(ref)

      expect(nameOf(ref, 'R').classList).not.toContain('case-tree-node__name--unread')
      expect(nameOf(ref, 'K').classList).toContain('case-tree-node__name--unread')
    })

    it('puts a dot on the badge of an unread case in the compact rail', () => {
      const ref = makeComponentRef([mk('a'), mk('b')])
      ref.setInput('compact', true)
      ref.setInput('unreadCaseIds', new Set(['a']))
      render(ref)
      const badges = Array.from(host(ref).querySelectorAll<HTMLElement>('.case-drawer-compact__badge'))
      const badgeOf = (id: string) => badges.find((badge) => badge.getAttribute('aria-label')?.startsWith(id + ' '))!

      expect(badgeOf('a').classList).toContain('case-drawer-compact__badge--unread')
      expect(badgeOf('b').classList).not.toContain('case-drawer-compact__badge--unread')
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

    it('shows a rename entry in the menu only when the caller may rename', () => {
      const admin = makeComponentRef([CASE_A])
      const adminItem = admin.instance['rootItems']()[0]
      expect(admin.instance['menuItemsFor'](adminItem).map((i) => i.key)).toContain('rename')

      const member = makeComponentRef([{ ...CASE_A, role: CaseRoleEnum.MEMBER } as unknown as Case])
      const memberItem = member.instance['rootItems']()[0]
      expect(member.instance['menuItemsFor'](memberItem).map((i) => i.key)).not.toContain('rename')
    })

    it('does not open the editor when rename is picked, only once the menu has closed', () => {
      const ref = makeComponentRef([CASE_A])
      const node = ref.instance['rootItems']()[0]

      ref.instance['onMenuAction'](node, 'rename')
      expect(ref.instance['editingCaseId']()).toBeNull()

      ref.instance['onMenuClosed']()
      expect(ref.instance['editingCaseId']()).toBe('a')

      // The pending rename is consumed: a later close does not reopen the editor.
      ref.instance['cancelRename']()
      ref.instance['onMenuClosed']()
      expect(ref.instance['editingCaseId']()).toBeNull()
    })

    it('does not rename a case the caller may not rename', () => {
      const ref = makeComponentRef([CASE_A])
      const node = { ...ref.instance['rootItems']()[0], canRename: false }

      pickRename(ref, node)

      expect(ref.instance['editingCaseId']()).toBeNull()
    })

    it('swaps the title button for an input seeded with the current name when rename is picked', () => {
      const ref = makeComponentRef([CASE_A])

      pickRename(ref, ref.instance['rootItems']()[0])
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

      pickRename(ref, ref.instance['rootItems']()[0])
      render(ref)
      const input = host(ref).querySelector<HTMLInputElement>('.case-tree-node__name-input')!
      input.value = 'New name'
      input.dispatchEvent(new Event('input'))
      input.dispatchEvent(new Event('blur'))

      expect(emitted).toEqual([{ id: 'a', title: 'New name' }])
    })

    it('renders the validation message as an alert tied to the input', () => {
      const ref = makeComponentRef([CASE_A])

      pickRename(ref, ref.instance['rootItems']()[0])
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

      const nodeOf = (id: string) => ref.instance['flatFilteredItems']().find((n) => n.id === id)!
      pickRename(ref, nodeOf('c'))
      render(ref)

      expect(host(ref).querySelectorAll('.case-tree-node__name-input')).toHaveLength(1)
    })
  })

  // Focus only behaves on a connected element, hence the host being appended to the document,
  // and the editor focuses through a setTimeout, hence fakeAsync + flush.
  describe('inline rename, focus', () => {
    const CASE_A = { id: 'a', namespaceId: 'ns', title: 'Old name', role: CaseRoleEnum.ADMIN } as unknown as Case

    function openEditor(ref: ComponentRef<CaseDrawerComponent>): HTMLInputElement {
      pickRename(ref, ref.instance['rootItems']()[0])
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

  describe('recency limit', () => {
    // Monday 9 June 2025, noon. The window starts on the previous day of activity: Friday 6 June.
    const NOW = new Date(2025, 5, 9, 12)
    const WINDOW_START = new Date(2025, 5, 6)
    const mk = (id: string, modified: Date, extra: Partial<Case> = {}): Case =>
      ({
        id,
        namespaceId: 'ns',
        title: id,
        status: 'IDLE',
        modified: modified.toISOString(),
        ...extra,
      }) as unknown as Case
    const friday = (id: string): Case => mk(id, new Date(2025, 5, 6, 10))
    const stale = (id: string): Case => mk(id, new Date(2025, 4, 1, 10))

    const names = (ref: ComponentRef<CaseDrawerComponent>): string[] =>
      Array.from(host(ref).querySelectorAll('.case-tree-node__name')).map((n) => n.textContent?.trim() ?? '')
    const more = (ref: ComponentRef<CaseDrawerComponent>): HTMLButtonElement[] =>
      Array.from(host(ref).querySelectorAll<HTMLButtonElement>('.case-drawer-list__more-btn'))
    const limited = (cases: Case[], inputs: Record<string, unknown> = { recencyWindowStart: WINDOW_START }) => {
      const ref = makeComponentRef(cases)
      Object.entries(inputs).forEach(([key, value]) => ref.setInput(key, value))
      render(ref)
      return ref
    }

    beforeEach(() => jest.useFakeTimers().setSystemTime(NOW))
    afterEach(() => jest.useRealTimers())

    it('lists every root without a recency window (menu mode, mobile switcher)', () => {
      const ref = limited([friday('f'), stale('s')], {})

      expect(names(ref).sort()).toEqual(['f', 's'])
      expect(more(ref)).toHaveLength(0)
    })

    it('hides the roots older than the window, and offers to show them with the size of the next batch', () => {
      const ref = limited([friday('f'), stale('s1'), stale('s2')])
      const requested = jest.fn()
      ref.instance.showMoreRequested.subscribe(requested)

      expect(names(ref)).toEqual(['f'])
      expect(more(ref).map((b) => b.textContent?.trim())).toEqual(['Show 2 older cases'])
      more(ref)[0].click()
      expect(requested).toHaveBeenCalledTimes(1)
    })

    it('caps the size of the next batch at ten', () => {
      const ref = limited([friday('f'), ...Array.from({ length: 14 }, (_, i) => stale(`s${i}`))])

      expect(more(ref)[0].textContent?.trim()).toBe('Show 10 older cases')
    })

    it('renders the revealed batches and offers Show less, which asks to fold', () => {
      const ref = limited([friday('f'), stale('s1'), stale('s2')], {
        recencyWindowStart: WINDOW_START,
        revealedBatches: 1,
      })
      const requested = jest.fn()
      ref.instance.showLessRequested.subscribe(requested)

      expect(names(ref).sort()).toEqual(['f', 's1', 's2'])
      expect(more(ref).map((b) => b.textContent?.trim())).toEqual(['Show less'])
      more(ref)[0].click()
      expect(requested).toHaveBeenCalledTimes(1)
    })

    it('shows a dormant section as one line, not as an empty list', () => {
      const ref = limited([stale('s1'), stale('s2')])
      const requested = jest.fn()
      ref.instance.showMoreRequested.subscribe(requested)

      expect(host(ref).querySelectorAll('.case-tree-node')).toHaveLength(0)
      expect(host(ref).querySelector('.case-drawer-list__empty')).toBeNull()
      const line = more(ref)[0].textContent?.replace(/\s+/g, ' ').trim() ?? ''
      expect(line).toMatch(/^2 older cases · last activity .+/)
      more(ref)[0].click()
      expect(requested).toHaveBeenCalledTimes(1)
    })

    it('still says there is no case in a section that has none', () => {
      const ref = limited([])

      expect(host(ref).querySelector('.case-drawer-list__empty')).not.toBeNull()
      expect(more(ref)).toHaveLength(0)
    })

    it('says only that there is no case, without pointing at a button (#2165)', () => {
      const ref = limited([])
      const empty = host(ref).querySelector('.case-drawer-list__empty')

      expect(empty?.textContent?.trim()).toBe('No cases yet.')
      expect(empty?.textContent).not.toContain('button')
    })

    it('lists at least the floor in the active namespace', () => {
      const ref = limited(
        Array.from({ length: 7 }, (_, i) => stale(`s${i}`)),
        {
          recencyWindowStart: WINDOW_START,
          isActiveNamespace: true,
        }
      )

      expect(names(ref)).toHaveLength(5)
      expect(more(ref)[0].textContent?.trim()).toBe('Show 2 older cases')
    })

    it('keeps an old unread case and the open case in view', () => {
      const ref = limited([stale('u'), stale('o'), stale('x')], {
        recencyWindowStart: WINDOW_START,
        unreadCaseIds: new Set(['u']),
        activeCaseId: 'o',
      })

      expect(names(ref).sort()).toEqual(['o', 'u'])
    })

    it('lists the matching hidden roots while searching, and offers no footer', () => {
      const ref = limited([friday('f'), stale('old-one'), stale('old-two')], {
        recencyWindowStart: WINDOW_START,
        filterQuery: 'old-',
      })

      expect(names(ref).sort()).toEqual(['old-one', 'old-two'])
      expect(more(ref)).toHaveLength(0)
    })

    it('says case, not cases, for a single older case', () => {
      const ref = limited([friday('f'), stale('s1')])

      expect(more(ref)[0].textContent?.trim()).toBe('Show 1 older case')
    })

    it('keeps the group labels of the shown rows: Friday reads Previous 7 days on a Monday', () => {
      const ref = limited([friday('f'), stale('s')])
      const labels = Array.from(host(ref).querySelectorAll('.case-drawer-list__group-label')).map((l) =>
        l.textContent?.trim()
      )

      expect(labels).toEqual(['Previous 7 days'])
    })
  })

  describe('group labels', () => {
    // Monday 9 June 2025, noon.
    const NOW = new Date(2025, 5, 9, 12)
    const mk = (id: string, modified: Date, extra: Partial<Case> = {}): Case =>
      ({
        id,
        namespaceId: 'ns',
        title: id,
        status: 'IDLE',
        modified: modified.toISOString(),
        ...extra,
      }) as unknown as Case
    const monday = (id: string): Case => mk(id, new Date(2025, 5, 9, 9))
    const sunday = (id: string): Case => mk(id, new Date(2025, 5, 8, 9))
    const stale = (id: string): Case => mk(id, new Date(2025, 4, 1, 9))
    const labels = (ref: ComponentRef<CaseDrawerComponent>): string[] =>
      Array.from(host(ref).querySelectorAll('.case-drawer-list__group-label')).map((l) => l.textContent?.trim() ?? '')
    const drawn = (cases: Case[]) => {
      const ref = makeComponentRef(cases)
      render(ref)
      return ref
    }

    beforeEach(() => jest.useFakeTimers().setSystemTime(NOW))
    afterEach(() => jest.useRealTimers())

    it('draws no label for a list that only holds today: a lone "Today" says nothing', () => {
      expect(labels(drawn([monday('a'), monday('b')]))).toEqual([])
    })

    it('draws the labels as soon as the list holds several groups', () => {
      expect(labels(drawn([monday('a'), sunday('b'), stale('c')]))).toEqual(['Today', 'Yesterday', 'Older'])
    })

    it('keeps the label of a lone older group: it says the list is stale', () => {
      expect(labels(drawn([stale('c')]))).toEqual(['Older'])
    })

    it('keeps the Favorites label even when it is the only group', () => {
      const favorite = mk('fav', new Date(2025, 5, 9, 9), { favorite: true })

      expect(labels(drawn([favorite]))).toEqual(['Favorites'])
    })

    it('draws no label while a search is active, the list being flat then', () => {
      const ref = makeComponentRef([monday('a'), sunday('b'), stale('c')])
      ref.setInput('filterQuery', 'a')
      render(ref)

      expect(labels(ref)).toEqual([])
    })
  })

  describe('hot cases', () => {
    const NOW = new Date(2025, 5, 9, 12).getTime()
    const minutesAgo = (minutes: number): number => NOW - minutes * 60_000
    const node = (overrides: Partial<CaseTreeItem> = {}) => ({
      status: 'IDLE',
      hasRunningDescendant: false,
      lastActivityMs: minutesAgo(60),
      ...overrides,
    })

    describe('caseHeat', () => {
      it.each(['RUNNING', 'PENDING'])('is live while the case is %s', (status) => {
        expect(caseHeat(node({ status }), NOW)).toBe('live')
      })

      it('is live while a case below it runs, even when it is idle itself', () => {
        expect(caseHeat(node({ hasRunningDescendant: true }), NOW)).toBe('live')
      })

      it('is live over recent: a running case is not merely "just ran"', () => {
        expect(caseHeat(node({ status: 'RUNNING', lastActivityMs: minutesAgo(1) }), NOW)).toBe('live')
      })

      it('is recent for an idle case whose last activity is inside the window', () => {
        expect(caseHeat(node({ lastActivityMs: minutesAgo(2) }), NOW)).toBe('recent')
      })

      it('is still recent exactly at the end of the window, and cold right after', () => {
        expect(caseHeat(node({ lastActivityMs: NOW - HOT_WINDOW_MS }), NOW)).toBe('recent')
        expect(caseHeat(node({ lastActivityMs: NOW - HOT_WINDOW_MS - 1 }), NOW)).toBeNull()
      })

      it('is cold for an old case, and for a case with no readable date', () => {
        expect(caseHeat(node(), NOW)).toBeNull()
        expect(caseHeat(node({ lastActivityMs: undefined }), NOW)).toBeNull()
      })

      it('honours the window it is given', () => {
        expect(caseHeat(node({ lastActivityMs: minutesAgo(20) }), NOW, 30 * 60_000)).toBe('recent')
      })
    })

    describe('caseRowMeta, the word at the right end of a desktop row', () => {
      it('says live for a case that runs, in the accent tone, and for a case below it that runs', () => {
        expect(caseRowMeta(node({ status: 'RUNNING' }), NOW)).toEqual({ text: 'live', tone: 'accent' })
        expect(caseRowMeta(node({ hasRunningDescendant: true }), NOW)).toEqual({ text: 'live', tone: 'accent' })
      })

      it('names the states that need the user, whatever the age', () => {
        expect(caseRowMeta(node({ status: 'ERROR', lastActivityMs: minutesAgo(1) }), NOW)).toEqual({
          text: 'Error',
          tone: 'error',
        })
        expect(caseRowMeta(node({ status: 'PENDING' }), NOW)).toEqual({ text: 'Waiting', tone: 'warn' })
        expect(caseRowMeta(node({ status: 'KILLED' }), NOW)).toEqual({ text: 'Stopped', tone: 'plain' })
      })

      it('gives the age of an idle case, in the accent tone while it has just ran, quiet after', () => {
        expect(caseRowMeta(node({ lastActivityMs: minutesAgo(4) }), NOW)).toEqual({ text: '4m', tone: 'accent' })
        expect(caseRowMeta(node({ lastActivityMs: minutesAgo(60) }), NOW)).toEqual({ text: '1h', tone: 'plain' })
        expect(caseRowMeta(node({ lastActivityMs: NOW - 3 * 86_400_000 }), NOW)).toEqual({ text: '3d', tone: 'plain' })
      })

      it('says nothing for a case with no readable date', () => {
        expect(caseRowMeta(node({ lastActivityMs: undefined }), NOW)).toBeNull()
      })
    })

    describe('rendering', () => {
      const mk = (id: string, minutes: number, extra: Partial<Case> = {}): Case =>
        ({
          id,
          namespaceId: 'ns',
          title: id,
          status: 'IDLE',
          modified: new Date(NOW - minutes * 60_000).toISOString(),
          ...extra,
        }) as unknown as Case

      beforeEach(() => jest.useFakeTimers().setSystemTime(NOW))
      afterEach(() => jest.useRealTimers())

      const rowOf = (ref: ComponentRef<CaseDrawerComponent>, id: string) => rowByName(ref, id)
      const drawn = (cases: Case[], inputs: Record<string, unknown> = {}) => {
        const ref = makeComponentRef(cases)
        Object.entries(inputs).forEach(([key, value]) => ref.setInput(key, value))
        render(ref)
        return ref
      }

      it('marks a running case live, a just-finished one recent, and the others not at all', () => {
        const ref = drawn([mk('run', 1, { status: 'RUNNING' } as Partial<Case>), mk('done', 2), mk('old', 120)])

        expect(rowOf(ref, 'run').classList).toContain('case-tree-node__row--live')
        expect(rowOf(ref, 'done').classList).toContain('case-tree-node__row--recent')
        expect(rowOf(ref, 'done').classList).not.toContain('case-tree-node__row--live')
        expect(rowOf(ref, 'old').classList).not.toContain('case-tree-node__row--live')
        expect(rowOf(ref, 'old').classList).not.toContain('case-tree-node__row--recent')
      })

      it('shows a running sub-case on its collapsed parent', () => {
        const ref = drawn([
          mk('parent', 120),
          mk('child', 1, { parentCaseId: 'parent', status: 'RUNNING' } as Partial<Case>),
        ])

        expect(rowOf(ref, 'parent').classList).toContain('case-tree-node__row--live')
      })

      it('cools a recent row down by itself once the window has passed', () => {
        const ref = drawn([mk('done', 4)])
        expect(rowOf(ref, 'done').classList).toContain('case-tree-node__row--recent')

        jest.advanceTimersByTime(HOT_WINDOW_MS)
        render(ref)

        expect(rowOf(ref, 'done').classList).not.toContain('case-tree-node__row--recent')
      })

      const metaOf = (ref: ComponentRef<CaseDrawerComponent>, id: string) =>
        rowOf(ref, id).querySelector<HTMLElement>('.case-tree-node__meta')

      it('writes the word at the right end of each desktop row: live, its age, or the state that needs the user', () => {
        const ref = drawn([
          mk('run', 1, { status: 'RUNNING' } as Partial<Case>),
          mk('done', 4),
          mk('old', 180),
          mk('wait', 30, { status: 'PENDING' } as Partial<Case>),
          mk('bad', 30, { status: 'ERROR' } as Partial<Case>),
          mk('stop', 30, { status: 'KILLED' } as Partial<Case>),
        ])

        expect(metaOf(ref, 'run')?.textContent?.trim()).toBe('live')
        expect(metaOf(ref, 'done')?.textContent?.trim()).toBe('4m')
        expect(metaOf(ref, 'old')?.textContent?.trim()).toBe('3h')
        expect(metaOf(ref, 'wait')?.textContent?.trim()).toBe('Waiting')
        expect(metaOf(ref, 'bad')?.textContent?.trim()).toBe('Error')
        expect(metaOf(ref, 'stop')?.textContent?.trim()).toBe('Stopped')
      })

      it('colours the word by its tone: accent when live or just ran, quiet when old', () => {
        const ref = drawn([mk('run', 1, { status: 'RUNNING' } as Partial<Case>), mk('done', 4), mk('old', 180)])

        expect(metaOf(ref, 'run')!.classList).toContain('case-tree-node__meta--accent')
        expect(metaOf(ref, 'done')!.classList).toContain('case-tree-node__meta--accent')
        expect(metaOf(ref, 'old')!.classList).not.toContain('case-tree-node__meta--accent')
      })

      it('counts the age on without any other event, since the clock ticks', () => {
        const ref = drawn([mk('done', 4)])
        expect(metaOf(ref, 'done')?.textContent?.trim()).toBe('4m')

        jest.advanceTimersByTime(3 * 60_000)
        render(ref)

        expect(metaOf(ref, 'done')?.textContent?.trim()).toBe('7m')
      })

      it('writes no word on the mobile drawer, which keeps its own rows', () => {
        const ref = drawn([mk('run', 1, { status: 'RUNNING' } as Partial<Case>), mk('done', 4)], { mobile: true })

        expect(metaOf(ref, 'run')).toBeNull()
        expect(metaOf(ref, 'done')).toBeNull()
      })

      it('draws the loader as a marker on desktop, and as the former icon on the mobile drawer', () => {
        const desktop = drawn([mk('run', 1, { status: 'RUNNING' } as Partial<Case>)])
        const mobile = drawn([mk('run', 1, { status: 'RUNNING' } as Partial<Case>)], { mobile: true })

        expect(rowOf(desktop, 'run').querySelector('agentos-case-status-glyph')!.classList).toContain('is-marker')
        expect(rowOf(mobile, 'run').querySelector('agentos-case-status-glyph')!.classList).not.toContain('is-marker')
      })

      it('does not make the title of a running case bold, even when an earlier answer is unread', () => {
        const ref = drawn([mk('run', 1, { status: 'RUNNING' } as Partial<Case>)])
        ref.setInput('unreadCaseIds', new Set(['run']))
        render(ref)

        const name = rowOf(ref, 'run').querySelector('.case-tree-node__name')!
        expect(name.classList).toContain('case-tree-node__name--running')
      })

      it('rings the badge of the compact rail the same way', () => {
        const ref = drawn([mk('run', 1, { status: 'RUNNING' } as Partial<Case>), mk('done', 2), mk('old', 120)], {
          compact: true,
        })
        const badges = Array.from(host(ref).querySelectorAll<HTMLElement>('.case-drawer-compact__badge'))
        const badgeOf = (id: string) => badges.find((badge) => badge.getAttribute('aria-label')?.startsWith(id))!

        expect(badgeOf('run').classList).toContain('case-drawer-compact__badge--live')
        expect(badgeOf('done').classList).toContain('case-drawer-compact__badge--recent')
        expect(badgeOf('old').classList).not.toContain('case-drawer-compact__badge--live')
        expect(badgeOf('old').classList).not.toContain('case-drawer-compact__badge--recent')
      })
    })

    describe('tree lines of the sub-cases', () => {
      const mk = (id: string, parentCaseId?: string): Case =>
        ({ id, namespaceId: 'ns', title: id, status: 'IDLE', parentCaseId }) as unknown as Case

      it('puts the sub-cases of an unfolded parent in one container that carries the lines', () => {
        const ref = makeComponentRef([mk('P'), mk('A', 'P'), mk('B', 'P')])
        ref.instance['toggleExpand'](new Event('click'), 'P')
        render(ref)

        const container = host(ref).querySelector('.case-tree-node__children')
        expect(container).not.toBeNull()
        expect(container!.querySelectorAll(':scope > .case-tree-node')).toHaveLength(2)
      })

      it('draws no container for a folded parent, nor for a case with no sub-case', () => {
        const ref = makeComponentRef([mk('P'), mk('A', 'P'), mk('L')])
        render(ref)

        expect(host(ref).querySelector('.case-tree-node__children')).toBeNull()
      })

      it('marks only a parent row as a branch, so that its tick toward the marker is shorter', () => {
        const ref = makeComponentRef([mk('P'), mk('A', 'P'), mk('L')])
        render(ref)

        expect(rowByName(ref, 'P').classList).toContain('case-tree-node__row--branch')
        expect(rowByName(ref, 'L').classList).not.toContain('case-tree-node__row--branch')
      })

      it('nests a sub-sub-case in the container of its own parent', () => {
        const ref = makeComponentRef([mk('P'), mk('A', 'P'), mk('S', 'A')])
        ref.instance['toggleExpand'](new Event('click'), 'P')
        ref.instance['toggleExpand'](new Event('click'), 'A')
        render(ref)

        expect(host(ref).querySelectorAll('.case-tree-node__children')).toHaveLength(2)
      })
    })

    describe('an agent that waits for the user', () => {
      const mkWaiting = (id: string, status = 'IDLE'): Case =>
        ({
          id,
          namespaceId: 'ns',
          title: id,
          status,
          modified: new Date(NOW - 3_600_000).toISOString(),
        }) as unknown as Case
      const waitingNode = (overrides: Partial<CaseTreeItem> = {}) => ({
        status: 'IDLE',
        waiting: true,
        hasRunningDescendant: false,
        children: [],
        lastActivityMs: NOW - 3_600_000,
        ...overrides,
      })
      const drawnWaiting = (cases: Case[], waiting: string[], unread: string[] = []) => {
        const ref = makeComponentRef(cases)
        ref.setInput('waitingCaseIds', new Set(waiting))
        ref.setInput('unreadCaseIds', new Set(unread))
        render(ref)
        return ref
      }

      beforeEach(() => jest.useFakeTimers().setSystemTime(NOW))
      afterEach(() => jest.useRealTimers())

      describe('awaitedStatus', () => {
        it('turns an idle case that waits for the user into PENDING', () => {
          expect(awaitedStatus(waitingNode())).toBe('PENDING')
        })

        it.each(['RUNNING', 'ERROR', 'KILLED', 'PENDING'])('keeps the own status of a %s case', (status) => {
          expect(awaitedStatus(waitingNode({ status }))).toBe(status)
        })

        it('keeps IDLE when nobody waits', () => {
          expect(awaitedStatus(waitingNode({ waiting: false }))).toBe('IDLE')
        })
      })

      it('says Waiting on the right, in the warning tone, for an idle case that waits', () => {
        expect(caseRowMeta(waitingNode(), NOW)).toEqual({ text: 'Waiting', tone: 'warn' })
      })

      it('lets an error win over a question that is still open', () => {
        expect(caseRowMeta(waitingNode({ status: 'ERROR' }), NOW)).toEqual({ text: 'Error', tone: 'error' })
      })

      it('draws the waiting ring, not the blue dot, on a case that waits and whose answer is also unread', () => {
        const ref = drawnWaiting([mkWaiting('a')], ['a'], ['a'])
        const marker = rowByName(ref, 'a').querySelector('.case-tree-node__marker')!

        expect(marker.querySelector('agentos-case-status-glyph.is-pending')).not.toBeNull()
        expect(marker.querySelector('.case-tree-node__unread-dot')).toBeNull()
      })

      it('writes Waiting on the row and tells assistive technologies, as for a held-back case', () => {
        const ref = drawnWaiting([mkWaiting('a')], ['a'])

        expect(rowByName(ref, 'a').querySelector('.case-tree-node__meta')?.textContent?.trim()).toBe('Waiting')
        expect(rowByName(ref, 'a').querySelector('.case-tree-node__select')!.textContent).toContain('(pending)')
      })

      it('draws nothing more for an idle case that nobody waits on', () => {
        const ref = drawnWaiting([mkWaiting('a')], [])

        expect(rowByName(ref, 'a').querySelector('.case-tree-node__marker')).toBeNull()
      })

      it('puts the waiting ring on a collapsed parent for a sub-case that waits', () => {
        const ref = drawnWaiting([mkWaiting('P'), { ...mkWaiting('K'), parentCaseId: 'P' } as unknown as Case], ['K'])
        // A parent shows the status of its own case: the sub-case that waits shows on its own row once unfolded.
        ref.instance['toggleExpand'](new Event('click'), 'P')
        render(ref)

        expect(rowByName(ref, 'K').querySelector('agentos-case-status-glyph.is-pending')).not.toBeNull()
      })
    })

    describe('unread dot', () => {
      const mk = (id: string): Case =>
        ({
          id,
          namespaceId: 'ns',
          title: id,
          status: 'IDLE',
          modified: new Date(NOW - 3_600_000).toISOString(),
        }) as unknown as Case
      const dots = (ref: ComponentRef<CaseDrawerComponent>) =>
        Array.from(host(ref).querySelectorAll('.case-tree-node__unread-dot'))

      beforeEach(() => jest.useFakeTimers().setSystemTime(NOW))
      afterEach(() => jest.useRealTimers())

      it('puts a dot before the title of an unread case only', () => {
        const ref = makeComponentRef([mk('a'), mk('b')])
        ref.setInput('unreadCaseIds', new Set(['a']))
        render(ref)

        expect(dots(ref)).toHaveLength(1)
        expect(rowByName(ref, 'a').querySelector('.case-tree-node__unread-dot')).not.toBeNull()
        expect(rowByName(ref, 'b').querySelector('.case-tree-node__unread-dot')).toBeNull()
      })

      it('leaves the title text untouched, so the row is still found by its name', () => {
        const ref = makeComponentRef([mk('a')])
        ref.setInput('unreadCaseIds', new Set(['a']))
        render(ref)

        expect(rowByName(ref, 'a')).toBeDefined()
      })
    })
  })

  describe('marker before the title: the loader of a running case, the dot of an unread answer', () => {
    const mk = (id: string, status = 'IDLE', extra: Partial<Case> = {}): Case =>
      ({ id, namespaceId: 'ns', title: id, status, ...extra }) as unknown as Case
    const markerOf = (ref: ComponentRef<CaseDrawerComponent>, id: string) =>
      rowByName(ref, id).querySelector<HTMLElement>('.case-tree-node__marker')
    const drawn = (cases: Case[], unread: string[] = []) => {
      const ref = makeComponentRef(cases)
      ref.setInput('unreadCaseIds', new Set(unread))
      render(ref)
      return ref
    }

    it('has no marker on a case that is idle and read', () => {
      expect(markerOf(drawn([mk('a')]), 'a')).toBeNull()
    })

    it('shows the loader, and no dot, on a running case', () => {
      const marker = markerOf(drawn([mk('a', 'RUNNING')]), 'a')!

      expect(marker.querySelector('agentos-case-status-glyph.is-running')).not.toBeNull()
      expect(marker.querySelector('.case-tree-node__unread-dot')).toBeNull()
    })

    it('shows a dot, and no loader, on an idle case whose answer is unread', () => {
      const marker = markerOf(drawn([mk('a')], ['a']), 'a')!

      expect(marker.querySelector('.case-tree-node__unread-dot')).not.toBeNull()
      expect(marker.querySelector('agentos-case-status-glyph')).toBeNull()
    })

    it('keeps the loader while the agent works, even when an earlier answer is still unread', () => {
      const marker = markerOf(drawn([mk('a', 'RUNNING')], ['a']), 'a')!

      expect(marker.querySelector('agentos-case-status-glyph.is-running')).not.toBeNull()
      expect(marker.querySelector('.case-tree-node__unread-dot')).toBeNull()
    })

    it('swaps the loader for the dot, in the same spot, when the agent finishes with an unread answer', () => {
      const ref = drawn([mk('a', 'RUNNING')], ['a'])
      const before = markerOf(ref, 'a')!
      expect(before.querySelector('agentos-case-status-glyph.is-running')).not.toBeNull()

      ref.setInput('cases', [mk('a', 'IDLE')])
      render(ref)

      const after = markerOf(ref, 'a')!
      expect(after.querySelector('agentos-case-status-glyph')).toBeNull()
      expect(after.querySelector('.case-tree-node__unread-dot')).not.toBeNull()
      // The same slot: one marker, before the name, in the title button.
      expect(rowByName(ref, 'a').querySelectorAll('.case-tree-node__marker')).toHaveLength(1)
    })

    it('leaves nothing once the answer is read and the agent is idle', () => {
      const ref = drawn([mk('a')], ['a'])
      ref.setInput('unreadCaseIds', new Set<string>())
      render(ref)

      expect(markerOf(ref, 'a')).toBeNull()
    })

    it.each(['ERROR', 'KILLED', 'PENDING'])('keeps the status of a %s case over the dot: it matters more', (status) => {
      const marker = markerOf(drawn([mk('a', status)], ['a']), 'a')!

      expect(marker.querySelector('agentos-case-status-glyph')).not.toBeNull()
      expect(marker.querySelector('.case-tree-node__unread-dot')).toBeNull()
    })

    it('sits in the title button, before the name, so that a click on it opens the case', () => {
      const ref = drawn([mk('a', 'RUNNING')])
      const opened: string[] = []
      ref.instance.caseSelected.subscribe((id) => opened.push(id))
      const select = rowByName(ref, 'a').querySelector('.case-tree-node__select')!
      const marker = select.querySelector<HTMLElement>('.case-tree-node__marker')!
      const name = select.querySelector('.case-tree-node__name')!

      expect(marker.compareDocumentPosition(name) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
      marker.click()

      expect(opened).toEqual(['a'])
    })

    it('is hidden from assistive technologies, which read the status and "(unread)" in text', () => {
      const running = drawn([mk('a', 'RUNNING')])
      expect(markerOf(running, 'a')!.getAttribute('aria-hidden')).toBe('true')
      expect(rowByName(running, 'a').querySelector('.case-tree-node__select')!.textContent).toContain('(running)')

      const unread = drawn([mk('b')], ['b'])
      expect(markerOf(unread, 'b')!.getAttribute('aria-hidden')).toBe('true')
      expect(rowByName(unread, 'b').querySelector('.case-tree-node__select')!.textContent).toContain('(unread)')
    })

    it('puts the dot on a collapsed parent for an unread sub-case, and moves it to the sub-case once expanded', () => {
      const ref = drawn([mk('P'), mk('K', 'IDLE', { parentCaseId: 'P' } as Partial<Case>)], ['K'])
      expect(markerOf(ref, 'P')!.querySelector('.case-tree-node__unread-dot')).not.toBeNull()

      ref.instance['toggleExpand'](new Event('click'), 'P')
      render(ref)

      expect(markerOf(ref, 'P')).toBeNull()
      expect(markerOf(ref, 'K')!.querySelector('.case-tree-node__unread-dot')).not.toBeNull()
    })
  })
})
