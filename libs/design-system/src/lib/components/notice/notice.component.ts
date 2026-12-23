import { booleanAttribute, ChangeDetectionStrategy, Component, input } from '@angular/core'
import { MatIconModule } from '@angular/material/icon'

export type NoticeTone = 'error' | 'warning' | 'success' | 'info' | 'neutral'

/**
 * ds-notice — a message that is not tied to one field: a failed load or save, a warning, a done action, an information.
 *
 * Role: an `error` is announced as an alert, the other tones as a status. A static explanation that is part of the page
 * (not the result of something that just happened) sets `[announce]="false"`: no role, nothing is announced.
 * `icon` is a decorative ligature (aria-hidden). `heading` is a short first line in bold. Recovery actions (Retry,
 * Reload…) are projected with the `dsNoticeActions` attribute and laid out under the text.
 *
 * CSS contract: --color-error, --color-error-strong, --color-warning, --status-waiting-text, --color-success,
 * --status-success-text, --color-info, --color-text, --color-divider, --color-neutral-500
 *
 * @example
 * <ds-notice icon="cloud_off">Couldn't load the keys.<button dsButton dsNoticeActions (click)="reload()">Retry</button></ds-notice>
 */
@Component({
  selector: 'ds-notice',
  imports: [MatIconModule],
  templateUrl: './notice.component.html',
  styleUrl: './notice.component.scss',
  host: {
    '[class]': "'ds-notice ds-notice--' + tone()",
    '[attr.role]': "announce() ? (tone() === 'error' ? 'alert' : 'status') : null",
  },
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class NoticeComponent {
  /** Meaning of the message; decides colours and role. Default `error`. */
  readonly tone = input<NoticeTone>('error')

  /** Optional decorative Material ligature shown before the text. */
  readonly icon = input<string>()

  /** Optional short first line, in bold. */
  readonly heading = input<string>()

  /** `false` for a static explanation present with the page: no role, nothing is announced. */
  readonly announce = input(true, { transform: booleanAttribute })
}
