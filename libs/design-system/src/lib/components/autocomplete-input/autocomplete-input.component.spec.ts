import { Component } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { Observable, of } from 'rxjs'
import { AutocompleteDataSource, AutocompleteItem } from './autocomplete-data-source'
import { AutocompleteInputComponent } from './autocomplete-input.component'

const ITEMS: AutocompleteItem[] = [
  { id: 'u1', name: 'Alice' },
  { id: 'u2', name: 'Alicia' },
]

@Component({
  imports: [AutocompleteInputComponent],
  template: `
    <ds-autocomplete-input
      [dataSource]="source"
      [placeholder]="placeholder"
      [label]="label"
      (itemSelected)="selected.push($event)"
    />
  `,
})
class HostComponent {
  placeholder = 'Add a member…'
  label = ''
  readonly selected: AutocompleteItem[] = []
  readonly source: AutocompleteDataSource = {
    search: (): Observable<AutocompleteItem[]> => of(ITEMS),
  }
}

describe('AutocompleteInputComponent', () => {
  beforeEach(() => jest.useFakeTimers())
  afterEach(() => jest.useRealTimers())

  function render(setup?: (host: HostComponent) => void) {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    const fixture = TestBed.createComponent(HostComponent)
    setup?.(fixture.componentInstance)
    fixture.detectChanges()
    const input = (fixture.nativeElement as HTMLElement).querySelector<HTMLInputElement>('input')!
    return { fixture, host: fixture.componentInstance, input }
  }

  it('draws its input as a ds-control', () => {
    const { input } = render()

    expect(input.classList).toContain('ds-control')
  })

  it('names the input with its label, else its placeholder', () => {
    expect(render().input.getAttribute('aria-label')).toBe('Add a member…')

    TestBed.resetTestingModule()
    const { input } = render((host) => (host.label = 'Add a member'))

    expect(input.getAttribute('aria-label')).toBe('Add a member')
  })

  it('selects the highlighted suggestion with ArrowDown then Enter', () => {
    const { fixture, host, input } = render()

    input.value = 'ali'
    input.dispatchEvent(new Event('input'))
    jest.advanceTimersByTime(250)
    fixture.detectChanges()
    input.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown' }))
    fixture.detectChanges()
    input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter' }))
    fixture.detectChanges()

    expect(host.selected).toEqual([ITEMS[0]])
  })
})
