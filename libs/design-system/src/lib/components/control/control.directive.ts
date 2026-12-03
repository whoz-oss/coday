import { booleanAttribute, Directive, input } from '@angular/core'

/**
 * dsControl — the skin of every text control (input, select, textarea) of the settings pages.
 *
 * The look is the global `.ds-control` of styles/_primitives.scss, including the validation state: a touched
 * invalid control (or one with aria-invalid="true") gets the error border, so a page never styles it itself.
 * `mono` switches to the skin's monospace (code, paths, JSON).
 *
 * The control also opts out of password managers (1Password, LastPass, Bitwarden, Dashlane): every field of the
 * settings pages is configuration, never the user's own credentials, so no inline autofill popup is wanted on it.
 */
@Directive({
  selector: 'input[dsControl], select[dsControl], textarea[dsControl]',
  host: {
    class: 'ds-control',
    '[class.ds-control--mono]': 'mono()',
    'data-1p-ignore': 'true',
    'data-lpignore': 'true',
    'data-bwignore': 'true',
    'data-form-type': 'other',
  },
})
export class ControlDirective {
  readonly mono = input(false, { transform: booleanAttribute })
}
