import {
  ChangeDetectionStrategy,
  Component,
  computed,
  ElementRef,
  input,
  output,
  signal,
  viewChild,
} from '@angular/core'

export interface SliderStep<T> {
  value: T
  label: string
}

/**
 * ds-slider — a slider over a short list of ordered steps (not a continuous range).
 *
 * One focusable element, `role="slider"`, whose value is the index of the step: `aria-valuetext` carries the step label.
 * The value can be unset (null, or a value that is none of the steps): the slider then shows neither a thumb nor a
 * filled track, and says `unsetText` to assistive technologies.
 *
 * Keyboard: ArrowRight / ArrowUp next step, ArrowLeft / ArrowDown previous (clamped), Home first, End last. From the
 * unset state the arrows right and up (and Home) pick the first step, End the last one, the arrows left and down the
 * first one. A step is emitted only when it changes. Pointer: a press on the track picks the nearest step and a drag
 * moves along the steps, the step being emitted once, on release; a click on a dot picks that step.
 *
 * CSS contract: --color-accent, --color-divider, --color-surface
 *
 * @example
 * <ds-slider [steps]="levels" [value]="level()" label="Reasoning effort" unsetText="default" (valueChange)="set($event)" />
 */
@Component({
  selector: 'ds-slider',
  template: `
    <div
      #slider
      class="ds-slider"
      role="slider"
      aria-orientation="horizontal"
      aria-valuemin="0"
      [class.ds-slider--disabled]="disabled()"
      [attr.tabindex]="disabled() ? -1 : 0"
      [attr.aria-disabled]="disabled() ? 'true' : null"
      [attr.aria-label]="label() || null"
      [attr.aria-valuemax]="steps().length - 1"
      [attr.aria-valuenow]="shownIndex() >= 0 ? shownIndex() : null"
      [attr.aria-valuetext]="valueText()"
      (keydown)="onKeydown($event)"
      (pointerdown)="onPointerDown($event)"
      (pointermove)="onPointerMove($event)"
      (pointerup)="onPointerUp()"
      (pointercancel)="onPointerCancel()"
      (click)="onClick($event)"
    >
      <div #track class="ds-slider__track">
        <div class="ds-slider__fill" [style.width.%]="percentOf(shownIndex())"></div>
        @for (step of steps(); track $index; let i = $index) {
          <span
            class="ds-slider__dot"
            aria-hidden="true"
            [class.ds-slider__dot--passed]="i <= shownIndex()"
            [attr.data-step]="i"
            [style.left.%]="percentOf(i)"
          ></span>
        }
        @if (shownIndex() >= 0) {
          <span class="ds-slider__thumb" aria-hidden="true" [style.left.%]="percentOf(shownIndex())"></span>
        }
      </div>
    </div>
  `,
  styleUrl: './slider.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class SliderComponent<T = unknown> {
  readonly steps = input.required<ReadonlyArray<SliderStep<T>>>()

  /** The selected step value; null (or none of the steps) = unset: no thumb, no filled track. */
  readonly value = input<T | null>(null)

  readonly disabled = input(false)

  /** Accessible name (aria-label). */
  readonly label = input('')

  /** What assistive technologies read while no step is selected (e.g. `default`). */
  readonly unsetText = input('')

  /** Emitted when the step changes: key, click on a dot, end of a drag. */
  readonly valueChange = output<T>()

  private readonly slider = viewChild.required<ElementRef<HTMLElement>>('slider')
  private readonly track = viewChild.required<ElementRef<HTMLElement>>('track')

  /** The step being dragged to, until the pointer is released. */
  private readonly dragIndex = signal<number | null>(null)

  /** Whether the click that follows a pointer release is to be ignored (the release already picked the step). */
  private suppressClick = false

  /** Index of the selected step, -1 when unset. */
  private readonly index = computed(() => {
    const value = this.value()
    return value === null ? -1 : this.steps().findIndex((step) => step.value === value)
  })

  protected readonly shownIndex = computed(() => this.dragIndex() ?? this.index())

  protected readonly valueText = computed(() => {
    const index = this.shownIndex()
    return index >= 0 ? (this.steps()[index]?.label ?? null) : this.unsetText() || null
  })

  /** Puts the focus on the slider. */
  focus(): void {
    this.slider().nativeElement.focus()
  }

  protected percentOf(index: number): number {
    const last = this.steps().length - 1
    return index <= 0 || last <= 0 ? 0 : (Math.min(index, last) / last) * 100
  }

  protected onKeydown(event: KeyboardEvent): void {
    if (this.disabled() || event.ctrlKey || event.metaKey || event.altKey) return
    const last = this.steps().length - 1
    if (last < 0) return
    const current = this.index()
    let next: number
    switch (event.key) {
      case 'ArrowRight':
      case 'ArrowUp':
        next = current < 0 ? 0 : Math.min(current + 1, last)
        break
      case 'ArrowLeft':
      case 'ArrowDown':
        next = current < 0 ? 0 : Math.max(current - 1, 0)
        break
      case 'Home':
        next = 0
        break
      case 'End':
        next = last
        break
      default:
        return
    }
    event.preventDefault()
    this.pick(next)
  }

  protected onPointerDown(event: PointerEvent): void {
    this.suppressClick = false
    if (this.disabled()) return
    const index = this.indexAt(event.clientX)
    if (index < 0) return
    // No capture in jsdom, nor for a synthetic event without pointer.
    if (typeof event.pointerId === 'number') this.slider().nativeElement.setPointerCapture?.(event.pointerId)
    this.dragIndex.set(index)
  }

  protected onPointerMove(event: PointerEvent): void {
    if (this.dragIndex() === null) return
    const index = this.indexAt(event.clientX)
    if (index >= 0) this.dragIndex.set(index)
  }

  protected onPointerUp(): void {
    const index = this.dragIndex()
    if (index === null) return
    this.dragIndex.set(null)
    this.suppressClick = true
    this.pick(index)
  }

  protected onPointerCancel(): void {
    this.dragIndex.set(null)
  }

  /** A click on a dot picks its step (the keyboard-less equivalent of a press on the track). */
  protected onClick(event: MouseEvent): void {
    if (this.suppressClick) {
      this.suppressClick = false
      return
    }
    if (this.disabled()) return
    const dot = event.target instanceof Element ? event.target.closest<HTMLElement>('[data-step]') : null
    if (dot) this.pick(Number(dot.dataset['step']))
  }

  private pick(index: number): void {
    if (index === this.index()) return
    const step = this.steps()[index]
    if (step) this.valueChange.emit(step.value)
  }

  /** The step nearest to a horizontal position, -1 when the track has no width (not laid out). */
  private indexAt(clientX: number): number {
    const last = this.steps().length - 1
    const rect = this.track().nativeElement.getBoundingClientRect()
    if (last < 0 || rect.width <= 0) return -1
    const ratio = Math.min(Math.max((clientX - rect.left) / rect.width, 0), 1)
    return Math.round(ratio * last)
  }
}
