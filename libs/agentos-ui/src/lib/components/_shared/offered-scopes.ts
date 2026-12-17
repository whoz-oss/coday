export interface ScopeOption<S extends string> {
  value: S
  label: string
}

/**
 * The scope radios a create form renders, by whitelist so that an unknown scope is never offered. The server stays
 * the authority: this only stops the UI from offering what it would refuse.
 *
 * - platform mode (`/admin` routes): the platform scope only.
 * - namespace page: personal scopes for every role, the namespace-shared scope for an Admin only, never platform.
 * - edit mode: every option, so that the locked radio shows the scope of the loaded resource.
 */
export function offeredScopes<S extends string>(
  options: ReadonlyArray<ScopeOption<S>>,
  context: { isPlatformMode: boolean; isEditMode: boolean; isAdmin: boolean }
): ReadonlyArray<ScopeOption<S>> {
  if (context.isPlatformMode) return options.filter((option) => option.value === 'platform')
  if (context.isEditMode) return options
  return options.filter(
    (option) =>
      option.value === 'userOnNs' || option.value === 'userGlobal' || (option.value === 'namespace' && context.isAdmin)
  )
}
