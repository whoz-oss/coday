import { Component } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { SurfaceDirective } from './surface.directive'

@Component({
  imports: [SurfaceDirective],
  template: `
    <section dsSurface class="x" id="plain">content</section>
    <div dsSurface="" id="empty">empty</div>
    <div dsSurface="muted" id="muted">muted</div>
    <button dsSurface="interactive" type="button" id="interactive">interactive</button>
    <article dsSurface dsSurfaceEdge id="edge">edge</article>
  `,
})
class HostComponent {}

describe('SurfaceDirective', () => {
  function setup() {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    const fixture = TestBed.createComponent(HostComponent)
    fixture.detectChanges()
    const root = fixture.nativeElement as HTMLElement
    return (selector: string) => root.querySelector<HTMLElement>(selector)!
  }

  it('puts the ds-surface class on the host and keeps the classes of the host', () => {
    const section = setup()('section')
    expect(section.classList).toContain('ds-surface')
    expect(section.classList).toContain('x')
    expect(section.classList).not.toContain('ds-surface--muted')
    expect(section.classList).not.toContain('ds-surface--interactive')
    expect(section.classList).not.toContain('ds-surface--edge')
  })

  it('adds no role and no tabindex: the element keeps its own semantics', () => {
    const query = setup()
    for (const id of ['#plain', '#muted', '#interactive', '#edge']) {
      expect(query(id).hasAttribute('role')).toBe(false)
      expect(query(id).hasAttribute('tabindex')).toBe(false)
    }
  })

  it('treats an empty dsSurface as the default variant', () => {
    const empty = setup()('#empty')
    expect(empty.classList).toContain('ds-surface')
    expect(empty.classList).not.toContain('ds-surface--muted')
    expect(empty.classList).not.toContain('ds-surface--interactive')
  })

  it('adds the muted modifier', () => {
    const muted = setup()('#muted')
    expect(muted.classList).toContain('ds-surface')
    expect(muted.classList).toContain('ds-surface--muted')
  })

  it('adds the interactive modifier', () => {
    const button = setup()('#interactive')
    expect(button.classList).toContain('ds-surface')
    expect(button.classList).toContain('ds-surface--interactive')
  })

  it('adds the edge modifier with dsSurfaceEdge', () => {
    const edge = setup()('#edge')
    expect(edge.classList).toContain('ds-surface')
    expect(edge.classList).toContain('ds-surface--edge')
  })
})
