import { ComponentFixture, TestBed } from '@angular/core/testing'
import { NamespaceListItem, NamespaceListItemRoleEnum } from '@whoz-oss/agentos-api-client'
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

  afterEach(() => TestBed.resetTestingModule())

  it('renders one button per namespace: personal, then starred, then others, with separators between groups', () => {
    const el = render([ns('o', 'Other'), ns('s', 'Starred', { favorite: true }), ns('me', 'Me', { personal: true })])

    expect(buttons(el).map((button) => button.getAttribute('aria-label'))).toEqual(['Me', 'Starred', 'Other'])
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
