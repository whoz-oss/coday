import { InjectionToken, Signal } from '@angular/core'

/**
 * What a ds-form-field tells the control it contains. Provided by FormFieldComponent, read by ControlDirective
 * (the same mechanism as `matInput` inside `mat-form-field`), so a page never writes the ARIA wiring itself.
 */
export interface DsFormFieldContext {
  /** Ids of the hint and of the error, those currently shown only, space-separated; null when none. */
  readonly describedBy: Signal<string | null>
  /** True while the field shows an error. */
  readonly invalid: Signal<boolean>
  /** True when the field is marked required. */
  readonly required: Signal<boolean>
}

export const DS_FORM_FIELD = new InjectionToken<DsFormFieldContext>('DS_FORM_FIELD')
