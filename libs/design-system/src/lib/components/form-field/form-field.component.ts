import { booleanAttribute, ChangeDetectionStrategy, Component, computed, forwardRef, input } from '@angular/core'
import { DS_FORM_FIELD, DsFormFieldContext } from './form-field-context'

let nextFieldId = 0

/**
 * ds-form-field — a label, one control, a hint and an error, laid out the same way on every form.
 *
 * ```html
 * <ds-form-field label="Name" controlId="ns-name" required hint="Shown in the list." [error]="nameError()">
 *   <input dsControl id="ns-name" [formControl]="name" />
 * </ds-form-field>
 * ```
 *
 * What is projected (the control, and any extra `<p class="ds-hint">`) goes between the label and the `hint`.
 *
 * What the field wires by itself (read by the `dsControl` it contains):
 * - the label targets the control (`for` = `controlId`);
 * - `aria-describedby` lists the hint and the error that are currently shown (own ids when `hintId` / `errorId` are
 *   not given);
 * - `aria-invalid="true"` while an error is shown, `aria-required="true"` from `required`.
 *
 * A label without `controlId` names a GROUP of controls (custom headers, a key/value list, a checkbox group): the host
 * becomes `role="group"` labelled by it.
 *
 * Never write `aria-describedby` / `aria-invalid` on a control inside a field: use the `invalid` and `describedBy`
 * inputs of `dsControl` for a control outside a field, or for one row of a group.
 */
@Component({
  selector: 'ds-form-field',
  providers: [{ provide: DS_FORM_FIELD, useExisting: forwardRef(() => FormFieldComponent) }],
  template: `
    @if (label()) {
      @if (controlId()) {
        <label class="ds-field__label" [attr.for]="controlId()">
          {{ label() }}
          @if (required()) {
            <span class="ds-field__required" aria-hidden="true">*</span>
          }
          @if (labelHint()) {
            <span class="ds-field__label-hint">{{ labelHint() }}</span>
          }
        </label>
      } @else {
        <span class="ds-field__label" [id]="labelId">
          {{ label() }}
          @if (required()) {
            <span class="ds-field__required" aria-hidden="true">*</span>
          }
          @if (labelHint()) {
            <span class="ds-field__label-hint">{{ labelHint() }}</span>
          }
        </span>
      }
    }
    <ng-content />
    @if (hint()) {
      <p class="ds-hint" [id]="resolvedHintId()">{{ hint() }}</p>
    }
    @if (error()) {
      <p class="ds-error" role="alert" [id]="resolvedErrorId()">{{ error() }}</p>
    }
  `,
  styleUrl: './form-field.component.scss',
  host: {
    '[class.ds-field--grow]': 'grow()',
    '[attr.role]': 'isGroup() ? "group" : null',
    '[attr.aria-labelledby]': 'isGroup() ? labelId : null',
  },
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class FormFieldComponent implements DsFormFieldContext {
  private readonly uid = ++nextFieldId
  readonly labelId = `ds-field-${this.uid}-label`

  readonly label = input<string>('')
  /** Id of the control, for the label's `for`. Leave empty when the field holds a group of controls. */
  readonly controlId = input<string>('')
  readonly required = input(false, { transform: booleanAttribute })
  /** Muted text next to the label ("optional", a unit). */
  readonly labelHint = input<string>('')
  readonly hint = input<string | null>(null)
  /** Optional: the field generates its own id when empty. */
  readonly hintId = input<string>('')
  /** The validation message; the field shows nothing while it is empty. */
  readonly error = input<string | null>(null)
  /** Optional: the field generates its own id when empty. */
  readonly errorId = input<string>('')
  /** Takes the free width of a row of fields. */
  readonly grow = input(false, { transform: booleanAttribute })

  protected readonly resolvedHintId = computed(() => this.hintId() || `ds-field-${this.uid}-hint`)
  protected readonly resolvedErrorId = computed(() => this.errorId() || `ds-field-${this.uid}-error`)
  protected readonly isGroup = computed(() => !!this.label() && !this.controlId())

  readonly describedBy = computed(
    () =>
      [this.hint() ? this.resolvedHintId() : null, this.error() ? this.resolvedErrorId() : null]
        .filter(Boolean)
        .join(' ') || null
  )
  readonly invalid = computed(() => !!this.error())
}
