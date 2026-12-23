import { ChangeDetectionStrategy, Component, input, output } from '@angular/core'
import { ButtonDirective } from '@whoz-oss/design-system'

/**
 * The offer made right after "Continue in…": share the new case with the people of the namespace it lives in.
 * Presentational and non-blocking: a `status` region (announced, no focus trap, no focus taken), two actions, no state.
 * The one-shot rule (shown once, never after a reload) belongs to the shell that holds the offer.
 */
@Component({
  selector: 'agentos-share-offer-banner',
  imports: [ButtonDirective],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './share-offer-banner.component.html',
  styleUrl: './share-offer-banner.component.scss',
})
export class ShareOfferBannerComponent {
  /** Name of the namespace the new case was created in. */
  readonly namespaceName = input.required<string>()

  /** The user wants to share the case: the host opens the share panel. */
  readonly shareRequested = output<void>()

  /** The user declined: the host forgets the offer. */
  readonly dismissed = output<void>()
}
