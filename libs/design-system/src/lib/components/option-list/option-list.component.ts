import {
  ChangeDetectionStrategy,
  Component,
  effect,
  ElementRef,
  input,
  output,
  signal,
  viewChild,
  viewChildren,
} from '@angular/core'
import { MatIcon } from '@angular/material/icon'

export interface OptionListItem<T> {
  value: T
  label: string
  /** Second line, muted. */
  description?: string
}

/** Source of the default id prefixes: two lists on the same page never share an id. */
let nextListId = 0

/**
 * ds-option-list — a single-choice list: a listbox whose selected option carries a checkmark and a subtle highlight.
 *
 * The listbox itself takes the focus and names the active option with `aria-activedescendant`; the options never take
 * it. Keyboard: ArrowDown / ArrowUp (clamped), Home and End move the active option, Enter and Space pick it; Escape
 * and Tab are left to the host. The list starts on the selected option. It scrolls past `--ds-option-list-max-height`
 * (320px) and its rows are at least `--ds-option-list-item-min-height` (36px) tall.
 *
 * CSS contract: --color-accent, --color-text, --color-text-secondary, --color-bg-hover
 *
 * @example
 * <ds-option-list [options]="models" [selected]="model()" label="AI model" (optionSelected)="setModel($event)" />
 */
@Component({
  selector: 'ds-option-list',
  imports: [MatIcon],
  template: `
    <ul
      #list
      class="ds-option-list"
      role="listbox"
      tabindex="0"
      [id]="idPrefix() + '-listbox'"
      [attr.aria-label]="label() || null"
      [attr.aria-activedescendant]="optionId(activeIndex())"
      (keydown)="onKeydown($event)"
    >
      @for (option of options(); track $index; let i = $index) {
        <li
          #item
          class="ds-option-list__item"
          role="option"
          tabindex="-1"
          [id]="optionId(i)"
          [class.ds-option-list__item--active]="activeIndex() === i"
          [class.ds-option-list__item--selected]="isSelected(option.value)"
          [attr.aria-selected]="isSelected(option.value)"
          (click)="optionSelected.emit(option.value)"
          (keydown.enter)="$event.stopPropagation(); optionSelected.emit(option.value)"
          (mouseenter)="activeIndex.set(i)"
        >
          <span class="ds-option-list__text">
            <span class="ds-option-list__label">{{ option.label }}</span>
            @if (option.description) {
              <span class="ds-option-list__description">{{ option.description }}</span>
            }
          </span>
          @if (isSelected(option.value)) {
            <mat-icon class="ds-option-list__check" aria-hidden="true">check</mat-icon>
          }
        </li>
      }
    </ul>
  `,
  styleUrl: './option-list.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class OptionListComponent<T = unknown> {
  readonly options = input.required<ReadonlyArray<OptionListItem<T>>>()

  /** The selected value, the one that gets the checkmark (null selects the option whose value is null, if any). */
  readonly selected = input<T>(null as T)

  /** Equality used for the checkmark (default: ===). */
  readonly compareWith = input<(a: T, b: T) => boolean>((a, b) => a === b)

  /** Accessible name of the listbox. */
  readonly label = input('')

  /** Prefix of the ids of the list (`<prefix>-listbox`) and of its options (`<prefix>-option-<index>`). */
  readonly idPrefix = input(`ds-option-list-${nextListId++}`)

  /** Emitted when an option is picked: click, Enter or Space. */
  readonly optionSelected = output<T>()

  protected readonly activeIndex = signal(0)

  private readonly list = viewChild.required<ElementRef<HTMLElement>>('list')
  private readonly items = viewChildren<ElementRef<HTMLElement>>('item')

  constructor() {
    // Start on the selected option, so that Enter right away keeps it.
    effect(() => {
      const selected = this.selected()
      const compare = this.compareWith()
      const index = this.options().findIndex((option) => compare(option.value, selected))
      this.activeIndex.set(Math.max(index, 0))
    })
  }

  /** Puts the focus on the list. */
  focus(): void {
    this.list().nativeElement.focus()
  }

  protected isSelected(value: T): boolean {
    return this.compareWith()(value, this.selected())
  }

  protected optionId(index: number): string {
    return `${this.idPrefix()}-option-${index}`
  }

  protected onKeydown(event: KeyboardEvent): void {
    if (event.ctrlKey || event.metaKey || event.altKey) return
    const last = this.options().length - 1
    switch (event.key) {
      case 'ArrowDown':
        this.move(Math.min(this.activeIndex() + 1, last))
        break
      case 'ArrowUp':
        this.move(Math.max(this.activeIndex() - 1, 0))
        break
      case 'Home':
        this.move(0)
        break
      case 'End':
        this.move(Math.max(last, 0))
        break
      case 'Enter':
      case ' ': {
        const option = this.options()[this.activeIndex()]
        if (option) this.optionSelected.emit(option.value)
        break
      }
      default:
        return
    }
    event.preventDefault()
  }

  private move(index: number): void {
    this.activeIndex.set(index)
    this.items()[index]?.nativeElement.scrollIntoView?.({ block: 'nearest' })
  }
}
