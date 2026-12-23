import { booleanAttribute, computed, Directive, inject, input } from '@angular/core'
import { DS_FORM_FIELD } from '../form-field/form-field-context'
import { DS_SEARCH_FIELD } from '../search-field/search-field-context'

/**
 * dsControl — the skin of every text control (input, select, textarea).
 *
 * The look is the global `.ds-control` of styles/_primitives.scss, including the validation state: a touched
 * invalid control (or one with aria-invalid="true") gets the error border, so a page never styles it itself.
 * `mono` switches to the skin's monospace (code, paths, JSON).
 *
 * Inside a `ds-form-field` the control reads the field: `aria-describedby` (hint and error shown), `aria-invalid`
 * (an error is shown) and `aria-required` (the field is required) are computed, never written by the page.
 * Outside a field, or for one row of a group, `invalid` forces the invalid state and `describedBy` lists the ids
 * of the visible hint / error (appended to the field ones when there is a field).
 *
 * Inside a `ds-search-field` the control reserves room for the search icon and the clear button (`ds-control--search`).
 *
 * The control also opts out of password managers (1Password, LastPass, Bitwarden, Dashlane): every field of the
 * settings pages is configuration, never the user's own credentials, so no inline autofill popup is wanted on it.
 */
@Directive({
  selector: 'input[dsControl], select[dsControl], textarea[dsControl]',
  host: {
    class: 'ds-control',
    '[class.ds-control--mono]': 'mono()',
    '[class.ds-control--search]': '!!searchField',
    '[attr.aria-invalid]': "isInvalid() ? 'true' : null",
    '[attr.aria-describedby]': 'describedByIds()',
    '[attr.aria-required]': "field?.required() ? 'true' : null",
    'data-1p-ignore': 'true',
    'data-lpignore': 'true',
    'data-bwignore': 'true',
    'data-form-type': 'other',
  },
})
export class ControlDirective {
  protected readonly field = inject(DS_FORM_FIELD, { optional: true })
  protected readonly searchField = inject(DS_SEARCH_FIELD, { optional: true })

  readonly mono = input(false, { transform: booleanAttribute })
  /** Forces the invalid state (a row of a group, a control outside a field); undefined = the field decides. */
  readonly invalid = input<boolean | undefined>(undefined)
  /** Extra ids appended to the field ones (a hint projected by the page, a dialog-level error). */
  readonly describedBy = input<string | null>(null)

  protected readonly isInvalid = computed(() => this.invalid() ?? this.field?.invalid() ?? false)
  protected readonly describedByIds = computed(
    () => [this.field?.describedBy(), this.describedBy()].filter(Boolean).join(' ') || null
  )
}
