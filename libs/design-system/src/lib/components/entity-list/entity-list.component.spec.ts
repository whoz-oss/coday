import { ComponentFixture, TestBed } from '@angular/core/testing'
import { EntityListComponent } from './entity-list.component'

describe('EntityListComponent search', () => {
  let fixture: ComponentFixture<EntityListComponent>

  beforeEach(() => {
    TestBed.configureTestingModule({ imports: [EntityListComponent] })
    fixture = TestBed.createComponent(EntityListComponent)
    fixture.componentRef.setInput('title', 'Things')
    fixture.detectChanges()
  })

  const root = () => fixture.nativeElement as HTMLElement
  const input = () => root().querySelector<HTMLInputElement>('input[type="search"]')!
  const clearButton = () => root().querySelector<HTMLButtonElement>('.entity-list__search-clear')

  function type(value: string): void {
    const el = input()
    el.value = value
    el.dispatchEvent(new Event('input'))
    fixture.detectChanges()
  }

  it('names the search input, never by the placeholder alone', () => {
    expect(input().getAttribute('aria-label')).toBe('Filter list')

    fixture.componentRef.setInput('searchLabel', 'Filter agents')
    fixture.detectChanges()

    expect(input().getAttribute('aria-label')).toBe('Filter agents')
  })

  it('draws the search input with the design-system field', () => {
    expect(root().querySelector('ds-search-field')).not.toBeNull()
    expect(input().classList).toContain('ds-control')
    expect(input().classList).toContain('ds-control--search')
  })

  it('emits searchChanged while typing', () => {
    const emitted: string[] = []
    fixture.componentInstance.searchChanged.subscribe((value) => emitted.push(value))

    type('abc')

    expect(emitted).toEqual(['abc'])
  })

  it('shows the clear button only with a query, and clears it', () => {
    const emitted: string[] = []
    fixture.componentInstance.searchChanged.subscribe((value) => emitted.push(value))
    expect(clearButton()).toBeNull()

    type('abc')
    expect(clearButton()).not.toBeNull()

    clearButton()!.click()
    fixture.detectChanges()

    expect(input().value).toBe('')
    expect(clearButton()).toBeNull()
    expect(emitted).toEqual(['abc', ''])
  })

  it('clears the query on Escape', () => {
    const emitted: string[] = []
    fixture.componentInstance.searchChanged.subscribe((value) => emitted.push(value))
    type('abc')

    input().dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    fixture.detectChanges()

    expect(input().value).toBe('')
    expect(emitted).toEqual(['abc', ''])
  })
})
