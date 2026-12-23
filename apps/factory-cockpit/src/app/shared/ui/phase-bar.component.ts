import { ChangeDetectionStrategy, Component, computed, input } from '@angular/core'
import { PhaseSegment } from '../../core/models'

/** Horizontal bar of the phases of a run; the phase in progress is hatched. */
@Component({
  selector: 'sf-phase-bar',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <div class="bar" role="img" [attr.aria-label]="ariaLabel()" [style.height.px]="height()">
      @for (p of phases(); track p.key) {
        <span
          class="seg"
          [class]="'seg--' + p.tone"
          [class.running]="p.status === 'running'"
          [class.skipped]="p.status === 'skipped'"
          [style.flex-grow]="p.ratio"
        ></span>
      }
    </div>
    @if (showLegend()) {
      <span class="legend">
        @for (p of phases(); track p.key; let last = $last) {
          <span [class.current]="p.status === 'running'">{{ p.key }}</span>
          @if (!last) {
            ·
          }
        }
      </span>
    }
  `,
  styles: `
    :host {
      display: flex;
      align-items: center;
      gap: 12px;
    }
    .bar {
      flex: 1;
      display: flex;
      gap: 3px;
    }
    .seg {
      min-width: 4px;
      border-radius: var(--radius-sm, 0);
    }
    .seg--amber {
      background: var(--color-warning);
    }
    .seg--violet {
      background: var(--color-accent-700);
    }
    .seg--green {
      background: var(--color-success);
    }
    .seg--cyan {
      background: var(--color-accent);
    }
    .seg.running {
      background: repeating-linear-gradient(135deg, var(--color-accent) 0 6px, var(--color-accent-700) 6px 12px);
    }
    .seg.skipped {
      background: var(--color-neutral-500);
      opacity: 0.55;
    }
    .legend {
      font-family: var(--font-heading);
      font-size: 12px;
      color: var(--color-text-secondary);
      white-space: nowrap;
    }
    .legend .current {
      color: var(--color-accent-700);
    }
  `,
})
export class PhaseBarComponent {
  readonly phases = input.required<PhaseSegment[]>()
  readonly height = input(8)
  readonly showLegend = input(true)
  readonly ariaLabel = computed(
    () =>
      'Phases: ' +
      this.phases()
        .map((p) => {
          if (p.status === 'running') return `${p.key} running`
          if (p.status === 'waiting_human') return `${p.key} waiting for human`
          if (p.status === 'waiting_external') return `${p.key} polling`
          if (p.status === 'failed') return `${p.key} failed`
          if (p.status === 'indeterminate') return `${p.key} indeterminate`
          if (p.status === 'cancelled') return `${p.key} cancelled`
          if (p.status === 'pending') return `${p.key} waiting`
          if (p.status === 'skipped') return `${p.key} skipped, not executed`
          return `${p.key} completed`
        })
        .join(', ')
  )
}
