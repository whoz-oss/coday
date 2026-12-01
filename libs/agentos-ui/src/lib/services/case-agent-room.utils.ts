/**
 * The agent a message is addressed to by its first word (`@Architect what do you think?`), or null when it does not
 * start with a mention. A mention ends at a space or at the end of the text, like the one the composer inserts.
 */
export function leadingMentionOf(text: string): string | null {
  return /^@([\w-]+)(?=\s|$)/.exec(text.trimStart())?.[1] ?? null
}

/** Whether two lists name the same agents, whatever their order. */
export function sameAgentNames(a: readonly string[], b: readonly string[]): boolean {
  if (a.length !== b.length) return false
  const known = new Set(a)
  return b.every((name) => known.has(name))
}

/** What the user is told when giving the floor is refused, by HTTP status; the server's message is used for a 400. */
export function yieldFloorErrorMessage(status: number | undefined, serverMessage?: string): string {
  switch (status) {
    case 400:
      return serverMessage ?? 'This agent is not available to you in this namespace.'
    case 403:
      return 'Only a case admin can give the floor to an agent.'
    case 409:
      return 'A turn is already running, or this hand is no longer up. Try again once the case is idle.'
    default:
      return 'The floor could not be given to the agent. Try again.'
  }
}
