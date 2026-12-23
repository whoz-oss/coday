import { ChangeDetectionStrategy, Component, input } from '@angular/core'

/**
 * ds-panel-section — a titled section of a side panel: small uppercase title, optional hint, right-aligned
 * actions, then the content. Consecutive sections are separated by a divider. A section of a frame (ds-side-panel):
 * it adds no role, no focus trap and no initial focus. The title is an `h3`: the panel title above it is an `h2`.
 *
 * Slots: an element with a `panelSectionActions` attribute is the actions area, the default content is the body.
 * The title is focusable programmatically (`tabindex="-1"`) so a host can move the focus there as a fallback.
 *
 * @example
 * <ds-panel-section heading="Members" hint="ADMIN or MEMBER">
 *   <div panelSectionActions><ds-icon-button icon="add" title="Add" /></div>
 *   <ul>…</ul>
 * </ds-panel-section>
 */
@Component({
  selector: 'ds-panel-section',
  template: `
    <div class="ds-panel-section__header">
      <div class="ds-panel-section__heading">
        <h3 class="ds-panel-section__title" tabindex="-1">{{ heading() }}</h3>
        @if (hint()) {
          <span class="ds-panel-section__hint">{{ hint() }}</span>
        }
      </div>
      <div class="ds-panel-section__actions"><ng-content select="[panelSectionActions]" /></div>
    </div>
    <ng-content />
  `,
  styleUrl: './panel-section.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class PanelSectionComponent {
  readonly heading = input.required<string>()
  /** Optional plain-case note after the title ("ADMIN or MEMBER"). */
  readonly hint = input<string>('')
}
