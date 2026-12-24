import { ComponentFixture, TestBed } from '@angular/core/testing'
import { TableFilterComponent } from './table-filter.component'

describe('TableFilterComponent', () => {
  let fixture: ComponentFixture<TableFilterComponent>
  let emitted: string[]

  beforeEach(() => {
    TestBed.configureTestingModule({ imports: [TableFilterComponent] })
    fixture = TestBed.createComponent(TableFilterComponent)
    emitted = []
    fixture.componentInstance.queryChange.subscribe((value) => emitted.push(value))
    fixture.detectChanges()
  })

  const root = () => fixture.nativeElement as HTMLElement
  const input = () => root().querySelector<HTMLInputElement>('.table-filter__input')!
  const clearButton = () => root().querySelector<HTMLButtonElement>('button')

  it('names the input with the label', () => {
    expect(input().getAttribute('aria-label')).toBe('Filter list')

    fixture.componentRef.setInput('label', 'Filter users')
    fixture.detectChanges()

    expect(input().getAttribute('aria-label')).toBe('Filter users')
  })

  it('is a design-system search control', () => {
    expect(input().classList).toContain('ds-control')
    expect(input().classList).toContain('ds-control--search')
  })

  it('emits queryChange while typing', () => {
    input().value = 'abc'
    input().dispatchEvent(new Event('input'))

    expect(emitted).toEqual(['abc'])
  })

  it('offers a Clear filter button only with a query, which emits an empty query', () => {
    expect(clearButton()).toBeNull()

    fixture.componentRef.setInput('query', 'abc')
    fixture.detectChanges()
    expect(clearButton()?.getAttribute('aria-label')).toBe('Clear filter')

    clearButton()!.click()

    expect(emitted).toEqual([''])
  })
})
