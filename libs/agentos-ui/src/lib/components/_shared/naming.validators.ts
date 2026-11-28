import { AbstractControl, ValidationErrors, ValidatorFn } from '@angular/forms'

/** Upper CamelCase (PascalCase), like `Archay`, `PM` or `SupportAgent2`. */
export const CAMEL_CASE_NAME = /^[A-Z][A-Za-z0-9]*$/

/** SCREAMING_UPPER_CASE: uppercase letters and digits, words separated by single underscores. */
export const SCREAMING_CASE_NAME = /^[A-Z][A-Z0-9]*(_[A-Z0-9]+)*$/

export const CAMEL_CASE_NAME_HINT =
  'CamelCase: starts with an uppercase letter, letters and digits only (e.g. SupportAgent).'

export const SCREAMING_CASE_NAME_HINT =
  'SCREAMING_UPPER_CASE: uppercase letters and digits, words separated by single underscores (e.g. ATLASSIAN_JIRA).'

export function isCamelCaseName(value: string): boolean {
  return CAMEL_CASE_NAME.test(value)
}

export function isScreamingCaseName(value: string): boolean {
  return SCREAMING_CASE_NAME.test(value)
}

/**
 * Shared factory of the two naming validators.
 *
 * An empty value passes: `Validators.required` keeps reporting it, and some names (the model alias) are optional.
 * [grandfathered] returns the name loaded from the edited entity or from a template (or null). That exact value
 * passes even when it breaks the rule: entities are referenced by name, so forcing a rename to save an unrelated
 * change would silently break those references.
 */
function namingValidator(pattern: RegExp, errorKey: string, grandfathered: () => string | null): ValidatorFn {
  return (control: AbstractControl<string | null>): ValidationErrors | null => {
    const value = (control.value ?? '').trim()
    if (value === '' || pattern.test(value)) return null
    return value === (grandfathered() ?? '').trim() ? null : { [errorKey]: true }
  }
}

/** Error key: `camelCaseName`. */
export function camelCaseNameValidator(grandfathered: () => string | null = () => null): ValidatorFn {
  return namingValidator(CAMEL_CASE_NAME, 'camelCaseName', grandfathered)
}

/** Error key: `screamingCaseName`. */
export function screamingCaseNameValidator(grandfathered: () => string | null = () => null): ValidatorFn {
  return namingValidator(SCREAMING_CASE_NAME, 'screamingCaseName', grandfathered)
}
