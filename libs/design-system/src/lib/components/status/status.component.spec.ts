import { Component } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { DsStatusTone, StatusComponent } from './status.component'

const TONES: DsStatusTone[] = ['running', 'waiting', 'blocked', 'failed', 'success', 'paused', 'neutral']

@Component({
  standalone: true,
  imports: [StatusComponent],
  template: `
    <ds-status [tone]="tone" [icon]="icon" [spin]="spin" [size]="size" class="consumer" data-probe="yes"
      >Label</ds-status
    >
  `,
})
class HostComponent {
  tone: DsStatusTone = 'neutral'
  icon: string | undefined = undefined
  spin = false
  size: 'md' | 'sm' = 'md'
}

describe('StatusComponent', () => {
  function render(patch: Partial<HostComponent> = {}) {
    const fixture = TestBed.createComponent(HostComponent)
    Object.assign(fixture.componentInstance, patch)
    fixture.detectChanges()
    const host = fixture.nativeElement.querySelector('ds-status') as HTMLElement
    return { fixture, host }
  }

  beforeEach(() => TestBed.configureTestingModule({ imports: [HostComponent] }))

  it.each(TONES)('puts ds-status and ds-status--%s on the host', (tone) => {
    const { host } = render({ tone })
    expect(host.classList.contains('ds-status')).toBe(true)
    expect(host.classList.contains(`ds-status--${tone}`)).toBe(true)
  })

  it('projects the label', () => {
    const { host } = render()
    expect(host.querySelector('.ds-status__label')?.textContent?.trim()).toBe('Label')
  })

  it('renders no icon when none is given', () => {
    const { host } = render()
    expect(host.querySelector('mat-icon')).toBeNull()
  })

  it('renders a decorative icon with the given ligature', () => {
    const { host } = render({ icon: 'check_circle' })
    const icon = host.querySelector('mat-icon')
    expect(icon?.textContent?.trim()).toBe('check_circle')
    expect(icon?.getAttribute('aria-hidden')).toBe('true')
    expect(icon?.classList.contains('ds-status__icon--spin')).toBe(false)
  })

  it('spins the icon only when asked', () => {
    const { host } = render({ icon: 'progress_activity', spin: true })
    expect(host.querySelector('mat-icon')?.classList.contains('ds-status__icon--spin')).toBe(true)
  })

  it('adds ds-status--sm for the small size only', () => {
    expect(render({ size: 'sm' }).host.classList.contains('ds-status--sm')).toBe(true)
    expect(render({ size: 'md' }).host.classList.contains('ds-status--sm')).toBe(false)
  })

  it('keeps the static class and the data attribute of the consumer on the host', () => {
    const { host } = render({ tone: 'failed' })
    expect(host.classList.contains('consumer')).toBe(true)
    expect(host.getAttribute('data-probe')).toBe('yes')
  })
})
