import { ComponentFixture, TestBed } from '@angular/core/testing'
import { AvatarStackComponent, AvatarStackPerson } from './avatar-stack.component'

describe('AvatarStackComponent', () => {
  let fixture: ComponentFixture<AvatarStackComponent>

  const people = (n: number, withUrl = false): AvatarStackPerson[] =>
    Array.from({ length: n }, (_, i) => ({
      id: `u-${i}`,
      initials: `P${i}`,
      avatarUrl: withUrl ? `https://img/${i}.png` : null,
    }))

  function render(list: AvatarStackPerson[], max?: number): void {
    fixture = TestBed.createComponent(AvatarStackComponent)
    fixture.componentRef.setInput('people', list)
    if (max !== undefined) fixture.componentRef.setInput('max', max)
    fixture.detectChanges()
  }

  const root = (): HTMLElement => fixture.nativeElement as HTMLElement
  const avatars = (): HTMLElement[] => Array.from(root().querySelectorAll('ds-avatar'))
  const more = (): HTMLElement | null => root().querySelector('.ds-avatar-stack__more')

  beforeEach(() => {
    TestBed.configureTestingModule({ imports: [AvatarStackComponent] })
  })

  it.each([3, 4])('shows all %s people and no counter', (n) => {
    render(people(n))

    expect(avatars()).toHaveLength(n)
    expect(more()).toBeNull()
  })

  it('shows four avatars then +1 for five people', () => {
    render(people(5))

    expect(avatars()).toHaveLength(4)
    expect(more()?.textContent?.trim()).toBe('+1')
  })

  it('counts what is not shown', () => {
    render(people(30))

    expect(avatars()).toHaveLength(4)
    expect(more()?.textContent?.trim()).toBe('+26')
  })

  it('honours max', () => {
    render(people(5), 2)

    expect(avatars()).toHaveLength(2)
    expect(more()?.textContent?.trim()).toBe('+3')
  })

  it('keeps the order of the people', () => {
    render(people(6))

    expect(avatars().map((a) => a.textContent?.trim())).toEqual(['P0', 'P1', 'P2', 'P3'])
  })

  it('falls back on the initials without an image URL', () => {
    render(people(2))

    expect(root().querySelector('img')).toBeNull()
    expect(avatars().map((a) => a.textContent?.trim())).toEqual(['P0', 'P1'])
  })

  it('shows the image when there is a URL', () => {
    render(people(2, true))

    expect(Array.from(root().querySelectorAll('img')).map((img) => img.getAttribute('src'))).toEqual([
      'https://img/0.png',
      'https://img/1.png',
    ])
  })

  it('is hidden from assistive technologies', () => {
    render(people(3))

    expect(root().getAttribute('aria-hidden')).toBe('true')
  })
})
