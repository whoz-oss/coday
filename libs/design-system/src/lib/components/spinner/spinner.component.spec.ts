import { Component } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { SpinnerComponent, SpinnerSize } from './spinner.component'

@Component({
  standalone: true,
  imports: [SpinnerComponent],
  template: `<ds-spinner [size]="size" [label]="label" [showLabel]="showLabel" [decorative]="decorative" />`,
})
class HostComponent {
  size: SpinnerSize = 'md'
  label = 'Loading things'
  showLabel = false
  decorative = false
}

describe('SpinnerComponent', () => {
  function render(patch: Partial<HostComponent> = {}) {
    const fixture = TestBed.createComponent(HostComponent)
    Object.assign(fixture.componentInstance, patch)
    fixture.detectChanges()
    const root = fixture.nativeElement.querySelector('.ds-spinner') as HTMLElement
    return { fixture, root }
  }

  beforeEach(() => TestBed.configureTestingModule({ imports: [HostComponent] }))

  it('is a polite status named by its label by default', () => {
    const { root } = render()
    expect(root.getAttribute('role')).toBe('status')
    expect(root.getAttribute('aria-live')).toBe('polite')
    expect(root.getAttribute('aria-label')).toBe('Loading things')
    expect(root.querySelector('.ds-spinner__label')).toBeNull()
  })

  it('prints the label and drops the aria-label with showLabel', () => {
    const { root } = render({ showLabel: true })
    expect(root.querySelector('.ds-spinner__label')?.textContent?.trim()).toBe('Loading things')
    expect(root.hasAttribute('aria-label')).toBe(false)
    expect(root.getAttribute('role')).toBe('status')
  })

  it('is hidden from assistive technology when decorative', () => {
    const { root } = render({ decorative: true, showLabel: true })
    expect(root.hasAttribute('role')).toBe(false)
    expect(root.hasAttribute('aria-live')).toBe(false)
    expect(root.hasAttribute('aria-label')).toBe(false)
    expect(root.getAttribute('aria-hidden')).toBe('true')
    expect(root.querySelector('.ds-spinner__label')).toBeNull()
  })

  it.each(['sm', 'md', 'lg'] as SpinnerSize[])('has the %s size class', (size) => {
    expect(render({ size }).root.classList.contains(`ds-spinner--${size}`)).toBe(true)
  })
})
