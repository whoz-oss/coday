/**
 * Models of the case "room": the agents invited into a case as silent observers, and the hands they raise.
 *
 * These endpoints are not part of the generated `agentos-api-client` yet, so their shapes are declared here, by hand,
 * after the backend contract (`CaseAgentRoomController`).
 */

/** Most agents a case can invite: the server answers 400 above it. */
export const MAX_INVITED_AGENTS = 10

/** An agent invited into a case, with the description of its configuration when it has one. */
export interface CaseInvitedAgent {
  name: string
  description?: string | null
}

/** The hand an invited agent has up: what it noticed, and when. */
export interface CaseHandRaise {
  agentName: string
  reason: string
  /** ISO timestamp. */
  raisedAt: string
}

/** The body of `PUT /api/cases/{caseId}/agents`: the whole list of invited agents. */
export interface UpdateCaseAgentsRequest {
  agentNames: string[]
}

/**
 * What a message carries in `sessionContext.handRaise` when a person gave the floor to an agent that raised its hand.
 * The server also sends the instructions it gave the agent: they are for the LLM, not shown.
 */
export interface HandRaiseContext {
  agentName: string
  reason: string
  /** Who gave the floor, as the server wrote it. */
  invitedBy?: string
}
