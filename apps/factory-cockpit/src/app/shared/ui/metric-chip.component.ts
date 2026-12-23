import { ChangeDetectionStrategy, Component, computed, input } from '@angular/core'
import { MatIconModule } from '@angular/material/icon'
import { MatTooltipModule } from '@angular/material/tooltip'

/** <sf-metric icon="paid" label="Coût">$1.0723</sf-metric> */
@Component({
  selector: 'sf-metric',
  imports: [MatIconModule, MatTooltipModule],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <span class="metric" [matTooltip]="tooltip()" [attr.aria-label]="tooltip()">
      <mat-icon aria-hidden="true">{{ icon() }}</mat-icon>
      <ng-content />
    </span>
  `,
  styles: `
    .metric {
      display: inline-flex;
      align-items: center;
      gap: 7px;
      height: 30px;
      padding: 0 11px;
      border-radius: var(--radius-md, 0);
      border: 1px solid var(--color-divider);
      background: var(--color-bg);
      font-family: var(--font-heading);
      font-size: 13px;
      font-weight: 600;
      color: var(--color-text);
    }
    mat-icon {
      width: 16px;
      height: 16px;
      font-size: 16px;
      color: var(--color-text-secondary);
    }
  `,
})
export class MetricChipComponent {
  readonly icon = input.required<string>()
  readonly label = input('')
  /** Null means analytics could not determine cost completeness. */
  readonly unknownCostCount = input<number | null | undefined>(undefined)

  protected readonly tooltip = computed(() => {
    const base = this.label()
    const unknown = this.unknownCostCount()
    if (unknown == null) return `${base} · analytics availability unknown`
    return unknown > 0 ? `${base} · ${unknown} round(s) with unknown cost (floor value)` : base
  })
}
