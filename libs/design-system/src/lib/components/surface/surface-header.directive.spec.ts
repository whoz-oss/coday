import { Component } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { SurfaceHeaderDirective } from './surface-header.directive'

@Component({
  imports: [SurfaceHeaderDirective],
  template: `<header dsSurfaceHeader class="head"><h2>Title</h2></header>`,
})
class HostComponent {}

describe('SurfaceHeaderDirective', () => {
  function setup() {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    const fixture = TestBed.createComponent(HostComponent)
    fixture.detectChanges()
    return (fixture.nativeElement as HTMLElement).querySelector('header')!
  }

  it('puts the ds-surface-header class on the host and keeps the classes of the host', () => {
    const header = setup()
    expect(header.classList).toContain('ds-surface-header')
    expect(header.classList).toContain('head')
  })

  it('adds no role and no tabindex', () => {
    const header = setup()
    expect(header.hasAttribute('role')).toBe(false)
    expect(header.hasAttribute('tabindex')).toBe(false)
  })
})
