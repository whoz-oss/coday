import { NgTemplateOutlet } from '@angular/common'
import {
  ChangeDetectionStrategy,
  Component,
  computed,
  contentChild,
  ElementRef,
  input,
  model,
  output,
  viewChild,
  viewChildren,
} from '@angular/core'
import { MatIcon } from '@angular/material/icon'
import { OptionContentDirective } from './option-content.directive'

export interface OptionListItem<T> {
  value: T
  label: string
  /** Second line, muted. */
  description?: string
  /** Group header: shown before the first option of each run of options sharing the same group. */
  group?: string
  /** Accessible name of the option when its visible text does not say enough (an `@all` row). Default: its text. */
  ariaLabel?: string
}

/** How the text of a row is laid out: label above description, or label and description in two aligned columns. */
export type OptionListLayout = 'stacked' | 'columns'

/** The keys a host can forward to the list with [OptionListComponent.navigate]. */
export type OptionListKey = 'ArrowUp' | 'ArrowDown' | 'Home' | 'End' | 'Enter'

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
 * Groups: options that carry a `group` get a (non-option) header before the first one of each run. Ids and indexes
 * count the options only.
 *
 * A host that owns another focused control (a search field) can drive the list: `[(active)]` makes the active index
 * controlled (null = start on the selected option), `navigate()` replays the keys of the listbox, and
 * `activeOptionId` is what that control names with `aria-activedescendant`.
 *
 * `aria-selected` is the chosen value (`selected`), never the active row: the active row is the `--active` class and
 * `aria-activedescendant`. A list with no chosen value has no `aria-selected="true"` option (a suggestion list).
 *
 * `layout="columns"`: every label in one column as wide as the widest (code font: what is typed), the description in a
 * second column. `focusable=false`: another control keeps the focus and drives the list (the composer textarea, a
 * chip): the listbox leaves the Tab order and a press on it does not move the focus. A host that shows more than a
 * label and a description gives a row template (see `dsOptionContent`).
 *
 * The look is global (`_primitives.scss`, "Option list"), so that the elements of a host's row template wear it too.
 *
 * CSS contract: --color-accent, --color-text, --color-text-secondary, --color-bg-hover, --color-divider
 *
 * @example
 * <ds-option-list [options]="models" [selected]="model()" label="AI model" (optionSelected)="setModel($event)" />
 */
@Component({
  selector: 'ds-option-list',
  imports: [MatIcon, NgTemplateOutlet],
  template: `
    <ul
      #list
      class="ds-option-list"
      role="listbox"
      [class.ds-option-list--columns]="layout() === 'columns'"
      [attr.tabindex]="focusable() ? 0 : null"
      [id]="idPrefix() + '-listbox'"
      [attr.aria-label]="label() || null"
      [attr.aria-activedescendant]="activeOptionId()"
      (keydown)="onKeydown($event)"
      (mousedown)="onMousedown($event)"
    >
      @for (option of options(); track $index; let i = $index) {
        @if (option.group !== undefined && option.group !== options()[i - 1]?.group) {
          <li class="ds-option-list__group" role="presentation" [class.ds-option-list__group--separated]="i > 0">
            {{ option.group }}
          </li>
        }
        <li
          #item
          class="ds-option-list__item"
          role="option"
          tabindex="-1"
          [id]="optionId(i)"
          [class.ds-option-list__item--active]="activeIndex() === i"
          [class.ds-option-list__item--selected]="isSelected(option.value)"
          [attr.aria-selected]="isSelected(option.value)"
          [attr.aria-label]="option.ariaLabel ?? null"
          (click)="optionSelected.emit(option.value)"
          (keydown.enter)="$event.stopPropagation(); optionSelected.emit(option.value)"
          (mouseenter)="active.set(i)"
        >
          <span class="ds-option-list__text">
            @if (content(); as custom) {
              <ng-container *ngTemplateOutlet="custom.template; context: { $implicit: option, index: i }" />
            } @else {
              <span class="ds-option-list__label">{{ option.label }}</span>
              @if (option.description) {
                <span class="ds-option-list__description">{{ option.description }}</span>
              }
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
  readonly selected = input<T | null>(null)

  /** Equality used for the checkmark (default: ===). */
  readonly compareWith = input<(a: T, b: T) => boolean>((a, b) => a === b)

  /** Accessible name of the listbox. */
  readonly label = input('')

  /** Prefix of the ids of the list (`<prefix>-listbox`) and of its options (`<prefix>-option-<index>`). */
  readonly idPrefix = input(`ds-option-list-${nextListId++}`)

  /** `columns`: every label in one column as wide as the widest, the description in a second column (wrapping). */
  readonly layout = input<OptionListLayout>('stacked')

  /**
   * False when another control keeps the focus and drives the list (the composer textarea, a chip): the listbox leaves
   * the Tab order and a press on it (mousedown) is cancelled, so the focus stays where it is. Default true.
   */
  readonly focusable = input(true)

  /** The row template of the host (`dsOptionContent`), if any. */
  protected readonly content = contentChild(OptionContentDirective)

  /** Emitted when an option is picked: click, Enter or Space. */
  readonly optionSelected = output<T>()

  /**
   * The index of the active option, when the host controls it; null while nobody does, and the list then starts on
   * the selected option. Keys and hovering write it.
   */
  readonly active = model<number | null>(null)

  private readonly list = viewChild.required<ElementRef<HTMLElement>>('list')
  private readonly items = viewChildren<ElementRef<HTMLElement>>('item')

  // Start on the selected option, so that Enter right away keeps it.
  private readonly selectedIndex = computed(() => {
    const selected = this.selected() as T
    const compare = this.compareWith()
    const index = this.options().findIndex((option) => compare(option.value, selected))
    return Math.max(index, 0)
  })

  protected readonly activeIndex = computed(() => {
    const active = this.active()
    if (active === null) return this.selectedIndex()
    return Math.max(Math.min(active, this.options().length - 1), 0)
  })

  /** The id of the active option, null when the list has no option: for the `aria-activedescendant` of a host. */
  readonly activeOptionId = computed(() => (this.options().length > 0 ? this.optionId(this.activeIndex()) : null))

  /** Puts the focus on the list. */
  focus(): void {
    this.list().nativeElement.focus()
  }

  protected onMousedown(event: MouseEvent): void {
    if (!this.focusable()) event.preventDefault()
  }

  protected isSelected(value: T): boolean {
    return this.compareWith()(value, this.selected() as T)
  }

  protected optionId(index: number): string {
    return `${this.idPrefix()}-option-${index}`
  }

  /**
   * Does what the listbox does for [key]: the arrows, Home and End move the active option (clamped), Enter picks it.
   * Lets a host drive the list from another control.
   */
  navigate(key: OptionListKey): void {
    const last = this.options().length - 1
    switch (key) {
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
      case 'Enter': {
        const option = this.options()[this.activeIndex()]
        if (option) this.optionSelected.emit(option.value)
        break
      }
    }
  }

  protected onKeydown(event: KeyboardEvent): void {
    if (event.ctrlKey || event.metaKey || event.altKey) return
    switch (event.key) {
      case 'ArrowDown':
      case 'ArrowUp':
      case 'Home':
      case 'End':
      case 'Enter':
        this.navigate(event.key)
        break
      case ' ':
        this.navigate('Enter')
        break
      default:
        return
    }
    event.preventDefault()
  }

  private move(index: number): void {
    this.active.set(Math.max(index, 0))
    this.items()[index]?.nativeElement.scrollIntoView?.({ block: 'nearest' })
  }
}
