import { ComponentFixture, TestBed } from '@angular/core/testing'
import { NamespaceListItem, NamespaceListItemRoleEnum } from '@whoz-oss/agentos-api-client'
import { NamespaceMenuComponent } from './namespace-menu.component'

const ns = (id: string, name: string, extra: Partial<NamespaceListItem> = {}): NamespaceListItem => ({
  id,
  name,
  role: NamespaceListItemRoleEnum.MEMBER,
  favorite: false,
  personal: false,
  ...extra,
})

describe('NamespaceMenuComponent', () => {
  let fixture: ComponentFixture<NamespaceMenuComponent>

  function render(
    namespaces: NamespaceListItem[],
    options: { selectedId?: string | null; selectedName?: string | null; canConfigure?: boolean } = {}
  ): HTMLElement {
    fixture = TestBed.createComponent(NamespaceMenuComponent)
    fixture.componentRef.setInput('namespaces', namespaces)
    fixture.componentRef.setInput('selectedId', options.selectedId ?? null)
    fixture.componentRef.setInput('selectedName', options.selectedName ?? null)
    fixture.componentRef.setInput('canConfigure', options.canConfigure ?? false)
    fixture.detectChanges()
    return fixture.nativeElement as HTMLElement
  }

  const itemNames = (el: HTMLElement): string[] =>
    Array.from(el.querySelectorAll('.namespace-menu__row .namespace-menu__item-name')).map((n) => n.textContent!.trim())

  const type = (el: HTMLElement, text: string): void => {
    const input = el.querySelector<HTMLInputElement>('input[type=search]')!
    input.value = text
    input.dispatchEvent(new Event('input'))
    fixture.detectChanges()
  }

  afterEach(() => TestBed.resetTestingModule())

  it('lists the favorite first, then a separator, then the other namespaces', () => {
    const el = render([
      ns('b', 'Bravo', { favorite: true }),
      ns('x', 'Extra'),
      ns('me', 'Me', { personal: true }),
      ns('a', 'Alpha'),
    ])

    expect(itemNames(el)).toEqual(['Bravo', 'Me', 'Alpha', 'Extra'])
    const separators = el.querySelectorAll('[role=separator]')
    expect(separators).toHaveLength(1)
    // The separator sits right after the favorite.
    expect(el.querySelector('.namespace-menu__row + [role=separator]')).not.toBeNull()
  })

  it('shows no separator when only the favorite is listed', () => {
    const el = render([ns('me', 'Me', { favorite: true })])

    expect(itemNames(el)).toEqual(['Me'])
    expect(el.querySelector('[role=separator]')).toBeNull()
  })

  it('shows no separator when there is no favorite', () => {
    const el = render([ns('a', 'Alpha'), ns('b', 'Bravo')])

    expect(itemNames(el)).toEqual(['Alpha', 'Bravo'])
    expect(el.querySelector('[role=separator]')).toBeNull()
  })

  it('filters across all the namespaces, starred or not, when typing', () => {
    const el = render([ns('a', 'Alpha', { favorite: true }), ns('b', 'Bravo'), ns('c', 'Brasserie')])
    expect(itemNames(el)).toEqual(['Alpha', 'Brasserie', 'Bravo'])

    type(el, 'bra')

    expect(itemNames(el)).toEqual(['Brasserie', 'Bravo'])
  })

  it('shows the empty state when nothing matches', () => {
    const el = render([ns('a', 'Alpha')])

    type(el, 'zzz')

    expect(itemNames(el)).toEqual([])
    expect(el.querySelector('[role=status]')?.textContent).toContain('No namespace matches')
  })

  it('marks the open namespace', () => {
    const el = render([ns('a', 'Alpha', { favorite: true }), ns('b', 'Bravo')], { selectedId: 'b' })

    const active = el.querySelectorAll('.namespace-menu__item--active')
    expect(active).toHaveLength(1)
    expect(active[0].textContent).toContain('Bravo')
  })

  it('emits namespaceSelected when an entry is clicked', () => {
    const el = render([ns('a', 'Alpha', { favorite: true })])
    const selected: NamespaceListItem[] = []
    fixture.componentInstance.namespaceSelected.subscribe((item) => selected.push(item))

    el.querySelector<HTMLButtonElement>('.namespace-menu__item')!.click()

    expect(selected.map((item) => item.id)).toEqual(['a'])
  })

  describe('star', () => {
    it('does nothing when clicking the favorite', () => {
      const el = render([ns('a', 'Alpha', { favorite: true }), ns('b', 'Bravo')])
      const toggles: Array<{ id: string; starred: boolean }> = []
      const selected: NamespaceListItem[] = []
      fixture.componentInstance.starToggled.subscribe((event) => toggles.push(event))
      fixture.componentInstance.namespaceSelected.subscribe((item) => selected.push(item))

      const star = el.querySelector<HTMLButtonElement>('button[aria-pressed="true"]')!
      expect(star.disabled).toBe(false)
      star.click()

      expect(toggles).toEqual([])
      expect(selected).toEqual([])
    })

    it('stars a namespace that is not starred yet, from a filtered result', () => {
      const el = render([ns('a', 'Alpha', { favorite: true }), ns('b', 'Bravo')])
      const toggles: Array<{ id: string; starred: boolean }> = []
      fixture.componentInstance.starToggled.subscribe((event) => toggles.push(event))
      const selected = jest.fn()
      fixture.componentInstance.namespaceSelected.subscribe(selected)
      type(el, 'bravo')

      el.querySelector<HTMLButtonElement>('button[aria-pressed="false"]')!.click()

      expect(toggles).toEqual([{ id: 'b', starred: true }])
      expect(selected).not.toHaveBeenCalled()
    })

    it('reflects the state in aria-pressed', () => {
      const el = render([ns('a', 'Alpha', { favorite: true })])

      const star = el.querySelector<HTMLButtonElement>('.namespace-menu__star')!
      expect(star.getAttribute('aria-pressed')).toBe('true')
      expect(star.getAttribute('aria-label')).toBe('Default namespace when accessing Coday')
      expect(star.title).toBe('Default namespace when accessing Coday')
    })

    it('stays open: nothing asks to close the menu', () => {
      const el = render([ns('a', 'Alpha', { favorite: true })])
      let closed = 0
      fixture.componentInstance.closeRequested.subscribe(() => closed++)

      el.querySelector<HTMLButtonElement>('.namespace-menu__star')!.click()

      expect(closed).toBe(0)
    })
  })

  it('asks to close on Escape in the filter', () => {
    const el = render([ns('a', 'Alpha')])
    let closed = 0
    fixture.componentInstance.closeRequested.subscribe(() => closed++)

    el.querySelector('input[type=search]')!.dispatchEvent(new KeyboardEvent('keyup', { key: 'Escape' }))

    expect(closed).toBe(1)
  })

  describe('Configure entry', () => {
    it('is shown for an admin with a selected namespace and emits configureRequested', () => {
      const el = render([ns('a', 'Alpha', { favorite: true })], {
        selectedId: 'a',
        selectedName: 'Alpha',
        canConfigure: true,
      })
      let requested = 0
      fixture.componentInstance.configureRequested.subscribe(() => requested++)

      const button = el.querySelector<HTMLButtonElement>('.namespace-menu__item--config')!
      expect(button.textContent).toContain('Configure Alpha')
      button.click()

      expect(requested).toBe(1)
    })

    it('is hidden without the right to configure', () => {
      const el = render([ns('a', 'Alpha', { favorite: true })], { selectedId: 'a', selectedName: 'Alpha' })

      expect(el.querySelector('.namespace-menu__item--config')).toBeNull()
    })

    it('is hidden without a selected namespace', () => {
      const el = render([ns('a', 'Alpha', { favorite: true })], { canConfigure: true })

      expect(el.querySelector('.namespace-menu__item--config')).toBeNull()
    })
  })
})
