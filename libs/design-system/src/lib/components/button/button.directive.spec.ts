import { Component, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { ButtonDirective, ButtonSize, ButtonVariant } from './button.directive'

@Component({
  imports: [ButtonDirective],
  template: `
    <form (submit)="onSubmit($event)">
      <button id="default" dsButton (click)="clicks.set(clicks() + 1)">Default</button>
      <button id="submit" dsButton type="submit">Submit</button>
      <button id="disabled" dsButton [disabled]="true" (click)="clicks.set(clicks() + 1)">Disabled</button>
      <button id="loading" dsButton [loading]="loading()">Loading</button>
      <button id="styled" dsButton [variant]="variant()" [size]="size()">Styled</button>
      <a id="link" dsButton href="#top">Link</a>
    </form>
  `,
})
class HostComponent {
  readonly clicks = signal(0)
  readonly loading = signal(false)
  readonly variant = signal<ButtonVariant>('secondary')
  readonly size = signal<ButtonSize>('md')
  readonly submits: Event[] = []

  onSubmit(event: Event): void {
    event.preventDefault()
    this.submits.push(event)
  }
}

describe('ButtonDirective', () => {
  beforeEach(() => TestBed.configureTestingModule({ imports: [HostComponent] }))
  afterEach(() => TestBed.resetTestingModule())

  function setup() {
    const fixture = TestBed.createComponent(HostComponent)
    fixture.detectChanges()
    const el = <T extends HTMLElement = HTMLButtonElement>(id: string): T =>
      (fixture.nativeElement as HTMLElement).querySelector<T>(`#${id}`)!
    return { fixture, host: fixture.componentInstance, el }
  }

  it('is a native, focusable button with the secondary medium look by default', () => {
    const { el } = setup()
    const button = el('default')
    expect(button.tagName).toBe('BUTTON')
    expect(button.tabIndex).toBe(0)
    expect(button.classList).toContain('ds-button')
    expect(button.classList).toContain('ds-button--secondary')
    expect(button.classList).toContain('ds-button--md')
  })

  it.each<ButtonVariant>(['primary', 'secondary', 'danger', 'danger-solid', 'ghost', 'ghost-danger'])(
    'puts the %s variant class on the host',
    (variant) => {
      const { fixture, host, el } = setup()
      host.variant.set(variant)
      fixture.detectChanges()
      expect(el('styled').classList).toContain(`ds-button--${variant}`)
    }
  )

  it.each<ButtonSize>(['md', 'lg'])('puts the %s size class on the host', (size) => {
    const { fixture, host, el } = setup()
    host.size.set(size)
    fixture.detectChanges()
    expect(el('styled').classList).toContain(`ds-button--${size}`)
  })

  it('has type="button" by default and does not submit its form', () => {
    const { el, host } = setup()
    expect(el('default').getAttribute('type')).toBe('button')
    el('default').click()
    expect(host.submits).toHaveLength(0)
  })

  it('submits its form with type="submit"', () => {
    const { el, host } = setup()
    expect(el('submit').getAttribute('type')).toBe('submit')
    el('submit').click()
    expect(host.submits).toHaveLength(1)
  })

  it('gets no type on an anchor', () => {
    const { el } = setup()
    const link = el<HTMLAnchorElement>('link')
    expect(link.hasAttribute('type')).toBe(false)
    expect(link.classList).toContain('ds-button')
  })

  it('emits click for an enabled button and none when disabled', () => {
    const { el, host } = setup()
    el('default').click()
    expect(host.clicks()).toBe(1)
    el('disabled').click()
    expect(host.clicks()).toBe(1)
  })

  it('sets aria-busy and the loading class while loading, and unsets them after', () => {
    const { fixture, host, el } = setup()
    expect(el('loading').hasAttribute('aria-busy')).toBe(false)
    expect(el('loading').classList).not.toContain('ds-button--loading')

    host.loading.set(true)
    fixture.detectChanges()
    expect(el('loading').getAttribute('aria-busy')).toBe('true')
    expect(el('loading').classList).toContain('ds-button--loading')

    host.loading.set(false)
    fixture.detectChanges()
    expect(el('loading').hasAttribute('aria-busy')).toBe(false)
    expect(el('loading').classList).not.toContain('ds-button--loading')
  })
})
