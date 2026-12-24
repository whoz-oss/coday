import { ChangeDetectionStrategy, Component, input, output } from '@angular/core'
import { IconButtonComponent } from '../icon-button/icon-button.component'

/**
 * ds-side-panel — the frame of a right-hand side panel: header (icon, uppercase heading, close button), scrolling
 * body and an optional sticky footer.
 *
 * The panel owns the font, the text colour and the background, so every panel built on it reads the same. The
 * content brings its own padding. Slots: the default content is the body, an element with a `panelFooter`
 * attribute is the footer (no footer is rendered when nothing is projected).
 *
 * A frame, not a panel engine: it adds no role, no focus trap and no initial focus. Whether it is persistent or modal
 * is the business of the engine that holds it (ds-drawer). Headings: the title is an `h2`, the sections inside are
 * `ds-panel-section` (`h3`).
 *
 * The header reserves the room of the shell avatar through `--shell-avatar-gutter` (set by the shell, 0 when
 * absent), so the close button never sits under it.
 *
 * The text inputs are named `heading` and not `title`: a static `title` attribute on the host would also be
 * rendered in the DOM and put a native tooltip on the whole panel.
 *
 * @example
 * <ds-side-panel icon="group" heading="Participants" closeLabel="Close participants panel" (closed)="close()">
 *   <ds-panel-section heading="Members">…</ds-panel-section>
 *   <div panelFooter><button dsButton variant="primary">Save</button></div>
 * </ds-side-panel>
 */
@Component({
  selector: 'ds-side-panel',
  imports: [IconButtonComponent],
  template: `
    @if (header()) {
      <header class="ds-side-panel__header">
        <h2 class="ds-side-panel__title">
          @if (icon()) {
            <span class="material-symbols-outlined" aria-hidden="true">{{ icon() }}</span>
          }
          {{ heading() }}
        </h2>
        <ds-icon-button icon="close" variant="default" [title]="closeLabel()" (action)="closed.emit()" />
      </header>
    }
    <div class="ds-side-panel__body"><ng-content /></div>
    <div class="ds-side-panel__footer"><ng-content select="[panelFooter]" /></div>
  `,
  styleUrl: './side-panel.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class SidePanelComponent {
  /** The title, rendered uppercase by CSS: pass `Files`, `Participants`. */
  readonly heading = input<string>('')
  /** Material icon name shown before the title, none when empty. */
  readonly icon = input<string>('')
  /** Title and aria-label of the close button. */
  readonly closeLabel = input<string>('Close')
  /** `false` renders no header (page mode, where the page already has its own heading). */
  readonly header = input<boolean>(true)
  /** The close button was clicked. */
  readonly closed = output<void>()
}
