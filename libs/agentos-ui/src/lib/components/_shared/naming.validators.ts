import { AbstractControl, ValidationErrors, ValidatorFn } from '@angular/forms'
import { isReservedAgentName } from '../composer-autocomplete/member-mention'

/**
 * Agent name: letters `A-Z` and `a-z`, digits, `-` and `_`, nothing else (WZ-36434).
 * The backend enforces the same pattern (`AgentConfigNameRule`): keep both in sync.
 */
export const AGENT_NAME = /^[A-Za-z0-9_-]+$/

/** SCREAMING_UPPER_CASE: uppercase letters and digits, words separated by single underscores. */
export const SCREAMING_CASE_NAME = /^[A-Z][A-Z0-9]*(_[A-Z0-9]+)*$/

export const AGENT_NAME_HINT =
  'Allowed characters: letters A-Z and a-z, digits 0-9, hyphen (-) and underscore (_). No spaces or accents.'

export const SCREAMING_CASE_NAME_HINT =
  'SCREAMING_UPPER_CASE: uppercase letters and digits, words separated by single underscores (e.g. ATLASSIAN_JIRA).'

export function isScreamingCaseName(value: string): boolean {
  return SCREAMING_CASE_NAME.test(value)
}

/**
 * Shared factory of the naming validators.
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

/** Error key: `agentName`, or `agentNameReserved` for `all` (the `@all` mention). */
export function agentNameValidator(grandfathered: () => string | null = () => null): ValidatorFn {
  const patternValidator = namingValidator(AGENT_NAME, 'agentName', grandfathered)
  return (control: AbstractControl<string | null>): ValidationErrors | null => {
    const invalid = patternValidator(control)
    if (invalid) return invalid
    const value = (control.value ?? '').trim()
    // Mirror of `AgentConfigNameRule.isReserved`: `all` is the `@all` mention. An unchanged legacy name stays allowed.
    return isReservedAgentName(value) && value !== (grandfathered() ?? '').trim() ? { agentNameReserved: true } : null
  }
}

/** Error key: `screamingCaseName`. */
export function screamingCaseNameValidator(grandfathered: () => string | null = () => null): ValidatorFn {
  return namingValidator(SCREAMING_CASE_NAME, 'screamingCaseName', grandfathered)
}
