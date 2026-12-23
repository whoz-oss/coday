import { Component, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { JsonSchemaFormComponent } from './json-schema-form.component'
import { JsonSchemaObject } from './json-schema.model'

@Component({
  imports: [JsonSchemaFormComponent],
  template: `<ds-json-schema-form [schema]="schema()" (valueChange)="emitted.push($event)" />`,
})
class HostComponent {
  readonly schema = signal<JsonSchemaObject | null>(null)
  readonly emitted: Array<Record<string, unknown> | null> = []
}

describe('JsonSchemaFieldComponent (through ds-json-schema-form)', () => {
  function render(schema: JsonSchemaObject) {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    const fixture = TestBed.createComponent(HostComponent)
    fixture.componentInstance.schema.set(schema)
    fixture.detectChanges()
    const root = fixture.nativeElement as HTMLElement
    const last = () => fixture.componentInstance.emitted.at(-1)
    return { fixture, root, last }
  }

  it('links the label of a string field to its input and marks it required', () => {
    const { root } = render({
      type: 'object',
      required: ['name'],
      properties: { name: { type: 'string', title: 'Name', description: 'Shown in the list.' } },
    })

    const input = root.querySelector<HTMLInputElement>('input.ds-control')!
    const label = root.querySelector<HTMLLabelElement>('label.ds-field__label')!
    expect(label.htmlFor).toBe(input.id)
    expect(input.getAttribute('aria-required')).toBe('true')
    expect(input.getAttribute('aria-describedby')).toBe(root.querySelector('.ds-hint')!.id)
  })

  it('renders a boolean as one checkbox row and emits its value', () => {
    const { fixture, root, last } = render({
      type: 'object',
      properties: { enabled: { type: 'boolean', title: 'Enabled' } },
    })

    expect(root.querySelectorAll('label.ds-check')).toHaveLength(1)
    expect(root.querySelectorAll('.ds-field__label')).toHaveLength(0)
    const checkbox = root.querySelector<HTMLInputElement>('label.ds-check input[type="checkbox"]')!

    checkbox.checked = true
    checkbox.dispatchEvent(new Event('change'))
    fixture.detectChanges()

    expect(last()).toEqual({ enabled: true })
  })

  it('renders an enum as a ds-control select and emits the chosen value', () => {
    const { fixture, root, last } = render({
      type: 'object',
      properties: { mode: { type: 'string', title: 'Mode', enum: ['fast', 'safe'] } },
    })
    const select = root.querySelector<HTMLSelectElement>('select.ds-control')!

    select.value = 'safe'
    select.dispatchEvent(new Event('change'))
    fixture.detectChanges()

    expect(last()).toEqual({ mode: 'safe' })
  })

  it('renders a multi-enum as a labelled group and emits the values in enum order', () => {
    const { fixture, root, last } = render({
      type: 'object',
      properties: { scopes: { type: 'array', title: 'Scopes', items: { type: 'string', enum: ['a', 'b', 'c'] } } },
    })
    const group = root.querySelector<HTMLElement>('ds-form-field[role="group"]')!
    expect(group.getAttribute('aria-labelledby')).toBe(group.querySelector('.ds-field__label')!.id)
    const boxes = Array.from(root.querySelectorAll<HTMLInputElement>('label.ds-check input[type="checkbox"]'))
    expect(boxes).toHaveLength(3)

    for (const index of [2, 0]) {
      boxes[index]!.checked = true
      boxes[index]!.dispatchEvent(new Event('change'))
      fixture.detectChanges()
    }

    expect(last()).toEqual({ scopes: ['a', 'c'] })
  })

  it('flags a duplicated array item as invalid', () => {
    const { fixture, root } = render({
      type: 'object',
      properties: { tags: { type: 'array', title: 'Tags', uniqueItems: true, items: { type: 'string' } } },
    })
    const add = root.querySelector<HTMLButtonElement>('button.ds-json-field__array-add')!
    add.click()
    add.click()
    fixture.detectChanges()
    const inputs = Array.from(root.querySelectorAll<HTMLInputElement>('input.ds-control'))

    for (const input of inputs) {
      input.value = 'same'
      input.dispatchEvent(new Event('input'))
    }
    fixture.detectChanges()

    expect(inputs.map((input) => input.getAttribute('aria-invalid'))).toEqual(['true', 'true'])
  })
})
