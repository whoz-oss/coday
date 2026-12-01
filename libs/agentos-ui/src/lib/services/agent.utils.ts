import { AgentConfig } from '@whoz-oss/agentos-api-client'

/**
 * One agent per name: a namespace-level agent (with a `namespaceId`) shadows a platform-level one of the same name,
 * as the server resolves it when the agent runs. Names are compared case-insensitively; the order of first
 * appearance is kept.
 */
export function shadowAgents(agents: AgentConfig[]): AgentConfig[] {
  const byName = new Map<string, AgentConfig>()
  for (const agent of agents) {
    const key = agent.name.toLowerCase()
    const kept = byName.get(key)
    // Map keeps the insertion order of the first appearance when a key is overwritten.
    if (!kept || (!kept.namespaceId && agent.namespaceId)) byName.set(key, agent)
  }
  return [...byName.values()]
}

/**
 * Filters agents by prefix against name and description, sorted with name matches first.
 *
 * Ordering:
 * 1. Agents whose **name** starts with the prefix (sorted alphabetically)
 * 2. Agents whose **description** contains the prefix but name doesn't match (sorted alphabetically)
 *
 * @param agents  The full list of effective agents.
 * @param prefix  The user-typed prefix after `@`.
 */
export function filterAndSortAgents(agents: AgentConfig[], prefix: string): AgentConfig[] {
  const lower = prefix.toLowerCase()
  const nameMatches: AgentConfig[] = []
  const descMatches: AgentConfig[] = []

  for (const a of agents) {
    if (a.name.toLowerCase().startsWith(lower)) {
      nameMatches.push(a)
    } else if (a.description?.toLowerCase().includes(lower)) {
      descMatches.push(a)
    }
  }

  return [...nameMatches, ...descMatches]
}
