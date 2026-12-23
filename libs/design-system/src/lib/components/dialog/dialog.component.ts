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

export type DsDialogRole = 'dialog' | 'alertdialog'

const FOCUSABLE =
  'a[href], button:not([disabled]), input:not([disabled]):not([type="hidden"]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])'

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
 * Focus: initial focus on the first `[data-ds-dialog-focus]`, else the first focusable of the content, then of the
 * actions, else the panel. Tab and Shift+Tab wrap inside the panel. The host keeps its own focus logic when it needs a
 * field that appears later (it focuses it itself).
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

  private readonly panel = viewChild.required<ElementRef<HTMLElement>>('panel')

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
    inject(DestroyRef).onDestroy(() => {
      if (opener?.isConnected) opener.focus()
    })
    afterNextRender(() => this.focusInitial())
  }

  protected onEscape(): void {
    this.dismissed.emit()
  }

  protected onBackdropClick(event: MouseEvent): void {
    // Only a click on the backdrop itself dismisses; clicks bubbling up from the panel do not.
    if (event.target === event.currentTarget) {
      this.dismissed.emit()
    }
  }

  protected onTab(event: Event): void {
    const keyboardEvent = event as KeyboardEvent
    const panel = this.panel().nativeElement
    const focusable = this.focusableElements(panel)
    const first = focusable[0]
    const last = focusable[focusable.length - 1]
    if (!first || !last) {
      keyboardEvent.preventDefault()
      panel.focus()
      return
    }
    const active = document.activeElement
    if (keyboardEvent.shiftKey) {
      if (active === first || active === panel) {
        keyboardEvent.preventDefault()
        last.focus()
      }
    } else if (active === last || active === panel) {
      keyboardEvent.preventDefault()
      first.focus()
    }
  }

  private focusInitial(): void {
    const panel = this.panel().nativeElement
    const target =
      panel.querySelector<HTMLElement>('[data-ds-dialog-focus]') ??
      this.focusableElements(panel.querySelector('.ds-dialog__content'))[0] ??
      this.focusableElements(panel.querySelector('.ds-dialog__actions'))[0] ??
      panel
    target.focus()
  }

  private focusableElements(root: Element | null): HTMLElement[] {
    return root ? Array.from(root.querySelectorAll<HTMLElement>(FOCUSABLE)) : []
  }
}
