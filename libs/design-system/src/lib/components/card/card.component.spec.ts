import { Component, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { CardComponent } from './card.component'

@Component({
  standalone: true,
  imports: [CardComponent],
  template: `<ds-card [heading]="heading()"><p class="content">body</p></ds-card>`,
})
class HostComponent {
  readonly heading = signal('Details')
}

describe('CardComponent', () => {
  function setup() {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    const fixture = TestBed.createComponent(HostComponent)
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    return { fixture, host: fixture.componentInstance, el }
  }

  it('draws the shared surface on its host', () => {
    const { el } = setup()
    expect(el.querySelector('ds-card')!.classList).toContain('ds-surface')
  })

  it('renders the heading in an h3 only when it is set', () => {
    const { fixture, host, el } = setup()
    expect(el.querySelector('h3.ds-card__heading')?.textContent).toContain('Details')
    host.heading.set('')
    fixture.detectChanges()
    expect(el.querySelector('.ds-card__heading')).toBeNull()
  })

  it('projects its content', () => {
    const { el } = setup()
    expect(el.querySelector('ds-card .content')).not.toBeNull()
  })
})
