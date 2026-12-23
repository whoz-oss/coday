import { Component } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { NoticeComponent, NoticeTone } from './notice.component'

const TONES: NoticeTone[] = ['error', 'warning', 'success', 'info', 'neutral']

@Component({
  standalone: true,
  imports: [NoticeComponent],
  template: `
    <ds-notice
      [tone]="tone"
      [icon]="icon"
      [heading]="heading"
      [announce]="announce"
      id="probe"
      class="consumer"
      data-probe="yes"
    >
      text <span class="inline">x</span> text
      @if (withAction) {
        <button dsNoticeActions type="button">Retry</button>
      }
    </ds-notice>
  `,
})
class HostComponent {
  tone: NoticeTone = 'error'
  icon: string | undefined = undefined
  heading: string | undefined = undefined
  announce = true
  withAction = false
}

describe('NoticeComponent', () => {
  function render(patch: Partial<HostComponent> = {}) {
    const fixture = TestBed.createComponent(HostComponent)
    Object.assign(fixture.componentInstance, patch)
    fixture.detectChanges()
    const host = fixture.nativeElement.querySelector('ds-notice') as HTMLElement
    return { fixture, host }
  }

  beforeEach(() => TestBed.configureTestingModule({ imports: [HostComponent] }))

  it.each(TONES)('puts ds-notice and ds-notice--%s on the host', (tone) => {
    const { host } = render({ tone })
    expect(host.classList.contains('ds-notice')).toBe(true)
    expect(host.classList.contains(`ds-notice--${tone}`)).toBe(true)
  })

  it('announces an error as an alert', () => {
    expect(render({ tone: 'error' }).host.getAttribute('role')).toBe('alert')
  })

  it.each(TONES.filter((tone) => tone !== 'error'))('announces %s as a status', (tone) => {
    expect(render({ tone }).host.getAttribute('role')).toBe('status')
  })

  it.each(TONES)('has no role when announce is false (%s)', (tone) => {
    expect(render({ tone, announce: false }).host.hasAttribute('role')).toBe(false)
  })

  it('renders no icon when none is given', () => {
    expect(render().host.querySelector('mat-icon')).toBeNull()
  })

  it('renders a decorative icon with the given ligature', () => {
    const icon = render({ icon: 'cloud_off' }).host.querySelector('mat-icon')
    expect(icon?.textContent?.trim()).toBe('cloud_off')
    expect(icon?.getAttribute('aria-hidden')).toBe('true')
  })

  it('renders the heading as a title line, and none without heading', () => {
    expect(render().host.querySelector('.ds-notice__title')).toBeNull()
    expect(render({ heading: 'Careful' }).host.querySelector('.ds-notice__title')?.textContent?.trim()).toBe('Careful')
  })

  it('projects a dsNoticeActions element into the actions slot', () => {
    const { host } = render({ withAction: true })
    expect(host.querySelector('.ds-notice__actions button')?.textContent?.trim()).toBe('Retry')
    expect(host.querySelector('.ds-notice__content button')).toBeNull()
  })

  it('keeps the inline content in the content slot', () => {
    const content = render().host.querySelector('.ds-notice__content')
    expect(content?.querySelector('span.inline')?.textContent).toBe('x')
    expect(content?.textContent?.replace(/\s+/g, ' ').trim()).toBe('text x text')
  })

  it('keeps the id, the class and the data attribute of the consumer on the host', () => {
    const { host } = render()
    expect(host.id).toBe('probe')
    expect(host.classList.contains('consumer')).toBe(true)
    expect(host.getAttribute('data-probe')).toBe('yes')
  })
})
