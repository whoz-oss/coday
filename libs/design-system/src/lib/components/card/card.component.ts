import { ChangeDetectionStrategy, Component, input } from '@angular/core'

/**
 * ds-card — a padded block of a page with an optional `h3` heading, on the shared surface (`.ds-surface`, see
 * dsSurface). The heading is an `h3`: use it under a page heading (`ds-section-header`, `h2`).
 */
@Component({
  selector: 'ds-card',
  host: { class: 'ds-surface' },
  template: `
    @if (heading()) {
      <h3 class="ds-card__heading">{{ heading() }}</h3>
    }
    <ng-content />
  `,
  styleUrl: './card.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class CardComponent {
  readonly heading = input<string>('')
}
