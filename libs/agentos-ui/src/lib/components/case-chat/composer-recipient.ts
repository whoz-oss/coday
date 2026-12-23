import { leadingMentionOf } from '../../services/case-agent-room.utils'
import { isReservedAgentName } from '../composer-autocomplete/member-mention'

/** What the user chose in the recipient pill; reset when the chat moves to another case, never stored. */
export type RecipientChoice = { kind: 'auto' } | { kind: 'agent'; agentName: string } | { kind: 'team' }

/** Why a message goes to the team only, for the hint of the pill. */
export type TeamReason = 'locked' | 'off' | 'running' | 'member' | 'unknown-mention' | 'team-only' | 'no-agent'

/**
 * Who receives the message being typed in the composer, which also tells which request is sent:
 * - `solo`: not a room, the legacy request without mode, no pill;
 * - `agent`: an `AGENT` request to that agent, which starts its turn;
 * - `command`: a `/prompt` command in a room, the legacy request without mode (the server expands it);
 * - `team`: a `HUMAN` request, nothing runs from it.
 */
export type ComposerRecipient =
  | { kind: 'solo' }
  | { kind: 'agent'; agentName: string; source: 'mention' | 'picked' | 'last' | 'default' }
  | { kind: 'command'; agentName: string | null }
  | { kind: 'team'; reason: TeamReason }

export interface RecipientInput {
  /** The raw composer text. */
  text: string
  /** The case is a room (shared with someone, or with invited agents), or the user is a guest. */
  room: boolean
  /**
   * The case is shared with another person: `@all` then means every member, so an agent named `all` is never the one
   * addressed (a legacy agent, the server refuses the name now).
   */
  shared: boolean
  /** False for a guest and for a member without Case WRITE, who cannot start an agent turn. */
  canAddressAgents: boolean
  /** A turn is running. */
  running: boolean
  choice: RecipientChoice
  /** The agent picked in the `@` suggestions. */
  pickedAgent: string | null
  invitedAgents: readonly string[]
  /** The agents of the namespace, as the `@` autocomplete loaded them. */
  knownAgents: ReadonlySet<string>
  /** The handles of the people of the case that can be mentioned. */
  memberHandles: readonly string[]
  /** The agent of the last `AgentSelectedEvent`. */
  lastAgent: string | null
  /** The default agent of the namespace. */
  defaultAgent: string | null
}

const OFF_PREFIX = /^\s*\/off(?=\s|$)/

/** Whether the text starts with `/off`, the command that sends one message to the team only. */
export function hasOffPrefix(text: string): boolean {
  return OFF_PREFIX.test(text)
}

/** The text without its leading `/off` and the whitespace after it; unchanged when there is none. */
export function stripOffPrefix(text: string): string {
  return hasOffPrefix(text) ? text.replace(/^\s*\/off\s*/, '') : text
}

/**
 * Decides who receives the message: the first rule that applies wins.
 * Solo, then locked (guest, no Case WRITE), `/off`, a `/prompt` command, a running turn, a leading `@agent` or
 * `@member`, the choice of the pill, the agent of the last turn, the default agent, else the team.
 */
export function resolveRecipient(input: RecipientInput): ComposerRecipient {
  if (!input.room) return { kind: 'solo' }
  if (!input.canAddressAgents) return { kind: 'team', reason: 'locked' }
  if (hasOffPrefix(input.text)) return { kind: 'team', reason: 'off' }

  const fallback = fallbackAgent(input)
  // A /prompt command is read before the running turn: it cannot be sent as a message to the team (the server
  // expands it for an agent), so it waits in the composer, where a running turn blocks it.
  if (input.text.trimStart().startsWith('/')) {
    return { kind: 'command', agentName: input.choice.kind === 'team' ? null : (fallback?.agentName ?? null) }
  }
  if (input.running) return { kind: 'team', reason: 'running' }

  const mention = leadingMentionOf(input.text)
  // In a shared case `@all` is a message to every member, passive and notifying them: it never calls an agent.
  if (input.shared && isReservedAgentName(mention)) return { kind: 'team', reason: 'member' }
  if (startsWithPickedAgent(input.text, input.pickedAgent)) {
    return { kind: 'agent', agentName: input.pickedAgent as string, source: 'mention' }
  }
  if (mention !== null) {
    if (input.invitedAgents.includes(mention) || input.knownAgents.has(mention)) {
      return { kind: 'agent', agentName: mention, source: 'mention' }
    }
    if (input.memberHandles.includes(mention)) return { kind: 'team', reason: 'member' }
    return { kind: 'team', reason: 'unknown-mention' }
  }

  if (input.choice.kind === 'team') return { kind: 'team', reason: 'team-only' }
  return fallback ?? { kind: 'team', reason: 'no-agent' }
}

/** Whether the text starts with `@name`, the agent picked in the suggestions: a name may hold more than `[\w-]`. */
function startsWithPickedAgent(text: string, picked: string | null): boolean {
  if (!picked) return false
  const trimmed = text.trimStart()
  const end = picked.length + 1
  return trimmed.startsWith(`@${picked}`) && (trimmed.length === end || /\s/.test(trimmed.charAt(end)))
}

/** The agent a message without mention reaches: the one picked in the pill, else the last one, else the default. */
function fallbackAgent(input: RecipientInput): Extract<ComposerRecipient, { kind: 'agent' }> | null {
  if (input.choice.kind === 'agent') return { kind: 'agent', agentName: input.choice.agentName, source: 'picked' }
  if (input.lastAgent) return { kind: 'agent', agentName: input.lastAgent, source: 'last' }
  if (input.defaultAgent) return { kind: 'agent', agentName: input.defaultAgent, source: 'default' }
  return null
}
