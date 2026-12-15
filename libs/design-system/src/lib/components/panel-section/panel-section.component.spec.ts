import { Component, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { PanelSectionComponent } from './panel-section.component'

@Component({
  standalone: true,
  imports: [PanelSectionComponent],
  template: `
    <ds-panel-section heading="Members" [hint]="hint()">
      <button panelSectionActions class="action">act</button>
      <p class="content">body</p>
    </ds-panel-section>
  `,
})
class HostComponent {
  readonly hint = signal('')
}

describe('PanelSectionComponent', () => {
  function setup() {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    const fixture = TestBed.createComponent(HostComponent)
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    return { fixture, host: fixture.componentInstance, el }
  }

  it('renders the heading in a focusable h3', () => {
    const { el } = setup()
    const title = el.querySelector('h3.ds-panel-section__title')!
    expect(title.textContent?.trim()).toBe('Members')
    expect(title.getAttribute('tabindex')).toBe('-1')
  })

  it('shows the hint only when set', () => {
    const { fixture, host, el } = setup()
    expect(el.querySelector('.ds-panel-section__hint')).toBeNull()
    host.hint.set('ADMIN or MEMBER')
    fixture.detectChanges()
    expect(el.querySelector('.ds-panel-section__hint')?.textContent?.trim()).toBe('ADMIN or MEMBER')
  })

  it('projects panelSectionActions in the actions area', () => {
    const { el } = setup()
    expect(el.querySelector('.ds-panel-section__actions .action')).not.toBeNull()
  })

  it('projects the default content after the header', () => {
    const { el } = setup()
    const section = el.querySelector('ds-panel-section')!
    const content = section.querySelector('.content')!
    expect(content.parentElement).toBe(section)
    expect(section.firstElementChild!.classList).toContain('ds-panel-section__header')
    expect(section.querySelector('.ds-panel-section__header .content')).toBeNull()
  })
})
