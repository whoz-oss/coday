import { booleanAttribute, ChangeDetectionStrategy, Component, computed, input } from '@angular/core'

/**
 * ds-fieldset — a group of related fields, with a legend and an optional hint.
 *
 * A real `<fieldset>`, so `disabled` disables every control inside it (projected ones included) and the legend
 * names the group for assistive technologies.
 *
 * `variant`: `boxed` (default) draws a frame around the group; `plain` has no frame and a legend in the field-label
 * look, for a short group of radios / checkboxes in a dialog or a small form.
 */
@Component({
  selector: 'ds-fieldset',
  template: `
    <fieldset class="ds-fieldset" [class.ds-fieldset--plain]="plain()" [disabled]="disabled()">
      @if (legend()) {
        <legend class="ds-fieldset__legend">
          {{ legend() }}
          @if (legendHint()) {
            <span class="ds-fieldset__legend-hint">{{ legendHint() }}</span>
          }
        </legend>
      }
      @if (hint()) {
        <p class="ds-hint">{{ hint() }}</p>
      }
      <ng-content />
    </fieldset>
  `,
  styleUrl: './fieldset.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class FieldsetComponent {
  readonly legend = input<string>('')
  readonly legendHint = input<string>('')
  readonly hint = input<string>('')
  readonly disabled = input(false, { transform: booleanAttribute })
  readonly variant = input<'boxed' | 'plain'>('boxed')

  protected readonly plain = computed(() => this.variant() === 'plain')
}
