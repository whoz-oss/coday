import {
  afterNextRender,
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  ElementRef,
  inject,
  input,
  output,
  viewChild,
} from '@angular/core'
import { contain, isTopModal, pushModal, removeModal, tabStops, trapTab } from '../dialog/modal-focus'

export type DsModalPanelSide = 'start' | 'bottom'

/**
 * ds-modal-panel — a MODAL panel sliding from an edge of the screen: the mobile drawer of a navigation (`side="start"`)
 * or a bottom sheet of actions (`side="bottom"`). Backdrop, panel, nothing else: the content (header, lists, footer)
 * is projected.
 *
 * Open while rendered, like ds-dialog: no `open` input, the host wraps it in `@if (open())`. Creation captures the
 * opener, destruction gives the focus back to it. It never closes itself: it emits `dismissed` (Escape, or a click on
 * the backdrop itself) and the host decides.
 *
 * Focus: initial focus on the first `[data-ds-dialog-focus]`, else the first tab stop of the content, else the panel.
 * Tab and Shift+Tab never leave the panel; a focus moved outside by a script comes back, except into a CDK overlay (a
 * Material menu opened from inside the panel belongs to it). Shares the tab stops and the stack of open modals with
 * ds-dialog: only the last one opened holds the focus.
 *
 * Keyboard: every keydown stops at the panel (the page behind is inert); Escape emits `dismissed` when this panel is the
 * last modal opened (a ds-dialog opened inside it handles its own Escape and Tab). A menu or popover
 * inside (dsMenu, dsPopover) handles its own Escape first.
 *
 * A persistent side region is `ds-drawer`, never this.
 *
 * CSS contract: --color-overlay, --color-bg, --color-divider, --shadow-lg, --radius-md. Hook: --ds-modal-panel-width
 * (start side, default min(22rem, 100%)).
 *
 * @example
 * @if (open()) {
 *   <ds-modal-panel side="bottom" [label]="namespace.name" (dismissed)="close()">…</ds-modal-panel>
 * }
 */
@Component({
  selector: 'ds-modal-panel',
  templateUrl: './modal-panel.component.html',
  styleUrl: './modal-panel.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ModalPanelComponent {
  /** Edge the panel slides from. */
  readonly side = input<DsModalPanelSide>('start')

  /** Accessible name of the panel. */
  readonly label = input.required<string>()

  /** Emitted on Escape and on a click on the backdrop itself; the host decides whether to close. */
  readonly dismissed = output<void>()

  private readonly panelRef = viewChild<ElementRef<HTMLElement>>('panel')

  constructor() {
    const active = document.activeElement
    const opener = active instanceof HTMLElement && active !== document.body ? active : null

    const onFocusIn = (event: FocusEvent): void =>
      contain(event, this.panelRef()?.nativeElement, this, { allowOverlays: true })
    pushModal(this)
    document.addEventListener('focusin', onFocusIn)

    inject(DestroyRef).onDestroy(() => {
      // Unregister BEFORE giving the focus back, or the restoration would be pulled back into the panel.
      document.removeEventListener('focusin', onFocusIn)
      removeModal(this)
      if (opener?.isConnected) opener.focus()
    })
    afterNextRender(() => this.focusInitial())
  }

  protected onKeydown(event: KeyboardEvent): void {
    // The page behind is inert: no key leaves the panel.
    event.stopPropagation()
    // Only the last modal opened dismisses: an Escape bubbling from a dialog nested in this panel is that dialog's.
    if (
      isTopModal(this) &&
      event.key === 'Escape' &&
      !event.ctrlKey &&
      !event.altKey &&
      !event.metaKey &&
      !event.shiftKey
    ) {
      event.preventDefault()
      this.dismissed.emit()
    }
  }

  protected onBackdropClick(event: MouseEvent): void {
    // Only a click on the backdrop itself dismisses; clicks bubbling up from the panel do not.
    if (event.target === event.currentTarget) {
      this.dismissed.emit()
    }
  }

  protected onTab(event: Event): void {
    trapTab(event, this.panelRef()?.nativeElement, this)
  }

  private focusInitial(): void {
    const panel = this.panelRef()?.nativeElement
    if (!panel) return
    const target = panel.querySelector<HTMLElement>('[data-ds-dialog-focus]') ?? tabStops(panel, panel)[0] ?? panel
    target.focus()
  }
}
