import { Component, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { IconButtonDirective, IconButtonShape, IconButtonSize, IconButtonVariant } from './icon-button.directive'

@Component({
  imports: [IconButtonDirective],
  template: `
    <form (submit)="onSubmit($event)">
      <button id="plain" dsIconButton label="Remove row" (click)="clicks.set(clicks() + 1)">
        <svg id="glyph" viewBox="0 0 10 10" aria-hidden="true"><path d="M0 0" /></svg>
      </button>
      <button id="submit" dsIconButton label="Save" type="submit">S</button>
      <button id="disabled" dsIconButton label="Nope" [disabled]="true" (click)="clicks.set(clicks() + 1)">D</button>
      <button
        id="styled"
        dsIconButton
        label="Styled"
        [variant]="variant()"
        [size]="size()"
        [shape]="shape()"
        [pressed]="pressed()"
      >
        S
      </button>
      <a id="link" dsIconButton label="Open" href="#top">L</a>
    </form>
  `,
})
class HostComponent {
  readonly clicks = signal(0)
  readonly variant = signal<IconButtonVariant>('default')
  readonly size = signal<IconButtonSize>('md')
  readonly shape = signal<IconButtonShape>('square')
  readonly pressed = signal<boolean | null>(null)
  readonly submits: Event[] = []

  onSubmit(event: Event): void {
    event.preventDefault()
    this.submits.push(event)
  }
}

describe('IconButtonDirective', () => {
  beforeEach(() => TestBed.configureTestingModule({ imports: [HostComponent] }))
  afterEach(() => TestBed.resetTestingModule())

  function setup() {
    const fixture = TestBed.createComponent(HostComponent)
    fixture.detectChanges()
    const el = <T extends HTMLElement = HTMLButtonElement>(id: string): T =>
      (fixture.nativeElement as HTMLElement).querySelector<T>(`#${id}`)!
    return { fixture, host: fixture.componentInstance, el }
  }

  it('is a native, focusable button named by its label (aria-label and title)', () => {
    const { el } = setup()
    const button = el('plain')
    expect(button.tagName).toBe('BUTTON')
    expect(button.tabIndex).toBe(0)
    expect(button.getAttribute('aria-label')).toBe('Remove row')
    expect(button.title).toBe('Remove row')
    expect(button.classList).toContain('ds-icon-button')
  })

  it('is a default, medium, square button by default', () => {
    const { el } = setup()
    const classes = el('plain').classList
    expect(classes).toContain('ds-icon-button--default')
    expect(classes).toContain('ds-icon-button--md')
    expect(classes).toContain('ds-icon-button--square')
  })

  it.each<IconButtonVariant>(['default', 'primary', 'danger', 'neutral', 'filled', 'outlined'])(
    'puts the %s variant class on the host',
    (variant) => {
      const { fixture, host, el } = setup()
      host.variant.set(variant)
      fixture.detectChanges()
      expect(el('styled').classList).toContain(`ds-icon-button--${variant}`)
    }
  )

  it.each<IconButtonSize>(['sm', 'md'])('puts the %s size class on the host', (size) => {
    const { fixture, host, el } = setup()
    host.size.set(size)
    fixture.detectChanges()
    expect(el('styled').classList).toContain(`ds-icon-button--${size}`)
  })

  it.each<IconButtonShape>(['square', 'round'])('puts the %s shape class on the host', (shape) => {
    const { fixture, host, el } = setup()
    host.shape.set(shape)
    fixture.detectChanges()
    expect(el('styled').classList).toContain(`ds-icon-button--${shape}`)
  })

  it('is not a toggle when pressed is null', () => {
    const { el } = setup()
    expect(el('styled').hasAttribute('aria-pressed')).toBe(false)
    expect(el('styled').classList).not.toContain('ds-icon-button--pressed')
  })

  it('exposes a toggle with aria-pressed, and the pressed look only when true', () => {
    const { fixture, host, el } = setup()
    host.pressed.set(true)
    fixture.detectChanges()
    expect(el('styled').getAttribute('aria-pressed')).toBe('true')
    expect(el('styled').classList).toContain('ds-icon-button--pressed')

    host.pressed.set(false)
    fixture.detectChanges()
    expect(el('styled').getAttribute('aria-pressed')).toBe('false')
    expect(el('styled').classList).not.toContain('ds-icon-button--pressed')
  })

  it('has type="button" by default and does not submit its form; type="submit" does', () => {
    const { el, host } = setup()
    expect(el('plain').getAttribute('type')).toBe('button')
    el('plain').click()
    expect(host.submits).toHaveLength(0)
    expect(el('submit').getAttribute('type')).toBe('submit')
    el('submit').click()
    expect(host.submits).toHaveLength(1)
  })

  it('gets no type on an anchor', () => {
    expect(setup().el<HTMLAnchorElement>('link').hasAttribute('type')).toBe(false)
  })

  it('emits click for an enabled button and none when disabled', () => {
    const { el, host } = setup()
    el('plain').click()
    expect(host.clicks()).toBe(1)
    el('disabled').click()
    expect(host.clicks()).toBe(1)
  })

  it('wraps its svg glyph untouched', () => {
    const { el } = setup()
    const glyph = el('plain').querySelector('svg#glyph')
    expect(glyph).not.toBeNull()
    expect(glyph?.getAttribute('aria-hidden')).toBe('true')
    expect(glyph?.getAttribute('viewBox')).toBe('0 0 10 10')
  })
})
