import { ComponentFixture, TestBed } from '@angular/core/testing'
import { NamespaceListItem, NamespaceListItemRoleEnum } from '@whoz-oss/agentos-api-client'
import { NAMESPACE_SHOW_ALL_STORAGE_KEY } from '../../../services/namespace-visibility-state.service'
import { NamespaceBadgesComponent } from './namespace-badges.component'

const ns = (id: string, name: string, extra: Partial<NamespaceListItem> = {}): NamespaceListItem => ({
  id,
  name,
  role: NamespaceListItemRoleEnum.MEMBER,
  favorite: false,
  personal: false,
  ...extra,
})

describe('NamespaceBadgesComponent', () => {
  let fixture: ComponentFixture<NamespaceBadgesComponent>

  function render(namespaces: NamespaceListItem[], selectedId: string | null = null): HTMLElement {
    fixture = TestBed.createComponent(NamespaceBadgesComponent)
    fixture.componentRef.setInput('namespaces', namespaces)
    fixture.componentRef.setInput('selectedId', selectedId)
    fixture.detectChanges()
    return fixture.nativeElement as HTMLElement
  }

  const buttons = (el: HTMLElement): HTMLButtonElement[] =>
    Array.from(el.querySelectorAll<HTMLButtonElement>('.namespace-badges__item'))

  beforeEach(() => localStorage.removeItem(NAMESPACE_SHOW_ALL_STORAGE_KEY))
  afterEach(() => {
    localStorage.removeItem(NAMESPACE_SHOW_ALL_STORAGE_KEY)
    TestBed.resetTestingModule()
  })

  const moreButton = (el: HTMLElement): HTMLButtonElement | null =>
    el.querySelector<HTMLButtonElement>('.namespace-badges__more')

  /** Seven namespaces: Me (personal), Alpha (starred), and Bravo..Echo + Foxtrot. */
  const seven = (): NamespaceListItem[] => [
    ns('me', 'Me', { personal: true }),
    ns('a', 'Alpha', { favorite: true }),
    ns('b', 'Bravo'),
    ns('c', 'Charlie'),
    ns('d', 'Delta'),
    ns('e', 'Echo'),
    ns('f', 'Foxtrot'),
  ]

  describe('above the threshold', () => {
    it('collapsed: shows the pinned namespaces and a +N badge for the others', () => {
      const el = render(seven())

      expect(buttons(el).map((button) => button.getAttribute('aria-label'))).toEqual(['Alpha', 'Me'])
      expect(moreButton(el)?.textContent?.trim()).toBe('+5')
      expect(moreButton(el)?.getAttribute('aria-label')).toBe('Show 5 more namespaces')
      expect(moreButton(el)?.getAttribute('aria-expanded')).toBe('false')
    })

    it('keeps the open namespace in the collapsed list', () => {
      const el = render(seven(), 'd')

      expect(buttons(el).map((button) => button.getAttribute('aria-label'))).toEqual(['Alpha', 'Me', 'Delta'])
      expect(moreButton(el)?.textContent?.trim()).toBe('+4')
    })

    it('expands on a click on +N: every namespace as a badge, then a Show less badge', () => {
      const el = render(seven())

      moreButton(el)!.click()
      fixture.detectChanges()

      expect(buttons(el)).toHaveLength(7)
      expect(moreButton(el)?.getAttribute('aria-label')).toBe('Show less')
      expect(moreButton(el)?.getAttribute('aria-expanded')).toBe('true')
      expect(localStorage.getItem(NAMESPACE_SHOW_ALL_STORAGE_KEY)).toBe('true')
    })

    it('collapses again on a click on the Show less badge', () => {
      const el = render(seven())

      moreButton(el)!.click()
      fixture.detectChanges()
      moreButton(el)!.click()
      fixture.detectChanges()

      expect(buttons(el)).toHaveLength(2)
      expect(moreButton(el)?.textContent?.trim()).toBe('+5')
    })

    it('does not select a namespace when the toggle badge is clicked', () => {
      const el = render(seven())
      const selected: NamespaceListItem[] = []
      fixture.componentInstance.namespaceSelected.subscribe((item) => selected.push(item))

      moreButton(el)!.click()

      expect(selected).toEqual([])
    })

    it('starts expanded when the stored choice says so', () => {
      localStorage.setItem(NAMESPACE_SHOW_ALL_STORAGE_KEY, 'true')

      const el = render(seven())

      expect(buttons(el)).toHaveLength(7)
      expect(moreButton(el)?.getAttribute('aria-label')).toBe('Show less')
    })

    it('shows only the +N badge when nothing is pinned nor open', () => {
      const el = render([...seven().slice(2), ns('g', 'Golf')])

      expect(buttons(el)).toHaveLength(0)
      expect(moreButton(el)?.textContent?.trim()).toBe('+6')
      expect(el.querySelector('.namespace-badges__sep')).toBeNull()
    })
  })

  it('has no toggle badge up to the threshold', () => {
    const el = render([ns('a', 'Alpha'), ns('b', 'Bravo'), ns('c', 'Charlie'), ns('d', 'Delta'), ns('e', 'Echo')])

    expect(buttons(el)).toHaveLength(5)
    expect(moreButton(el)).toBeNull()
  })

  it('renders one button per namespace: favorite, then personal, then others, with separators between groups', () => {
    const el = render([ns('o', 'Other'), ns('s', 'Starred', { favorite: true }), ns('me', 'Me', { personal: true })])

    expect(buttons(el).map((button) => button.getAttribute('aria-label'))).toEqual(['Starred', 'Me', 'Other'])
    expect(el.querySelectorAll('.namespace-badges__sep')).toHaveLength(2)
    expect(
      el.querySelector('.namespace-badges__item + .namespace-badges__sep + .namespace-badges__item')
    ).not.toBeNull()
  })

  it('renders no separator for a single group', () => {
    const el = render([ns('a', 'Alpha'), ns('b', 'Bravo')])

    expect(buttons(el)).toHaveLength(2)
    expect(el.querySelector('.namespace-badges__sep')).toBeNull()
  })

  it('shows the initials in the badge', () => {
    const el = render([ns('a', 'whoz-sprint')])

    expect(buttons(el)[0].textContent?.trim()).toBe('WS')
  })

  it('marks the open namespace, and only that one', () => {
    const el = render([ns('a', 'Alpha'), ns('b', 'Bravo')], 'b')
    const [alpha, bravo] = buttons(el)

    expect(bravo.classList).toContain('namespace-badges__item--active')
    expect(bravo.getAttribute('aria-current')).toBe('true')
    expect(alpha.classList).not.toContain('namespace-badges__item--active')
    expect(alpha.hasAttribute('aria-current')).toBe(false)
  })

  it('marks nothing when no namespace is open', () => {
    const el = render([ns('a', 'Alpha')])

    expect(el.querySelector('.namespace-badges__item--active')).toBeNull()
    expect(el.querySelector('[aria-current]')).toBeNull()
  })

  it('gives the name as title and aria-label', () => {
    const el = render([ns('a', 'Alpha team')])
    const [button] = buttons(el)

    expect(button.title).toBe('Alpha team')
    expect(button.getAttribute('aria-label')).toBe('Alpha team')
  })

  it('emits the namespace that is clicked, the open one included', () => {
    const el = render([ns('a', 'Alpha'), ns('b', 'Bravo')], 'a')
    const selected: NamespaceListItem[] = []
    fixture.componentInstance.namespaceSelected.subscribe((item) => selected.push(item))

    buttons(el)[1].click()
    buttons(el)[0].click()

    expect(selected.map((item) => item.id)).toEqual(['b', 'a'])
  })

  it('renders no button for an empty list', () => {
    const el = render([])

    expect(buttons(el)).toHaveLength(0)
  })
})
