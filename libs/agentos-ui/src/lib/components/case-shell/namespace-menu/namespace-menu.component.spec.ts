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
    options: {
      selectedId?: string | null
      selectedName?: string | null
      canConfigure?: boolean
      sharedActive?: boolean
    } = {}
  ): HTMLElement {
    fixture = TestBed.createComponent(NamespaceMenuComponent)
    fixture.componentRef.setInput('namespaces', namespaces)
    fixture.componentRef.setInput('selectedId', options.selectedId ?? null)
    fixture.componentRef.setInput('selectedName', options.selectedName ?? null)
    fixture.componentRef.setInput('canConfigure', options.canConfigure ?? false)
    fixture.componentRef.setInput('sharedActive', options.sharedActive ?? false)
    fixture.detectChanges()
    return fixture.nativeElement as HTMLElement
  }

  const itemNames = (el: HTMLElement): string[] =>
    Array.from(
      el.querySelectorAll(
        '.namespace-menu__row .namespace-menu__item:not(.namespace-menu__item--shared) .namespace-menu__item-name'
      )
    ).map((n) => n.textContent!.trim())

  /** Every row of the menu in order, "Shared with me" included, and the separators as '---'. */
  const layout = (el: HTMLElement): string[] =>
    Array.from(el.querySelectorAll('.namespace-menu__row .namespace-menu__item-name, [role=separator]')).map((n) =>
      n.getAttribute('role') === 'separator' ? '---' : n.textContent!.trim()
    )

  const type = (el: HTMLElement, text: string): void => {
    const input = el.querySelector<HTMLInputElement>('input[type=search]')!
    input.value = text
    input.dispatchEvent(new Event('input'))
    fixture.detectChanges()
  }

  afterEach(() => TestBed.resetTestingModule())

  it('lists the personal namespace first, then a separator, then the starred ones', () => {
    const el = render([
      ns('b', 'Bravo', { favorite: true }),
      ns('x', 'Hidden'),
      ns('me', 'Me', { personal: true }),
      ns('a', 'Alpha', { favorite: true }),
    ])

    expect(itemNames(el)).toEqual(['Me', 'Alpha', 'Bravo'])
    const separators = el.querySelectorAll('[role=separator]')
    expect(separators).toHaveLength(1)
    // the separator sits right after the first row (the personal namespace)
    expect(el.querySelector('.namespace-menu__row + [role=separator]')).not.toBeNull()
  })

  it('shows no separator when only the personal namespace is listed', () => {
    const el = render([ns('me', 'Me', { personal: true })])

    expect(itemNames(el)).toEqual(['Me'])
    expect(el.querySelector('[role=separator]')).toBeNull()
  })

  it('puts the separator after "Shared with me" when there is no personal namespace (nothing else sits above it)', () => {
    const el = render([ns('a', 'Alpha', { favorite: true }), ns('b', 'Bravo', { favorite: true })])

    expect(itemNames(el)).toEqual(['Alpha', 'Bravo'])
    expect(layout(el)).toEqual(['Shared with me', '---', 'Alpha', 'Bravo'])
  })

  it('shows no separator when nothing is listed but "Shared with me"', () => {
    const el = render([])

    expect(itemNames(el)).toEqual([])
    expect(el.querySelector('[role=separator]')).toBeNull()
  })

  describe('Shared with me entry', () => {
    it('sits right under the personal namespace and above the separator', () => {
      const el = render([ns('me', 'Me', { personal: true }), ns('a', 'Alpha', { favorite: true })])

      expect(layout(el)).toEqual(['Me', 'Shared with me', '---', 'Alpha'])
    })

    it('comes first when there is no personal namespace', () => {
      const el = render([ns('a', 'Alpha', { favorite: true })])

      expect(layout(el)).toEqual(['Shared with me', '---', 'Alpha'])
    })

    it('shows no separator when nothing follows it', () => {
      const el = render([ns('me', 'Me', { personal: true })])

      expect(layout(el)).toEqual(['Me', 'Shared with me'])
    })

    it('emits sharedSelected when clicked, and selects no namespace', () => {
      const el = render([ns('me', 'Me', { personal: true })])
      let shared = 0
      const selected: NamespaceListItem[] = []
      fixture.componentInstance.sharedSelected.subscribe(() => shared++)
      fixture.componentInstance.namespaceSelected.subscribe((item) => selected.push(item))

      el.querySelector<HTMLButtonElement>('.namespace-menu__item--shared')!.click()

      expect(shared).toBe(1)
      expect(selected).toEqual([])
    })

    it('is marked active, and the open namespace is not, when the shared view is open', () => {
      const el = render([ns('a', 'Alpha', { favorite: true })], { selectedId: 'a', sharedActive: true })

      const active = el.querySelectorAll('.namespace-menu__item--active')
      expect(active).toHaveLength(1)
      expect(active[0].textContent).toContain('Shared with me')
    })

    it('is not marked active outside the shared view', () => {
      const el = render([ns('a', 'Alpha', { favorite: true })], { selectedId: 'a' })

      expect(el.querySelector('.namespace-menu__item--shared.namespace-menu__item--active')).toBeNull()
    })

    it('is hidden when the filter does not match it, and shown when it does', () => {
      const el = render([ns('a', 'Alpha', { favorite: true })])

      type(el, 'alp')
      expect(el.querySelector('.namespace-menu__item--shared')).toBeNull()

      type(el, 'shared')
      expect(el.querySelector('.namespace-menu__item--shared')).not.toBeNull()
      // the empty state shows only when nothing at all is listed
      expect(el.querySelector('[role=status]')).toBeNull()
    })

    it('keeps the empty state off while it is the only entry listed', () => {
      const el = render([ns('a', 'Alpha')])

      type(el, 'with')

      expect(layout(el)).toEqual(['Shared with me'])
      expect(el.querySelector('[role=status]')).toBeNull()
    })

    it('hides the Configure entry while the shared view is open', () => {
      const el = render([ns('a', 'Alpha', { favorite: true })], {
        selectedId: 'a',
        selectedName: 'Alpha',
        canConfigure: true,
        sharedActive: true,
      })

      expect(el.querySelector('.namespace-menu__item--config')).toBeNull()
    })
  })

  it('filters across all the namespaces, starred or not, when typing', () => {
    const el = render([ns('a', 'Alpha', { favorite: true }), ns('b', 'Bravo'), ns('c', 'Brasserie')])
    expect(itemNames(el)).toEqual(['Alpha'])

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
    const el = render([ns('a', 'Alpha', { favorite: true }), ns('b', 'Bravo', { favorite: true })], { selectedId: 'b' })

    const active = el.querySelectorAll('.namespace-menu__item--active')
    expect(active).toHaveLength(1)
    expect(active[0].textContent).toContain('Bravo')
  })

  it('emits namespaceSelected when an entry is clicked', () => {
    const el = render([ns('a', 'Alpha', { favorite: true })])
    const selected: NamespaceListItem[] = []
    fixture.componentInstance.namespaceSelected.subscribe((item) => selected.push(item))

    el.querySelector<HTMLButtonElement>('.namespace-menu__item:not(.namespace-menu__item--shared)')!.click()

    expect(selected.map((item) => item.id)).toEqual(['a'])
  })

  describe('star', () => {
    it('emits the inverted value and does not select the namespace', () => {
      const el = render([ns('a', 'Alpha', { favorite: true }), ns('b', 'Bravo', { favorite: true })])
      const toggles: Array<{ id: string; starred: boolean }> = []
      const selected: NamespaceListItem[] = []
      fixture.componentInstance.starToggled.subscribe((event) => toggles.push(event))
      fixture.componentInstance.namespaceSelected.subscribe((item) => selected.push(item))

      el.querySelector<HTMLButtonElement>('button[aria-label="Unstar Alpha"]')!.click()

      expect(toggles).toEqual([{ id: 'a', starred: false }])
      expect(selected).toEqual([])
    })

    it('stars a namespace that is not starred yet, from a filtered result', () => {
      const el = render([ns('a', 'Alpha', { favorite: true }), ns('b', 'Bravo')])
      const toggles: Array<{ id: string; starred: boolean }> = []
      fixture.componentInstance.starToggled.subscribe((event) => toggles.push(event))
      type(el, 'bravo')

      el.querySelector<HTMLButtonElement>('button[aria-label="Star Bravo"]')!.click()

      expect(toggles).toEqual([{ id: 'b', starred: true }])
    })

    it('reflects the state in aria-pressed', () => {
      const el = render([ns('a', 'Alpha', { favorite: true })])

      expect(el.querySelector('.namespace-menu__star')!.getAttribute('aria-pressed')).toBe('true')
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
