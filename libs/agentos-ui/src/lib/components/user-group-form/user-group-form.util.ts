/**
 * Diffs the original member set against the selected one, producing the add/remove lists an
 * update request expects.
 */
export function computeMemberDiff(original: string[], selected: string[]): { toAdd: string[]; toRemove: string[] } {
  const originalSet = new Set(original)
  const selectedSet = new Set(selected)
  return {
    toAdd: selected.filter((id) => !originalSet.has(id)),
    toRemove: original.filter((id) => !selectedSet.has(id)),
  }
}

/** Best display label for a user: "First Last" when available, else the external id. */
export function memberLabel(user: { firstname?: string; lastname?: string; externalId: string }): string {
  const name = [user.firstname, user.lastname].filter(Boolean).join(' ').trim()
  return name || user.externalId
}

/**
 * Orders the agents of one block of the form: the ones already deployed to the group first, then the
 * others, each part A to Z (case and accents ignored, numbers in numeric order).
 *
 * Computed once per load by the caller, so a row never jumps under the pointer while the user ticks boxes.
 */
export function orderAgentsForGroup<T extends { id?: string; name: string }>(
  agents: readonly T[],
  addedIds: ReadonlySet<string>
): T[] {
  const byName = (a: T, b: T) => a.name.localeCompare(b.name, undefined, { sensitivity: 'base', numeric: true })
  const added = agents.filter((agent) => addedIds.has(agent.id ?? '')).sort(byName)
  const others = agents.filter((agent) => !addedIds.has(agent.id ?? '')).sort(byName)
  return [...added, ...others]
}
