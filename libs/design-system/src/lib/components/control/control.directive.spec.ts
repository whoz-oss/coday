import { Component, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { ControlDirective } from './control.directive'

@Component({
  imports: [ControlDirective],
  template: `
    <input dsControl id="plain-input" type="text" />
    <input dsControl mono id="mono-input" type="text" />
    <select dsControl id="select">
      <option value="a">A</option>
    </select>
    <textarea dsControl id="textarea"></textarea>
    <input dsControl id="toggled" type="text" [mono]="mono()" />
    <input dsControl id="flagged" type="text" [invalid]="invalid()" [describedBy]="describedBy()" />
    <input id="not-a-control" type="text" />
  `,
})
class HostComponent {
  readonly mono = signal(false)
  readonly invalid = signal<boolean | undefined>(undefined)
  readonly describedBy = signal<string | null>(null)
}

describe('ControlDirective', () => {
  function render() {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    const fixture = TestBed.createComponent(HostComponent)
    fixture.detectChanges()
    const root = fixture.nativeElement as HTMLElement
    const byId = (id: string) => root.querySelector<HTMLElement>(`#${id}`)!
    return { fixture, host: fixture.componentInstance, byId }
  }

  const PASSWORD_MANAGER_OPT_OUTS = {
    'data-1p-ignore': 'true', // 1Password
    'data-lpignore': 'true', // LastPass
    'data-bwignore': 'true', // Bitwarden
    'data-form-type': 'other', // Dashlane
  }

  it.each(['plain-input', 'select', 'textarea'])('skins %s as a ds-control', (id) => {
    const { byId } = render()

    expect(byId(id).classList).toContain('ds-control')
  })

  it.each(['plain-input', 'select', 'textarea'])('opts %s out of every password manager', (id) => {
    const { byId } = render()

    for (const [attribute, value] of Object.entries(PASSWORD_MANAGER_OPT_OUTS)) {
      expect(byId(id).getAttribute(attribute)).toBe(value)
    }
  })

  it('adds the monospace modifier only when mono is set', () => {
    const { byId } = render()

    expect(byId('mono-input').classList).toContain('ds-control--mono')
    expect(byId('plain-input').classList).not.toContain('ds-control--mono')
    expect(byId('select').classList).not.toContain('ds-control--mono')
    expect(byId('textarea').classList).not.toContain('ds-control--mono')
  })

  it('follows the mono input when it changes', () => {
    const { fixture, host, byId } = render()
    expect(byId('toggled').classList).not.toContain('ds-control--mono')

    host.mono.set(true)
    fixture.detectChanges()

    expect(byId('toggled').classList).toContain('ds-control--mono')
  })

  it('has no aria-invalid and no aria-describedby by default, outside a field', () => {
    const { byId } = render()

    expect(byId('flagged').hasAttribute('aria-invalid')).toBe(false)
    expect(byId('flagged').hasAttribute('aria-describedby')).toBe(false)
    expect(byId('flagged').hasAttribute('aria-required')).toBe(false)
  })

  it('flags itself invalid and lists its describedBy ids outside a field', () => {
    const { fixture, host, byId } = render()

    host.invalid.set(true)
    host.describedBy.set('note error')
    fixture.detectChanges()

    expect(byId('flagged').getAttribute('aria-invalid')).toBe('true')
    expect(byId('flagged').getAttribute('aria-describedby')).toBe('note error')

    host.invalid.set(false)
    fixture.detectChanges()

    expect(byId('flagged').hasAttribute('aria-invalid')).toBe(false)
  })

  it('leaves a native control without the directive untouched', () => {
    const { byId } = render()
    const element = byId('not-a-control')

    expect(element.classList).not.toContain('ds-control')
    expect(element.hasAttribute('data-1p-ignore')).toBe(false)
  })
})
