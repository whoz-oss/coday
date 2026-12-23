import { Component, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { FieldsetComponent } from './fieldset.component'

@Component({
  imports: [FieldsetComponent],
  template: `
    <ds-fieldset id="boxed" legend="Boxed" [disabled]="disabled()">
      <input id="boxed-input" type="text" />
    </ds-fieldset>
    <ds-fieldset id="plain" legend="Visibility" variant="plain">
      <input id="plain-input" type="radio" />
    </ds-fieldset>
  `,
})
class HostComponent {
  readonly disabled = signal(false)
}

describe('FieldsetComponent', () => {
  function render() {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    const fixture = TestBed.createComponent(HostComponent)
    fixture.detectChanges()
    const root = fixture.nativeElement as HTMLElement
    const byId = (id: string) => root.querySelector<HTMLElement>(`#${id}`)!
    return { fixture, host: fixture.componentInstance, byId }
  }

  it('names the group with its legend', () => {
    const { byId } = render()

    expect(byId('boxed').querySelector('legend')?.textContent?.trim()).toBe('Boxed')
  })

  it('disables the projected controls when disabled', () => {
    const { fixture, host, byId } = render()
    const input = byId('boxed-input') as HTMLInputElement
    expect(input.matches(':disabled')).toBe(false)

    host.disabled.set(true)
    fixture.detectChanges()

    expect(byId('boxed').querySelector('fieldset')?.hasAttribute('disabled')).toBe(true)
  })

  it('adds the plain modifier only for the plain variant', () => {
    const { byId } = render()

    expect(byId('plain').querySelector('fieldset')?.classList).toContain('ds-fieldset--plain')
    expect(byId('boxed').querySelector('fieldset')?.classList).not.toContain('ds-fieldset--plain')
  })
})
