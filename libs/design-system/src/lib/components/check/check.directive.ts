import { Directive } from '@angular/core'

/**
 * dsCheck — a checkbox or radio with its text: `<label dsCheck><input type="checkbox" /> Text</label>`.
 *
 * The look is the global `.ds-check` of styles/_primitives.scss: visible focus ring on the input, disabled (greyed
 * row) and the 32 / 44 px row height are all there, so a page never styles them.
 */
@Directive({
  selector: 'label[dsCheck]',
  host: { class: 'ds-check' },
})
export class CheckDirective {}
