import { Component, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { SidePanelComponent } from './side-panel.component'

@Component({
  standalone: true,
  imports: [SidePanelComponent],
  template: `
    <ds-side-panel
      [header]="header()"
      [icon]="icon()"
      heading="Participants"
      closeLabel="Close participants panel"
      (closed)="closedCount = closedCount + 1"
    >
      <p class="content">body</p>
      @if (withFooter()) {
        <div panelFooter class="footer-content">footer</div>
      }
    </ds-side-panel>
  `,
})
class HostComponent {
  readonly header = signal(true)
  readonly icon = signal('group')
  readonly withFooter = signal(true)
  closedCount = 0
}

describe('SidePanelComponent', () => {
  function setup() {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    const fixture = TestBed.createComponent(HostComponent)
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    return { fixture, host: fixture.componentInstance, el }
  }

  it('renders the heading in an h2, with its icon', () => {
    const { el } = setup()
    const title = el.querySelector('h2.ds-side-panel__title')!
    expect(title.textContent).toContain('Participants')
    expect(title.querySelector('.material-symbols-outlined')?.textContent?.trim()).toBe('group')
  })

  it('renders no icon when none is given', () => {
    const { fixture, host, el } = setup()
    host.icon.set('')
    fixture.detectChanges()
    expect(el.querySelector('.ds-side-panel__title .material-symbols-outlined')).toBeNull()
  })

  it('emits closed when the close button is clicked', () => {
    const { fixture, host, el } = setup()
    el.querySelector<HTMLButtonElement>('ds-icon-button button[title="Close participants panel"]')!.click()
    fixture.detectChanges()
    expect(host.closedCount).toBe(1)
  })

  it('renders no header when header is false', () => {
    const { fixture, host, el } = setup()
    host.header.set(false)
    fixture.detectChanges()
    expect(el.querySelector('.ds-side-panel__header')).toBeNull()
  })

  it('projects the default content in the body', () => {
    const { el } = setup()
    expect(el.querySelector('.ds-side-panel__body .content')).not.toBeNull()
  })

  it('projects a panelFooter element in the footer, and leaves the footer empty without one', () => {
    const { fixture, host, el } = setup()
    expect(el.querySelector('.ds-side-panel__footer .footer-content')).not.toBeNull()
    host.withFooter.set(false)
    fixture.detectChanges()
    expect(el.querySelector('.ds-side-panel__footer')!.children.length).toBe(0)
  })

  it('has no title attribute on the host, so no native tooltip covers the panel', () => {
    const { el } = setup()
    expect(el.querySelector('ds-side-panel')!.hasAttribute('title')).toBe(false)
  })

  it('adds no dialog role, no aria-modal and no tabindex: a frame is never modal', () => {
    const { el } = setup()
    for (const node of [el.querySelector('ds-side-panel')!, el.querySelector('.ds-side-panel__header')!]) {
      expect(node.hasAttribute('role')).toBe(false)
      expect(node.hasAttribute('aria-modal')).toBe(false)
      expect(node.hasAttribute('tabindex')).toBe(false)
    }
  })
})
