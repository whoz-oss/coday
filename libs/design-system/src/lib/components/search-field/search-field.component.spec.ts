import { Component, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { ControlDirective } from '../control/control.directive'
import { SearchFieldComponent } from './search-field.component'

@Component({
  imports: [SearchFieldComponent, ControlDirective],
  template: `
    <ds-search-field id="field">
      <input dsControl id="inner" type="search" aria-label="Filter" (keydown.escape)="escapes = escapes + 1" />
      @if (query()) {
        <button type="button" id="clear" dsSearchFieldClear>x</button>
      }
    </ds-search-field>

    <input dsControl id="outer" />
  `,
})
class HostComponent {
  escapes = 0
  readonly query = signal('')
}

describe('SearchFieldComponent', () => {
  function render() {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    const fixture = TestBed.createComponent(HostComponent)
    fixture.detectChanges()
    const root = fixture.nativeElement as HTMLElement
    const byId = (id: string) => root.querySelector<HTMLElement>(`#${id}`)!
    return { fixture, root, byId }
  }

  it('tells the projected control it is a search control', () => {
    const { byId } = render()

    expect(byId('inner').classList).toContain('ds-control')
    expect(byId('inner').classList).toContain('ds-control--search')
  })

  it('leaves a control outside the field untouched', () => {
    const { byId } = render()

    expect(byId('outer').classList).toContain('ds-control')
    expect(byId('outer').classList).not.toContain('ds-control--search')
  })

  it('draws a decorative search icon', () => {
    const { byId } = render()
    const icon = byId('field').querySelector('.ds-search-field__icon')!

    expect(icon.getAttribute('aria-hidden')).toBe('true')
    expect(icon.textContent?.trim()).toBe('search')
  })

  it('keeps the accessible name of the input', () => {
    const { byId } = render()

    expect(byId('inner').getAttribute('aria-label')).toBe('Filter')
  })

  it('puts the clear button in the end slot, after the input', () => {
    const { fixture, byId } = render()
    expect(byId('clear')).toBeNull()

    fixture.componentInstance.query.set('abc')
    fixture.detectChanges()

    const clear = byId('clear')
    expect(clear.parentElement?.classList).toContain('ds-search-field__clear')
    expect(byId('field').querySelector('.ds-search-field__clear')).toBe(clear.parentElement)
    expect(byId('inner').compareDocumentPosition(clear) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  })

  it('lets the page own the keys: Escape on the projected input reaches its handler exactly once', () => {
    const { fixture, byId } = render()

    byId('inner').dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }))

    expect(fixture.componentInstance.escapes).toBe(1)
  })
})
