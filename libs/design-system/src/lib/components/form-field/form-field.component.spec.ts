import { Component, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { ControlDirective } from '../control/control.directive'
import { FormFieldComponent } from './form-field.component'

@Component({
  imports: [FormFieldComponent, ControlDirective],
  template: `
    <ds-form-field
      id="field"
      label="Name"
      controlId="name"
      [required]="required()"
      [hint]="hint()"
      [error]="error()"
      [hintId]="hintId()"
      [errorId]="errorId()"
    >
      <input dsControl id="name" [describedBy]="extra()" [invalid]="forcedInvalid()" />
    </ds-form-field>

    <ds-form-field id="group" label="Headers">
      <input dsControl id="group-input" />
    </ds-form-field>

    <ds-form-field id="unlabelled">
      <input dsControl id="unlabelled-input" />
    </ds-form-field>

    <input dsControl id="outside" />
  `,
})
class HostComponent {
  readonly required = signal(false)
  readonly hint = signal<string | null>(null)
  readonly error = signal<string | null>(null)
  readonly hintId = signal('')
  readonly errorId = signal('')
  readonly extra = signal<string | null>(null)
  readonly forcedInvalid = signal<boolean | undefined>(undefined)
}

describe('FormFieldComponent', () => {
  function render() {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    const fixture = TestBed.createComponent(HostComponent)
    fixture.detectChanges()
    const root = fixture.nativeElement as HTMLElement
    const byId = (id: string) => root.querySelector<HTMLElement>(`#${id}`)!
    const update = (change: (host: HostComponent) => void) => {
      change(fixture.componentInstance)
      fixture.detectChanges()
    }
    return { fixture, root, byId, update }
  }

  it('targets the control with the label (for = controlId)', () => {
    const { byId } = render()

    expect(byId('field').querySelector('label')?.getAttribute('for')).toBe('name')
  })

  it('marks a required field: asterisk hidden from assistive technologies, aria-required on the control', () => {
    const { byId, update } = render()
    expect(byId('name').hasAttribute('aria-required')).toBe(false)

    update((host) => host.required.set(true))

    expect(byId('field').querySelector('.ds-field__required')?.getAttribute('aria-hidden')).toBe('true')
    expect(byId('name').getAttribute('aria-required')).toBe('true')
  })

  it('describes the control by the hint with an id of its own when none is given', () => {
    const { byId, update } = render()
    expect(byId('name').hasAttribute('aria-describedby')).toBe(false)

    update((host) => host.hint.set('Shown in the list.'))

    const hint = byId('field').querySelector('.ds-hint')!
    expect(hint.id).toBeTruthy()
    expect(byId('name').getAttribute('aria-describedby')).toBe(hint.id)
  })

  it('adds the error to the description and flags the control invalid while an error is shown', () => {
    const { byId, update } = render()
    update((host) => host.hint.set('Shown in the list.'))
    const hint = byId('field').querySelector('.ds-hint')!

    update((host) => host.error.set('Name is required.'))

    const error = byId('field').querySelector('.ds-error')!
    expect(error.getAttribute('role')).toBe('alert')
    expect(byId('name').getAttribute('aria-describedby')).toBe(`${hint.id} ${error.id}`)
    expect(byId('name').getAttribute('aria-invalid')).toBe('true')

    update((host) => host.error.set(null))

    expect(byId('name').getAttribute('aria-describedby')).toBe(hint.id)
    expect(byId('name').hasAttribute('aria-invalid')).toBe(false)
  })

  it('uses the hintId and errorId it is given', () => {
    const { byId, update } = render()

    update((host) => {
      host.hint.set('Hint')
      host.error.set('Error')
      host.hintId.set('name-hint')
      host.errorId.set('name-error')
    })

    expect(byId('name-hint').classList).toContain('ds-hint')
    expect(byId('name-error').classList).toContain('ds-error')
    expect(byId('name').getAttribute('aria-describedby')).toBe('name-hint name-error')
  })

  it('appends the describedBy ids of the control to the ones of the field', () => {
    const { byId, update } = render()

    update((host) => {
      host.hint.set('Hint')
      host.hintId.set('name-hint')
      host.extra.set('projected-note')
    })

    expect(byId('name').getAttribute('aria-describedby')).toBe('name-hint projected-note')
  })

  it('lets the control force the invalid state without an error', () => {
    const { byId, update } = render()

    update((host) => host.forcedInvalid.set(true))

    expect(byId('name').getAttribute('aria-invalid')).toBe('true')
  })

  it('turns a label without controlId into a labelled group', () => {
    const { byId } = render()
    const group = byId('group')
    const label = group.querySelector('.ds-field__label')!

    expect(label.tagName).toBe('SPAN')
    expect(group.getAttribute('role')).toBe('group')
    expect(group.getAttribute('aria-labelledby')).toBe(label.id)
  })

  it('is neither a group nor labelled when it has no label, nor when the label has a control', () => {
    const { byId } = render()

    expect(byId('unlabelled').hasAttribute('role')).toBe(false)
    expect(byId('unlabelled').hasAttribute('aria-labelledby')).toBe(false)
    expect(byId('field').hasAttribute('role')).toBe(false)
  })

  it('leaves a control outside any field without these attributes', () => {
    const { byId } = render()

    for (const attribute of ['aria-describedby', 'aria-invalid', 'aria-required']) {
      expect(byId('outside').hasAttribute(attribute)).toBe(false)
    }
  })
})
