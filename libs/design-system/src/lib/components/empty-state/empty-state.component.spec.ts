import { Component } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { EmptyStateComponent } from './empty-state.component'

@Component({
  standalone: true,
  imports: [EmptyStateComponent],
  template: `
    <ds-empty-state [icon]="icon" [heading]="heading" [hint]="hint" [tone]="tone" [compact]="compact">
      @if (withAction) {
        <button type="button">Retry</button>
      }
    </ds-empty-state>
  `,
})
class HostComponent {
  icon: string | undefined = undefined
  heading = 'Nothing here'
  hint: string | undefined = undefined
  tone: 'neutral' | 'error' = 'neutral'
  compact = false
  withAction = false
}

describe('EmptyStateComponent', () => {
  function render(patch: Partial<HostComponent> = {}) {
    const fixture = TestBed.createComponent(HostComponent)
    Object.assign(fixture.componentInstance, patch)
    fixture.detectChanges()
    const host = fixture.nativeElement.querySelector('ds-empty-state') as HTMLElement
    const root = host.querySelector('.ds-empty-state') as HTMLElement
    return { fixture, host, root }
  }

  beforeEach(() => TestBed.configureTestingModule({ imports: [HostComponent] }))

  it('renders the heading, the hint and the icon', () => {
    const { root } = render({ heading: 'No keys', hint: 'Add one.', icon: 'key' })
    expect(root.querySelector('.ds-empty-state__title')?.textContent?.trim()).toBe('No keys')
    expect(root.querySelector('.ds-empty-state__hint')?.textContent?.trim()).toBe('Add one.')
    const icon = root.querySelector('mat-icon')
    expect(icon?.textContent?.trim()).toBe('key')
    expect(icon?.getAttribute('aria-hidden')).toBe('true')
  })

  it('renders neither hint nor icon when none is given', () => {
    const { root } = render()
    expect(root.querySelector('.ds-empty-state__hint')).toBeNull()
    expect(root.querySelector('mat-icon')).toBeNull()
  })

  it('is a status by default', () => {
    const { root } = render()
    expect(root.getAttribute('role')).toBe('status')
    expect(root.classList.contains('ds-empty-state--error')).toBe(false)
  })

  it('is an alert with the error class for tone error', () => {
    const { root } = render({ tone: 'error' })
    expect(root.getAttribute('role')).toBe('alert')
    expect(root.classList.contains('ds-empty-state--error')).toBe(true)
  })

  it('adds the compact class only when asked', () => {
    expect(render({ compact: true }).root.classList.contains('ds-empty-state--compact')).toBe(true)
    expect(render({ compact: false }).root.classList.contains('ds-empty-state--compact')).toBe(false)
  })

  it('projects an action', () => {
    const { root } = render({ withAction: true })
    expect(root.querySelector('.ds-empty-state__actions button')?.textContent?.trim()).toBe('Retry')
  })

  it('puts no title attribute (native tooltip) on the host', () => {
    expect(render({ heading: 'No keys' }).host.hasAttribute('title')).toBe(false)
  })
})
