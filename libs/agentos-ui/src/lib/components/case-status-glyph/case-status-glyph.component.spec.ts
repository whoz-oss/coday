import { ComponentRef, createComponent, EnvironmentInjector } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { CaseStatusGlyphComponent } from './case-status-glyph.component'

describe('CaseStatusGlyphComponent', () => {
  afterEach(() => TestBed.resetTestingModule())

  function glyph(
    status: string,
    appearance?: 'icon' | 'marker'
  ): { ref: ComponentRef<CaseStatusGlyphComponent>; el: HTMLElement } {
    const ref = createComponent(CaseStatusGlyphComponent, { environmentInjector: TestBed.inject(EnvironmentInjector) })
    ref.setInput('status', status)
    if (appearance) ref.setInput('appearance', appearance)
    ref.changeDetectorRef.detectChanges()
    return { ref, el: ref.location.nativeElement as HTMLElement }
  }

  it('draws the full icons by default, and does not take the marker class', () => {
    const { el } = glyph('RUNNING')

    expect(el.classList).not.toContain('is-marker')
    expect(el.querySelector('circle[opacity="0.25"]')).not.toBeNull()
  })

  it('draws the marker of a running case as a ring with a spinning arc, with no fill', () => {
    const { el } = glyph('RUNNING', 'marker')

    expect(el.classList).toContain('is-marker')
    expect(el.querySelector('path.arc')).not.toBeNull()
    expect(el.querySelector('circle[fill]')).toBeNull()
  })

  it('draws the marker of a waiting case as two rings, the second one pulsing', () => {
    const { el } = glyph('PENDING', 'marker')

    expect(el.querySelectorAll('circle')).toHaveLength(2)
    expect(el.querySelector('circle.ring')).not.toBeNull()
  })

  it('draws the marker of a failed case as a square with an exclamation mark, not a disc', () => {
    const { el } = glyph('ERROR', 'marker')

    expect(el.querySelector('rect')).not.toBeNull()
    expect(el.querySelector('line')).not.toBeNull()
  })

  it('draws the marker of a stopped case as a ring with a bar', () => {
    const { el } = glyph('KILLED', 'marker')

    expect(el.querySelector('circle')).not.toBeNull()
    expect(el.querySelector('rect')).not.toBeNull()
  })

  it('draws nothing for an idle case as a marker: it has no marker', () => {
    const { el } = glyph('IDLE', 'marker')

    expect(el.querySelector('svg')!.children).toHaveLength(0)
  })
})
