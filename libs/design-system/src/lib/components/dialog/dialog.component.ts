import {
  afterNextRender,
  ChangeDetectionStrategy,
  Component,
  computed,
  DestroyRef,
  ElementRef,
  inject,
  input,
  output,
  viewChild,
} from '@angular/core'
import { DS_DIALOG_WIDTHS, DsDialogSize } from './dialog-size'
import { contain, isTopModal, pushModal, removeModal, tabStops, trapTab } from './modal-focus'

export type DsDialogRole = 'dialog' | 'alertdialog'

// A module counter, not crypto.randomUUID: the latter is missing over plain http.
let nextId = 0

/**
 * DsDialog — the in-place modal dialog: backdrop, surface, title, optional description, scrolling content and actions.
 *
 * Open while rendered: there is no `open` input, the host wraps it in `@if (open())`. Creation captures the opener,
 * destruction gives the focus back to it. The dialog never closes itself: it emits `dismissed` (Escape, or a click on the
 * backdrop itself) and the host decides, so a busy dialog can refuse by ignoring it.
 *
 * Interface
 * - `heading` (required): the h2 and the accessible name (`aria-labelledby`). Not `title` / `role`: a static attribute of
 *   that name would stay on the host element (a tooltip over the whole dialog, a second role).
 * - `description`: lead paragraph under the title, the accessible description.
 * - `ariaDescribedBy`: id of an element of the content that describes the dialog; wins over `description`.
 * - `size`: `sm` (28rem, confirmations), `md` (32rem, default, choices and short forms), `lg` (47.5rem, reading).
 * - `dialogRole`: `dialog` (default) or `alertdialog`.
 * - content: the default slot (scrolls when long); actions: `[dsDialogActions]` (dismiss first, then the main action).
 *
 * Focus: initial focus on the first `[data-ds-dialog-focus]`, else the first tab stop of the content, then of the
 * actions, else the panel. Tab and Shift+Tab never leave the panel: the dialog moves the focus itself over the tab stops
 * (a radio group is one stop), and a focus moved outside by a script is brought back. The host keeps its own focus logic
 * when it needs a field that appears later (it focuses it itself).
 *
 * Why not the CDK FocusTrap: its `InteractivityChecker` treats every element as invisible under jsdom (no layout), so a
 * trap built on it could not be unit-tested; this one computes the tab stops itself (radio group = one stop, hidden and
 * inert skipped) and moves the focus on every Tab. Limit: the focus cannot go to an overlay rendered outside the panel
 * (a Material select panel, for example); such a control does not belong in a `ds-dialog`.
 *
 * Focus restoration: on close, the focus goes back to the element that had it when the dialog opened. Opened from a menu
 * item, that element is destroyed when the menu closes: nothing is restored by the dialog, the menu itself already
 * returns the focus to its trigger.
 *
 * CSS contract: --color-overlay, --color-modal-bg, --color-modal-border, --color-modal-shadow, --color-text,
 * --color-text-secondary, --radius-lg, --font-heading. Never a local backdrop or surface.
 *
 * @example
 * @if (open()) {
 *   <ds-dialog heading="Delete case?" description="This cannot be undone." size="sm" (dismissed)="cancel()">
 *     <ng-container ngProjectAs="[dsDialogActions]">
 *       <button dsButton type="button" (click)="cancel()">Cancel</button>
 *       <button dsButton variant="danger-solid" type="button" (click)="remove()">Delete</button>
 *     </ng-container>
 *   </ds-dialog>
 * }
 */
@Component({
  selector: 'ds-dialog',
  standalone: true,
  templateUrl: './dialog.component.html',
  styleUrl: './dialog.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class DialogComponent {
  /** Heading (h2) and accessible name of the dialog. */
  readonly heading = input.required<string>()

  /** Optional lead paragraph under the heading, used as the accessible description. */
  readonly description = input<string>('')

  /** Id of an element of the content that describes the dialog; wins over `description`. */
  readonly ariaDescribedBy = input<string | null>(null)

  /** Width of the panel, from the shared table. */
  readonly size = input<DsDialogSize>('md')

  /** ARIA role of the panel. */
  readonly dialogRole = input<DsDialogRole>('dialog')

  /** Emitted on Escape and on a click on the backdrop itself; the host decides whether to close. */
  readonly dismissed = output<void>()

  private readonly panelRef = viewChild<ElementRef<HTMLElement>>('panel')

  private readonly id = ++nextId
  protected readonly titleId = `ds-dialog-title-${this.id}`
  protected readonly descriptionId = `ds-dialog-description-${this.id}`

  protected readonly describedBy = computed(
    () => this.ariaDescribedBy() ?? (this.description() ? this.descriptionId : null)
  )
  protected readonly width = computed(() => DS_DIALOG_WIDTHS[this.size()])

  constructor() {
    const active = document.activeElement
    const opener = active instanceof HTMLElement && active !== document.body ? active : null

    // Containment: a focus that lands outside the panel (a script, a screen reader) comes back in. Only the last dialog
    // opened holds it.
    const onFocusIn = (event: FocusEvent): void =>
      contain(event, this.panelRef()?.nativeElement, this, { allowOverlays: false })
    pushModal(this)
    document.addEventListener('focusin', onFocusIn)

    inject(DestroyRef).onDestroy(() => {
      // Unregister BEFORE giving the focus back, or the restoration would be pulled back into the dialog.
      document.removeEventListener('focusin', onFocusIn)
      removeModal(this)
      if (opener?.isConnected) opener.focus()
    })
    afterNextRender(() => this.focusInitial())
  }

  protected onEscape(): void {
    // Only the last modal opened reacts: an Escape typed in a modal opened above this one is not for this one.
    if (isTopModal(this)) this.dismissed.emit()
  }

  protected onBackdropClick(event: MouseEvent): void {
    // Only a click on the backdrop itself dismisses; clicks bubbling up from the panel do not.
    if (event.target === event.currentTarget) {
      this.dismissed.emit()
    }
  }

  /** The browser never moves the focus on Tab here: the dialog does, over its own tab stops, so nothing can leave. */
  protected onTab(event: Event): void {
    trapTab(event, this.panelRef()?.nativeElement, this)
  }

  private focusInitial(): void {
    const panel = this.panelRef()?.nativeElement
    if (!panel) return
    const target =
      panel.querySelector<HTMLElement>('[data-ds-dialog-focus]') ??
      tabStops(panel.querySelector('.ds-dialog__content'), panel)[0] ??
      tabStops(panel.querySelector('.ds-dialog__actions'), panel)[0] ??
      panel
    target.focus()
  }
}
