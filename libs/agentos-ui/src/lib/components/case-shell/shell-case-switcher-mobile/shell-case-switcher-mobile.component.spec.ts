import { ComponentFixture, TestBed } from '@angular/core/testing'
import { By } from '@angular/platform-browser'
import { Case } from '@whoz-oss/agentos-api-client'
import { CaseDrawerComponent } from '../../case-drawer/case-drawer.component'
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
  afterEach(() => {
    TestBed.resetTestingModule()
  })

  it('embeds the shared case drawer in its expanded (non compact) mode', () => {
    const fixture = mount([makeCase('a')])

    expect(fixture.debugElement.query(By.directive(CaseDrawerComponent))).not.toBeNull()
    expect(drawerOf(fixture).compact()).toBe(false)
    expect(root(fixture).querySelector('.case-drawer-compact')).toBeNull()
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
      return Array.from(root(fixture).querySelectorAll<HTMLButtonElement>('.mobile-drawer__user-menu-item')).find(
        (item) => item.textContent?.includes(label)
      )
    }

    it('opens the user settings page from "User settings"', () => {
      const fixture = mount([makeCase('a')])
      const paths: string[] = []
      fixture.componentInstance.navigateTo.subscribe((path) => paths.push(path))

      menuItem(fixture, 'User settings')!.click()

      expect(paths).toEqual(['/agentos/user'])
    })

    it('opens the notification preferences from "Notification preferences"', () => {
      const fixture = mount([makeCase('a')])
      const paths: string[] = []
      fixture.componentInstance.navigateTo.subscribe((path) => paths.push(path))

      menuItem(fixture, 'Notification preferences')!.click()

      expect(paths).toEqual(['/agentos/notifications'])
    })
  })

  it('offers a sub-case action unless the shell takes the right to create away ("Shared with me")', () => {
    const fixture = mount([{ ...makeCase('a'), role: 'ADMIN' } as unknown as Case])
    expect(root(fixture).querySelector('button[title="Create sub-case"]')).not.toBeNull()

    fixture.componentRef.setInput('canCreate', false)
    fixture.detectChanges()

    expect(drawerOf(fixture).canCreate()).toBe(false)
    expect(root(fixture).querySelector('button[title="Create sub-case"]')).toBeNull()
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
})
