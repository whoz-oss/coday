import { AgentConfig } from '@whoz-oss/agentos-api-client'
import { AutocompleteDataSource, AutocompleteItem } from '@whoz-oss/design-system'
import { Observable, of } from 'rxjs'

/** Most suggestions listed at once. */
export const MAX_AGENT_SUGGESTIONS = 20

/**
 * In-memory autocomplete over the agents a user can invite into a case (the agents of the namespace they may use),
 * leaving out the ones already invited.
 *
 * The item `id` is the agent's name: it is what the invitation endpoint takes, and an agent config may have no id.
 * A query matches the name or the description of the agent, case-insensitively; the agents whose name starts with
 * it come first. Both accessors are read at each search, so the source always follows the current selection.
 */
export class CaseAgentAutocompleteDataSource implements AutocompleteDataSource {
  constructor(
    private readonly candidates: () => AgentConfig[],
    private readonly excludedNames: () => Set<string>
  ) {}

  search(query: string): Observable<AutocompleteItem[]> {
    const wanted = query.trim().toLowerCase()
    const excluded = this.excludedNames()
    const matching = this.candidates()
      .filter((agent) => !!agent.name && !excluded.has(agent.name))
      .filter(
        (agent) =>
          agent.name.toLowerCase().includes(wanted) || (agent.description ?? '').toLowerCase().includes(wanted)
      )
    const byNamePrefix = (agent: AgentConfig): number => (agent.name.toLowerCase().startsWith(wanted) ? 0 : 1)
    const items = [...matching]
      .sort((a, b) => byNamePrefix(a) - byNamePrefix(b))
      .slice(0, MAX_AGENT_SUGGESTIONS)
      .map((agent) => ({ id: agent.name, name: agent.name, description: agent.description }))
    return of(items)
  }
}
