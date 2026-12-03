import { Component, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { SliderComponent, SliderStep } from './slider.component'

const STEPS: SliderStep<string>[] = [
  { value: 'a', label: 'Alpha' },
  { value: 'b', label: 'Beta' },
  { value: 'c', label: 'Gamma' },
  { value: 'd', label: 'Delta' },
]

@Component({
  standalone: true,
  imports: [SliderComponent],
  template: `
    <ds-slider
      [steps]="steps"
      [value]="value()"
      [disabled]="disabled()"
      label="Level"
      unsetText="nothing"
      (valueChange)="changes.push($event)"
    />
  `,
})
class HostComponent {
  readonly steps = STEPS
  readonly value = signal<string | null>(null)
  readonly disabled = signal(false)
  readonly changes: string[] = []
}

describe('SliderComponent', () => {
  function setup(value: string | null = null, disabled = false) {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    const fixture = TestBed.createComponent(HostComponent)
    fixture.componentInstance.value.set(value)
    fixture.componentInstance.disabled.set(disabled)
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    const slider = () => el.querySelector<HTMLElement>('[role="slider"]')!
    const press = (name: string, init: KeyboardEventInit = {}): KeyboardEvent => {
      const event = new KeyboardEvent('keydown', { key: name, bubbles: true, cancelable: true, ...init })
      slider().dispatchEvent(event)
      fixture.detectChanges()
      return event
    }
    return { fixture, host: fixture.componentInstance, el, slider, press }
  }

  afterEach(() => TestBed.resetTestingModule())

  it('is a horizontal slider over the indexes of the steps, named by its label', () => {
    const { slider } = setup('b')

    expect(slider().getAttribute('aria-label')).toBe('Level')
    expect(slider().getAttribute('aria-orientation')).toBe('horizontal')
    expect(slider().getAttribute('aria-valuemin')).toBe('0')
    expect(slider().getAttribute('aria-valuemax')).toBe('3')
    expect(slider().getAttribute('aria-valuenow')).toBe('1')
    expect(slider().getAttribute('aria-valuetext')).toBe('Beta')
    expect(slider().getAttribute('tabindex')).toBe('0')
    expect(slider().hasAttribute('aria-disabled')).toBe(false)
  })

  it('says the unset text and has no value, thumb or filled track while no step is selected', () => {
    const { slider, el } = setup(null)

    expect(slider().hasAttribute('aria-valuenow')).toBe(false)
    expect(slider().getAttribute('aria-valuetext')).toBe('nothing')
    expect(el.querySelector('.ds-slider__thumb')).toBeNull()
    expect(el.querySelector<HTMLElement>('.ds-slider__fill')!.style.width).toBe('0%')
  })

  it('draws one dot per step, and the thumb and the filled track at the selected step', () => {
    const { el } = setup('c')

    expect(el.querySelectorAll('.ds-slider__dot')).toHaveLength(4)
    expect(el.querySelectorAll('.ds-slider__dot--passed')).toHaveLength(3)
    expect(el.querySelector<HTMLElement>('.ds-slider__thumb')!.style.left).toMatch(/^66\.6/)
    expect(el.querySelector<HTMLElement>('.ds-slider__fill')!.style.width).toMatch(/^66\.6/)
  })

  it.each([
    ['ArrowRight', 'c'],
    ['ArrowUp', 'c'],
    ['ArrowLeft', 'a'],
    ['ArrowDown', 'a'],
    ['Home', 'a'],
    ['End', 'd'],
  ])('%s from the second step emits the step %s, and cancels the key', (key, expected) => {
    const { host, press } = setup('b')

    const event = press(key)

    expect(host.changes).toEqual([expected])
    expect(event.defaultPrevented).toBe(true)
  })

  it('stays on the first and the last step without emitting', () => {
    const first = setup('a')
    const left = first.press('ArrowLeft')
    first.press('Home')
    expect(first.host.changes).toEqual([])
    expect(left.defaultPrevented).toBe(true)
    TestBed.resetTestingModule()

    const last = setup('d')
    last.press('ArrowRight')
    last.press('End')
    expect(last.host.changes).toEqual([])
  })

  it.each([
    ['ArrowRight', 'a'],
    ['ArrowUp', 'a'],
    ['ArrowLeft', 'a'],
    ['ArrowDown', 'a'],
    ['Home', 'a'],
    ['End', 'd'],
  ])('%s from the unset state picks the step %s', (key, expected) => {
    const { host, press } = setup(null)

    press(key)

    expect(host.changes).toEqual([expected])
  })

  it('leaves the other keys, and the keys with a modifier, alone', () => {
    const { host, press } = setup('b')

    for (const name of ['Escape', 'Tab', 'a', 'Enter']) {
      expect(press(name).defaultPrevented).toBe(false)
    }
    expect(press('ArrowRight', { ctrlKey: true }).defaultPrevented).toBe(false)
    expect(host.changes).toEqual([])
  })

  it('picks the step of a dot that is clicked, and nothing when it is the current one', () => {
    const { host, el, fixture } = setup('b')
    const dot = (index: number) => el.querySelector<HTMLElement>(`.ds-slider__dot[data-step="${index}"]`)!

    dot(3).click()
    dot(1).click()
    fixture.detectChanges()

    expect(host.changes).toEqual(['d'])
  })

  it('does nothing when disabled, and leaves the tab order', () => {
    const { host, slider, press, el } = setup('b', true)

    press('ArrowRight')
    el.querySelector<HTMLElement>('.ds-slider__dot[data-step="3"]')!.click()

    expect(host.changes).toEqual([])
    expect(slider().getAttribute('tabindex')).toBe('-1')
    expect(slider().getAttribute('aria-disabled')).toBe('true')
  })

  describe('dragging', () => {
    function laidOut(el: HTMLElement) {
      el.querySelector<HTMLElement>('.ds-slider__track')!.getBoundingClientRect = () =>
        ({ left: 100, width: 300 }) as DOMRect
    }
    const pointer = (target: Element, type: string, clientX: number) =>
      target.dispatchEvent(new MouseEvent(type, { clientX, bubbles: true, cancelable: true }))

    it('picks the nearest step of the press, follows the pointer and emits once on release', () => {
      const { host, el, slider, fixture } = setup(null)
      laidOut(el)

      pointer(slider(), 'pointerdown', 100)
      pointer(slider(), 'pointermove', 250)
      fixture.detectChanges()
      expect(slider().getAttribute('aria-valuenow')).toBe('2')
      expect(host.changes).toEqual([])

      pointer(slider(), 'pointerup', 250)

      expect(host.changes).toEqual(['c'])
    })

    it('clamps the pointer to the track', () => {
      const { host, el, slider } = setup('b')
      laidOut(el)

      pointer(slider(), 'pointerdown', 0)
      pointer(slider(), 'pointerup', 0)
      pointer(slider(), 'pointerdown', 9999)
      pointer(slider(), 'pointerup', 9999)

      expect(host.changes).toEqual(['a', 'd'])
    })

    it('ignores the click that follows a release, which already picked the step', () => {
      const { host, el, slider } = setup('a')
      laidOut(el)
      const dot = el.querySelector<HTMLElement>('.ds-slider__dot[data-step="3"]')!

      pointer(dot, 'pointerdown', 400)
      pointer(dot, 'pointerup', 400)
      dot.click()

      expect(host.changes).toEqual(['d'])
      expect(slider()).toBeTruthy()
    })

    it('drops the drag when the pointer is cancelled, and ignores a press when disabled', () => {
      const { host, el, slider } = setup('a')
      laidOut(el)
      pointer(slider(), 'pointerdown', 400)
      pointer(slider(), 'pointercancel', 400)
      pointer(slider(), 'pointerup', 400)
      expect(host.changes).toEqual([])
      TestBed.resetTestingModule()

      const disabled = setup('a', true)
      laidOut(disabled.el)
      pointer(disabled.slider(), 'pointerdown', 400)
      pointer(disabled.slider(), 'pointerup', 400)
      expect(disabled.host.changes).toEqual([])
    })
  })
})
