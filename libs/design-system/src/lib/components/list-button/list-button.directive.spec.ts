import { Component, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { ListButtonDirective } from './list-button.directive'

@Component({
  imports: [ListButtonDirective],
  template: `
    <button id="button" dsListButton [current]="current()">Namespace</button>
    <a id="link" dsListButton href="#">Link</a>
  `,
})
class HostComponent {
  readonly current = signal(false)
}

describe('ListButtonDirective', () => {
  function setup() {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    const fixture = TestBed.createComponent(HostComponent)
    fixture.detectChanges()
    const el = (selector: string) => (fixture.nativeElement as HTMLElement).querySelector<HTMLElement>(selector)!
    return { fixture, host: fixture.componentInstance, el }
  }

  afterEach(() => TestBed.resetTestingModule())

  it('wears the list button look and stays in the Tab order', () => {
    const { el } = setup()

    expect(el('#button').classList).toContain('ds-list-button')
    expect(el('#button').hasAttribute('tabindex')).toBe(false)
  })

  it('has type=button on a button and no type on a link', () => {
    const { el } = setup()

    expect(el('#button').getAttribute('type')).toBe('button')
    expect(el('#link').hasAttribute('type')).toBe(false)
  })

  it('marks the entry in use with aria-current and the current class, only while current', () => {
    const { fixture, host, el } = setup()
    expect(el('#button').hasAttribute('aria-current')).toBe(false)
    expect(el('#button').classList).not.toContain('ds-list-button--current')

    host.current.set(true)
    fixture.detectChanges()

    expect(el('#button').getAttribute('aria-current')).toBe('true')
    expect(el('#button').classList).toContain('ds-list-button--current')

    host.current.set(false)
    fixture.detectChanges()

    expect(el('#button').hasAttribute('aria-current')).toBe(false)
    expect(el('#button').classList).not.toContain('ds-list-button--current')
  })
})
