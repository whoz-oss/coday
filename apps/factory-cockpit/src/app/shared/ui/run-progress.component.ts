import { ChangeDetectionStrategy, Component, input } from '@angular/core'
import { MatTooltipModule } from '@angular/material/tooltip'

export type RunSegmentState = 'done' | 'current' | 'todo' | 'skipped'

/** One step of a run in the progress bar. `label` is "name: readable status" (tooltip and accessible name). */
export interface RunSegment {
  key: string
  state: RunSegmentState
  label: string
}

/**
 * Segmented progress bar of a run: one thin segment per step.
 *
 * - done    → neutral light
 * - current → the tone of the host card (`--tone`, accent by default)
 * - todo    → divider
 * - skipped → divider, faded
 *
 * No animation. Accessibility: each segment is focusable with a tooltip and an aria-label.
 */
@Component({
  selector: 'sf-run-progress',
  imports: [MatTooltipModule],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <ol class="segments" role="list" [attr.aria-label]="label()">
      @for (segment of segments(); track segment.key) {
        <li
          [class]="'segment segment--' + segment.state"
          tabindex="0"
          [matTooltip]="segment.label"
          matTooltipShowDelay="200"
          [attr.aria-label]="segment.label"
        ></li>
      }
    </ol>
  `,
  styles: `
    :host {
      display: block;
    }

    .segments {
      list-style: none;
      margin: 0;
      padding: 0;
      display: flex;
      align-items: center;
      gap: 3px;
    }

    .segment {
      flex: 1 1 0;
      min-width: 6px;
      height: 4px;
      border-radius: 2px;
      cursor: default;
      outline-offset: 2px;
    }
    .segment:focus-visible {
      outline: 2px solid var(--color-accent);
    }

    .segment--done {
      background: color-mix(in srgb, var(--color-text) 35%, transparent);
    }
    .segment--current {
      background: var(--tone, var(--color-accent));
    }
    .segment--todo {
      background: var(--color-divider);
    }
    .segment--skipped {
      background: var(--color-divider);
      opacity: 0.4;
    }
  `,
})
export class RunProgressComponent {
  readonly segments = input.required<RunSegment[]>()
  readonly label = input<string>('')
}
