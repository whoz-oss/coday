import { ComponentFixture, TestBed } from '@angular/core/testing'
import { NamespaceListItem, NamespaceListItemRoleEnum } from '@whoz-oss/agentos-api-client'
import { NAMESPACE_SHOW_ALL_STORAGE_KEY } from '../../../services/namespace-visibility-state.service'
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
      showConfigureEntry?: boolean
    } = {}
  ): HTMLElement {
    fixture = TestBed.createComponent(NamespaceMenuComponent)
    fixture.componentRef.setInput('namespaces', namespaces)
    fixture.componentRef.setInput('selectedId', options.selectedId ?? null)
    fixture.componentRef.setInput('selectedName', options.selectedName ?? null)
    fixture.componentRef.setInput('canConfigure', options.canConfigure ?? false)
    fixture.componentRef.setInput('showConfigureEntry', options.showConfigureEntry ?? false)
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

  const moreButton = (el: HTMLElement): HTMLButtonElement | null =>
    el.querySelector<HTMLButtonElement>('.namespace-menu__more')

  /** Six namespaces (one over the threshold): Me (personal), Alpha (favorite), Bravo, Charlie, Delta, Echo. */
  const six = (): NamespaceListItem[] => [
    ns('e', 'Echo'),
    ns('me', 'Me', { personal: true }),
    ns('d', 'Delta'),
    ns('a', 'Alpha', { favorite: true }),
    ns('c', 'Charlie'),
    ns('b', 'Bravo'),
  ]

  /** The star button of the row of a namespace, found by the name of the row. */
  const starOf = (el: HTMLElement, name: string): HTMLButtonElement =>
    Array.from(el.querySelectorAll<HTMLElement>('.namespace-menu__row'))
      .find((row) => row.querySelector('.namespace-menu__item-name')?.textContent?.trim() === name)!
      .querySelector<HTMLButtonElement>('.namespace-menu__star')!

  beforeEach(() => localStorage.removeItem(NAMESPACE_SHOW_ALL_STORAGE_KEY))
  afterEach(() => {
    localStorage.removeItem(NAMESPACE_SHOW_ALL_STORAGE_KEY)
    TestBed.resetTestingModule()
  })

  it('lists every namespace up to the threshold: favorite, personal, others, a separator between the groups', () => {
    const el = render([
      ns('b', 'Bravo', { favorite: true }),
      ns('x', 'Other'),
      ns('me', 'Me', { personal: true }),
      ns('a', 'Alpha'),
    ])

    expect(itemNames(el)).toEqual(['Bravo', 'Me', 'Alpha', 'Other'])
    expect(el.querySelectorAll('[role=separator]')).toHaveLength(2)
    // the first separator sits right after the first row (the favorite namespace)
    expect(el.querySelector('.namespace-menu__row + [role=separator]')).not.toBeNull()
    expect(moreButton(el)).toBeNull()
  })

  it('shows no separator when only the personal namespace is listed', () => {
    const el = render([ns('me', 'Me', { personal: true })])

    expect(itemNames(el)).toEqual(['Me'])
    expect(el.querySelector('[role=separator]')).toBeNull()
  })

  it('shows no separator when there is a single group', () => {
    const el = render([ns('b', 'Bravo'), ns('a', 'Alpha')])

    expect(itemNames(el)).toEqual(['Alpha', 'Bravo'])
    expect(el.querySelector('[role=separator]')).toBeNull()
  })

  it('keeps every namespace visible when a first one is the favorite', () => {
    const el = render([ns('a', 'Alpha'), ns('b', 'Bravo', { favorite: true }), ns('c', 'Charlie')])

    expect(itemNames(el)).toEqual(['Bravo', 'Alpha', 'Charlie'])
  })

  it('keeps the favorite first under a filter it matches', () => {
    const el = render([ns('a', 'Bravo'), ns('b', 'Brasserie', { favorite: true }), ns('c', 'Alpha')])

    type(el, 'bra')

    expect(itemNames(el)).toEqual(['Brasserie', 'Bravo'])
  })

  it('filters across all the namespaces, favorite or not, when typing', () => {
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

  describe('above the threshold', () => {
    it('collapsed: shows the favorite, personal and open namespaces, then a Show N more line', () => {
      const el = render(six(), { selectedId: 'c' })

      expect(itemNames(el)).toEqual(['Alpha', 'Me', 'Charlie'])
      expect(moreButton(el)?.textContent).toContain('Show 3 more')
      expect(moreButton(el)?.getAttribute('aria-expanded')).toBe('false')
    })

    it('expands in place on a click, to every namespace and a Show less line', () => {
      const el = render(six(), { selectedId: 'c' })

      moreButton(el)!.click()
      fixture.detectChanges()

      expect(itemNames(el)).toEqual(['Alpha', 'Me', 'Bravo', 'Charlie', 'Delta', 'Echo'])
      expect(moreButton(el)?.textContent).toContain('Show less')
      expect(moreButton(el)?.getAttribute('aria-expanded')).toBe('true')
      expect(localStorage.getItem(NAMESPACE_SHOW_ALL_STORAGE_KEY)).toBe('true')
    })

    it('collapses again on a second click', () => {
      const el = render(six(), { selectedId: 'c' })

      moreButton(el)!.click()
      fixture.detectChanges()
      moreButton(el)!.click()
      fixture.detectChanges()

      expect(itemNames(el)).toEqual(['Alpha', 'Me', 'Charlie'])
      expect(moreButton(el)?.textContent).toContain('Show 3 more')
    })

    it('starts expanded when the stored choice says so', () => {
      localStorage.setItem(NAMESPACE_SHOW_ALL_STORAGE_KEY, 'true')

      const el = render(six())

      expect(itemNames(el)).toHaveLength(6)
      expect(moreButton(el)?.textContent).toContain('Show less')
    })

    it('shows only the Show N more line when nothing is pinned nor open', () => {
      const el = render([
        ns('a', 'Alpha'),
        ns('b', 'Bravo'),
        ns('c', 'Charlie'),
        ns('d', 'Delta'),
        ns('e', 'Echo'),
        ns('f', 'Foxtrot'),
      ])

      expect(itemNames(el)).toEqual([])
      expect(moreButton(el)?.textContent).toContain('Show 6 more')
      expect(el.querySelector('[role=status]')).toBeNull()
    })

    it('does not select a namespace nor ask to close the menu when the line is clicked', () => {
      const el = render(six(), { selectedId: 'c' })
      const selected: NamespaceListItem[] = []
      let closed = 0
      fixture.componentInstance.namespaceSelected.subscribe((item) => selected.push(item))
      fixture.componentInstance.closeRequested.subscribe(() => closed++)

      moreButton(el)!.click()

      expect(selected).toEqual([])
      expect(closed).toBe(0)
    })

    it('hides the line while filtering, searches every namespace, and restores the list when cleared', () => {
      const el = render(six(), { selectedId: 'c' })

      type(el, 'del')
      expect(itemNames(el)).toEqual(['Delta'])
      expect(moreButton(el)).toBeNull()

      type(el, '')
      expect(itemNames(el)).toEqual(['Alpha', 'Me', 'Charlie'])
      expect(moreButton(el)?.textContent).toContain('Show 3 more')
    })

    it('hides the Show less line while filtering an expanded list', () => {
      localStorage.setItem(NAMESPACE_SHOW_ALL_STORAGE_KEY, 'true')
      const el = render(six())

      type(el, 'echo')

      expect(itemNames(el)).toEqual(['Echo'])
      expect(moreButton(el)).toBeNull()
    })

    it('moves a namespace that is no longer the favorite into the hidden ones when collapsed', () => {
      const el = render(six())
      expect(itemNames(el)).toEqual(['Alpha', 'Me'])

      fixture.componentRef.setInput(
        'namespaces',
        six().map((item) => (item.id === 'a' ? { ...item, favorite: false } : item))
      )
      fixture.detectChanges()

      expect(itemNames(el)).toEqual(['Me'])
      expect(moreButton(el)?.textContent).toContain('Show 5 more')
    })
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
    it('asks to make a namespace the favorite and does not select it', () => {
      const el = render([ns('a', 'Alpha', { favorite: true }), ns('b', 'Bravo')])
      const toggles: Array<{ id: string; starred: boolean }> = []
      const selected: NamespaceListItem[] = []
      fixture.componentInstance.starToggled.subscribe((event) => toggles.push(event))
      fixture.componentInstance.namespaceSelected.subscribe((item) => selected.push(item))

      starOf(el, 'Bravo').click()

      expect(toggles).toEqual([{ id: 'b', starred: true }])
      expect(selected).toEqual([])
    })

    it('emits nothing for the namespace that already is the favorite, and does not select it', () => {
      const el = render([ns('a', 'Alpha', { favorite: true }), ns('b', 'Bravo')])
      const toggles: Array<{ id: string; starred: boolean }> = []
      const selected: NamespaceListItem[] = []
      fixture.componentInstance.starToggled.subscribe((event) => toggles.push(event))
      fixture.componentInstance.namespaceSelected.subscribe((item) => selected.push(item))

      starOf(el, 'Alpha').click()

      expect(toggles).toEqual([])
      expect(selected).toEqual([])
    })

    it('makes a namespace the favorite from a filtered result', () => {
      const el = render([ns('a', 'Alpha', { favorite: true }), ns('b', 'Bravo')])
      const toggles: Array<{ id: string; starred: boolean }> = []
      fixture.componentInstance.starToggled.subscribe((event) => toggles.push(event))
      type(el, 'bravo')

      starOf(el, 'Bravo').click()

      expect(toggles).toEqual([{ id: 'b', starred: true }])
    })

    it('has the same tooltip and accessible label on every star', () => {
      const el = render([ns('a', 'Alpha', { favorite: true }), ns('b', 'Bravo')])

      for (const star of Array.from(el.querySelectorAll('.namespace-menu__star'))) {
        expect(star.getAttribute('title')).toBe('Default namespace when accessing Coday')
        expect(star.getAttribute('aria-label')).toBe('Default namespace when accessing Coday')
      }
    })

    it('reflects the favorite in aria-pressed', () => {
      const el = render([ns('a', 'Alpha', { favorite: true }), ns('b', 'Bravo')])

      expect(starOf(el, 'Alpha').getAttribute('aria-pressed')).toBe('true')
      expect(starOf(el, 'Bravo').getAttribute('aria-pressed')).toBe('false')
    })

    it('stays open: nothing asks to close the menu', () => {
      const el = render([ns('a', 'Alpha', { favorite: true }), ns('b', 'Bravo')])
      let closed = 0
      fixture.componentInstance.closeRequested.subscribe(() => closed++)

      starOf(el, 'Alpha').click()
      starOf(el, 'Bravo').click()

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
    it('is shown for an admin with a selected namespace when the host asks for it, and emits configureRequested', () => {
      const el = render([ns('a', 'Alpha', { favorite: true })], {
        selectedId: 'a',
        selectedName: 'Alpha',
        canConfigure: true,
        showConfigureEntry: true,
      })
      let requested = 0
      fixture.componentInstance.configureRequested.subscribe(() => requested++)

      const button = el.querySelector<HTMLButtonElement>('.namespace-menu__item--config')!
      expect(button.textContent).toContain('Configure Alpha')
      button.click()

      expect(requested).toBe(1)
    })

    it('is hidden by default, even for an admin with a selected namespace', () => {
      const el = render([ns('a', 'Alpha', { favorite: true })], {
        selectedId: 'a',
        selectedName: 'Alpha',
        canConfigure: true,
      })

      expect(el.querySelector('.namespace-menu__item--config')).toBeNull()
    })

    it('is hidden without the right to configure', () => {
      const el = render([ns('a', 'Alpha', { favorite: true })], {
        selectedId: 'a',
        selectedName: 'Alpha',
        showConfigureEntry: true,
      })

      expect(el.querySelector('.namespace-menu__item--config')).toBeNull()
    })

    it('is hidden without a selected namespace', () => {
      const el = render([ns('a', 'Alpha', { favorite: true })], {
        canConfigure: true,
        showConfigureEntry: true,
      })

      expect(el.querySelector('.namespace-menu__item--config')).toBeNull()
    })
  })
})
