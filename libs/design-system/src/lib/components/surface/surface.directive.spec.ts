import { Component } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { SurfaceDirective } from './surface.directive'

@Component({
  standalone: true,
  imports: [SurfaceDirective],
  template: `<section dsSurface class="x">content</section>`,
})
class HostComponent {}

describe('SurfaceDirective', () => {
  function setup() {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    const fixture = TestBed.createComponent(HostComponent)
    fixture.detectChanges()
    return (fixture.nativeElement as HTMLElement).querySelector('section')!
  }

  it('puts the ds-surface class on the host and keeps the classes of the host', () => {
    const section = setup()
    expect(section.classList).toContain('ds-surface')
    expect(section.classList).toContain('x')
  })

  it('adds no role and no tabindex: the element keeps its own semantics', () => {
    const section = setup()
    expect(section.hasAttribute('role')).toBe(false)
    expect(section.hasAttribute('tabindex')).toBe(false)
  })
})
