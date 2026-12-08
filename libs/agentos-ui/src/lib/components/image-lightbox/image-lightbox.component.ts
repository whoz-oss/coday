import {
  AfterViewInit,
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  ElementRef,
  inject,
  input,
  output,
  viewChild,
} from '@angular/core'
import { IconButtonComponent } from '@whoz-oss/design-system'

/**
 * ImageLightboxComponent: an image shown full size over the whole app, scaled down (never up) to fit the viewport.
 * Escape, a click on the backdrop and the close button emit [closed].
 *
 * Presentational: it knows nothing about where the image comes from (a message, a staged upload...). The host renders
 * it only while the image is open (under an `@if`) and removes it on [closed]; the component never hides itself.
 *
 * It is a native `<dialog>` opened with `showModal()`, so it lives in the browser's top layer: no stacking context,
 * `overflow` clip or containing block of an ancestor (the files drawer, the fixed user avatar, the mobile bars) can
 * paint above it, and it stays in the DOM where it is rendered, so it keeps the theme tokens of the app shell (a CDK
 * overlay under `body` would lose them). The rest of the page is inert while it is open.
 *
 * Usage:
 *   @if (opened()) { <agentos-image-lightbox [src]="url" [name]="name" (closed)="opened.set(false)" /> }
 */
@Component({
  selector: 'agentos-image-lightbox',
  imports: [IconButtonComponent],
  templateUrl: './image-lightbox.component.html',
  styleUrl: './image-lightbox.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
  // Active only while the lightbox is rendered, i.e. open.
  host: { '(document:keydown.escape)': 'close()' },
})
export class ImageLightboxComponent implements AfterViewInit {
  /** The image to show (URL or object URL). */
  readonly src = input.required<string>()
  /** The image name, for the alternative text and the accessible name of the dialog. */
  readonly name = input.required<string>()

  /** The user asked to close the image (the host removes the lightbox). */
  readonly closed = output<void>()

  private readonly dialog = viewChild.required<ElementRef<HTMLDialogElement>>('dialog')
  // Kept for the destroy hook: the view query is not safe to read once the view is destroyed.
  private dialogElement: HTMLDialogElement | undefined

  constructor() {
    inject(DestroyRef).onDestroy(() => {
      const el = this.dialogElement
      // Best effort: lets the browser give the focus back to the opener.
      if (el?.open && typeof el.close === 'function') el.close()
    })
  }

  ngAfterViewInit(): void {
    const el = this.dialog().nativeElement
    this.dialogElement = el
    if (typeof el.showModal === 'function') {
      if (!el.open) el.showModal()
    } else {
      // jsdom implements <dialog> without showModal().
      el.setAttribute('open', '')
    }
  }

  protected close(): void {
    this.closed.emit()
  }

  /** The native Escape would close the dialog behind Angular's back: the keydown listener already emitted [closed]. */
  protected onCancel(event: Event): void {
    event.preventDefault()
  }
}
