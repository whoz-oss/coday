import { ChangeDetectionStrategy, Component, input, output } from '@angular/core'
import { MatIcon } from '@angular/material/icon'
import { ControlDirective } from '../control/control.directive'
import { IconButtonDirective } from '../icon-button/icon-button.directive'

export interface MemberRoleOption {
  value: string
  label: string
}

/**
 * ds-member-row — one member of a roster: name, a secondary line, a role picker and a remove button.
 *
 * Presentational: the host owns the list and applies `valueChange` / `removed`.
 */
@Component({
  selector: 'ds-member-row',
  imports: [ControlDirective, IconButtonDirective, MatIcon],
  template: `
    <div class="ds-member">
      <div class="ds-member__info">
        <span class="ds-member__name">{{ label() }}</span>
        @if (detail()) {
          <span class="ds-member__detail">{{ detail() }}</span>
        }
      </div>
      <select
        dsControl
        class="ds-control--auto ds-member__role"
        [attr.aria-label]="'Role of ' + label()"
        (change)="onRoleChange($event)"
      >
        @for (option of options(); track option.value) {
          <option [value]="option.value" [selected]="option.value === value()">{{ option.label }}</option>
        }
      </select>
      <button dsIconButton variant="danger" size="sm" [label]="'Remove ' + label()" (click)="removed.emit()">
        <mat-icon aria-hidden="true">close</mat-icon>
      </button>
    </div>
  `,
  styleUrl: './member-row.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class MemberRowComponent {
  readonly label = input.required<string>()
  /** A secondary line (an email), shown when it adds something to the label. */
  readonly detail = input<string>('')
  readonly value = input.required<string>()
  readonly options = input.required<ReadonlyArray<MemberRoleOption>>()

  readonly valueChange = output<string>()
  readonly removed = output<void>()

  protected onRoleChange(event: Event): void {
    this.valueChange.emit((event.target as HTMLSelectElement).value)
  }
}
