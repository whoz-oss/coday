import { ChangeDetectionStrategy, Component, input, output } from '@angular/core'
import { MatIcon } from '@angular/material/icon'
import { AvatarComponent } from '../avatar/avatar.component'
import { ControlDirective } from '../control/control.directive'
import { IconButtonDirective } from '../icon-button/icon-button.directive'
import { TagComponent } from '../tag/tag.component'

export interface MemberRoleOption {
  value: string
  label: string
}

/** The avatar of a member row: a person (photo or initials, framed in their colour) or an agent (a robot glyph). */
export type MemberAvatar =
  | {
      kind: 'person'
      src: string | null
      initials: string
      /** 0-359: the same id gives the colour of the chat. */
      hue: number
    }
  | { kind: 'agent' }

/**
 * ds-member-row — one member of a roster: an avatar, a name, a secondary line, a role (a picker, or a read-only tag)
 * and a remove button.
 *
 * Presentational: the host owns the list (`ul` / `li`), the data and applies `valueChange` / `removed`.
 *
 * `variant="card"` (default) is a bordered, tinted row (the admin rosters); `flat` is the row of a side panel: no
 * border, a tint on hover only. The avatar is data (`avatar`), not projected content: a projected glyph would carry
 * the host's style attribute and the row could not size it.
 *
 * The name span is written on one line (`prettier-ignore`): no whitespace node may sit between the label and the note, so
 * that its text is the label exactly.
 *
 * @example
 * <ds-member-row variant="flat" label="Ada Lovelace" note="(you)" roleLabel="admin" [removable]="false"
 *   [avatar]="{ kind: 'person', src: null, initials: 'AL', hue: 120 }" />
 */
@Component({
  selector: 'ds-member-row',
  imports: [AvatarComponent, ControlDirective, IconButtonDirective, MatIcon, TagComponent],
  template: `
    <div class="ds-member" [class.ds-member--flat]="variant() === 'flat'">
      @if (avatar(); as a) {
        <span
          class="ds-member__avatar"
          aria-hidden="true"
          [class.ds-member__avatar--agent]="a.kind === 'agent'"
          [style.--ds-member-hue]="a.kind === 'person' ? a.hue : null"
        >
          @if (a.kind === 'agent') {
            <span class="material-symbols-outlined">smart_toy</span>
          } @else {
            <ds-avatar [src]="a.src" [initials]="a.initials" />
          }
        </span>
      }
      <div class="ds-member__info">
        <!-- prettier-ignore -->
        <span class="ds-member__name" [attr.title]="label()">{{ label() }}@if (note()) {<span class="ds-member__note">{{ note() }}</span>}</span>
        @if (detail()) {
          <span class="ds-member__detail" [attr.title]="detailTitle() || null">{{ detail() }}</span>
        }
      </div>
      @if (options().length > 0) {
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
      } @else if (roleLabel()) {
        <ds-tag variant="neutral" class="ds-member__role-label">{{ roleLabel() }}</ds-tag>
      }
      @if (removable()) {
        <button
          dsIconButton
          variant="danger"
          size="sm"
          class="ds-member__remove"
          [label]="removeLabel() || 'Remove ' + label()"
          (click)="removed.emit()"
        >
          <mat-icon aria-hidden="true">close</mat-icon>
        </button>
      }
    </div>
  `,
  styleUrl: './member-row.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class MemberRowComponent {
  readonly label = input.required<string>()
  /** A secondary line (an email, a warning), shown when it adds something to the label. */
  readonly detail = input<string>('')
  /** The tooltip of the secondary line, when it is only a summary. */
  readonly detailTitle = input<string>('')
  /** Muted text after the name: "(you)". */
  readonly note = input<string>('')
  /** The role value of the select. */
  readonly value = input<string>('')
  /** The roles to pick from. Empty: no select. */
  readonly options = input<ReadonlyArray<MemberRoleOption>>([])
  /** A read-only role, shown as a neutral tag when there is no select. */
  readonly roleLabel = input<string>('')
  /** Whether the row has a remove button. */
  readonly removable = input(true)
  /** Accessible name of the remove button. Default: `Remove <label>`. */
  readonly removeLabel = input<string>('')
  /** The avatar. Null: none (the admin rosters). */
  readonly avatar = input<MemberAvatar | null>(null)
  /** `card` (default: bordered, tinted, the admin rosters) or `flat` (side panel: no border, a tint on hover only). */
  readonly variant = input<'card' | 'flat'>('card')

  readonly valueChange = output<string>()
  readonly removed = output<void>()

  protected onRoleChange(event: Event): void {
    this.valueChange.emit((event.target as HTMLSelectElement).value)
  }
}
