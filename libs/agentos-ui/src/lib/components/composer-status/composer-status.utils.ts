import type { EnterKeyBehavior } from '../../services/user-preferences.service'
import type { AgentActivity } from '../agent-activity/agent-activity.models'
import { formatElapsed } from '../voice-recorder/voice-recorder.utils'

/** Key label that sends the message in `send` mode. */
export const SEND_KEY = '↵'
/** Key label that sends the message in `newline` mode. */
export const SEND_KEY_NEWLINE_MODE = 'Ctrl/Cmd+↵'
export const NEW_LINE_KEY = '⇧↵'
export const CANCEL_KEY = 'Esc'
export const BTW_KEY = '/btw'
export const MENTION_KEY = '@'
export const MENTION_AGENT_KEY = '@agent'
export const OFF_KEY = '/off'

export const GUEST_STATE_TEXT = 'Guest · people only'

/** `@all` is announced as a broadcast when it notifies more people than this. */
export const BROADCAST_THRESHOLD = 10

export function broadcastText(count: number): string {
  return `@all will notify a large number of people (${count})`
}

export interface ComposerStatusContext {
  /** A failure to show (row 1). `retryable`: a failed send that Retry can resubmit. */
  error?: { text: string; retryable: boolean } | null
  /** A blocking warning (row 2), e.g. 'Wait for the agent to finish'. */
  warning?: string | null
  /** Something to know about the last send, without a failure (row 2b): the message went to the team instead. */
  info?: string | null
  /** A voice message is being recorded (row 3). */
  recording?: { elapsedMs: number } | null
  /**
   * The draft mentions `@all` (row 4): `count` is the number of people it notifies. Only announced above
   * [BROADCAST_THRESHOLD]; informative, it never blocks the send.
   */
  broadcast?: { count: number } | null
  /** What the running agent is doing; set only while a turn runs (row 5). */
  activity?: AgentActivity | null
  /** Name of the first agent with a raised hand (row 6), and how many hands are up. */
  raisedHand?: { agentName: string; count: number } | null
  /** The user is a guest: people only (row 7). */
  guest?: boolean
  /** Invited agents listen, and the case is NOT shared with people (row 8). */
  room?: boolean
  /** The case is shared with other people (row 9). */
  team?: boolean
  /**
   * A message typed now reaches an agent by default (rows 8 and 9): the useful hint is then how to talk to the team
   * only, not how to get a reply.
   */
  defaultAgent?: boolean
  /** `(pointer: coarse)`: no key hints. */
  touch?: boolean
  enterKeyBehavior: EnterKeyBehavior
}

export type ComposerStateKind = 'error' | 'warning' | 'info' | 'recording' | 'broadcast' | 'activity' | 'hand' | 'guest'

export interface ComposerState {
  kind: ComposerStateKind
  text: string
  /** Error only: offer Retry. */
  retry?: boolean
  /** Activity only: the step the agent is on. */
  activity?: AgentActivity
}

export interface ComposerHintPart {
  key: string
  label: string
}

export interface ComposerHint {
  parts: ComposerHintPart[]
}

export interface ComposerStatus {
  state: ComposerState | null
  hint: ComposerHint | null
}

function hint(...parts: ComposerHintPart[]): ComposerHint {
  return { parts }
}

/**
 * The single state and the single hint of the status line above a composer.
 *
 * One ordered list: the first matching row wins. Rows 1–7 give a state and its hint, rows 8–10 give only a hint.
 *
 * | #  | Condition       | State                        | Hint                                  |
 * |----|-----------------|------------------------------|---------------------------------------|
 * | 1  | error           | error (+ Retry if retryable) | none                                  |
 * | 2  | warning         | warning                      | none                                  |
 * | 2b | info            | info                         | none                                  |
 * | 3  | recording       | recording + elapsed          | send key, Esc (not on touch)          |
 * | 4  | broadcast       | @all notifies many people    | @ agent or teammate (not for guest)   |
 * | 5  | activity        | agent activity               | /btw (not for a guest)                |
 * | 6  | raisedHand      | hand raised                  | @agent give the floor (not for guest) |
 * | 7  | guest           | guest                        | none                                  |
 * | 8  | room            | none                         | @agent to get a reply (/off team only |
 * |    |                 |                              | when a message reaches an agent)      |
 * | 9  | team            | none                         | @ agent or teammate (same /off hint)  |
 * | 10 | not touch       | none                         | send and new line keys                |
 *
 * Adding a state or a hint is one row here, not a new element in a template.
 *
 * @returns `null` when there is neither a state nor a hint: the status line is then not rendered at all.
 */
export function resolveComposerStatus(context: ComposerStatusContext): ComposerStatus | null {
  const status = resolveRows(context)
  return status.state || status.hint ? status : null
}

function resolveRows(context: ComposerStatusContext): ComposerStatus {
  const {
    error,
    warning,
    info,
    recording,
    broadcast,
    activity,
    raisedHand,
    guest,
    room,
    team,
    defaultAgent,
    touch,
    enterKeyBehavior,
  } = context
  const newlineMode = enterKeyBehavior === 'newline'

  if (error?.text) {
    return { state: { kind: 'error', text: error.text, retry: error.retryable }, hint: null }
  }
  if (warning) {
    return { state: { kind: 'warning', text: warning }, hint: null }
  }
  if (info) {
    return { state: { kind: 'info', text: info }, hint: null }
  }
  if (recording) {
    return {
      state: { kind: 'recording', text: `Recording · ${formatElapsed(recording.elapsedMs)}` },
      hint: touch
        ? null
        : hint(
            { key: newlineMode ? SEND_KEY_NEWLINE_MODE : SEND_KEY, label: 'send' },
            { key: CANCEL_KEY, label: 'cancel' }
          ),
    }
  }
  if (broadcast && broadcast.count > BROADCAST_THRESHOLD) {
    return {
      state: { kind: 'broadcast', text: broadcastText(broadcast.count) },
      hint: guest ? null : team ? hint({ key: MENTION_KEY, label: 'agent or teammate' }) : null,
    }
  }
  if (activity) {
    return {
      state: { kind: 'activity', text: activity.label, activity },
      hint: guest ? null : hint({ key: BTW_KEY, label: 'side question' }),
    }
  }
  if (raisedHand) {
    const { agentName, count } = raisedHand
    return {
      state: { kind: 'hand', text: count > 1 ? `${count} hands raised` : `${agentName} raised a hand` },
      hint: guest ? null : hint({ key: `@${agentName}`, label: 'give the floor' }),
    }
  }
  if (guest) {
    return { state: { kind: 'guest', text: GUEST_STATE_TEXT }, hint: null }
  }
  if (room) {
    return {
      state: null,
      hint: defaultAgent
        ? hint({ key: OFF_KEY, label: 'team only' })
        : hint({ key: MENTION_AGENT_KEY, label: 'to get a reply' }),
    }
  }
  if (team) {
    return {
      state: null,
      hint: defaultAgent
        ? hint({ key: OFF_KEY, label: 'team only' })
        : hint({ key: MENTION_KEY, label: 'agent or teammate' }),
    }
  }
  if (!touch) {
    return {
      state: null,
      hint: newlineMode
        ? hint({ key: SEND_KEY_NEWLINE_MODE, label: 'send' }, { key: SEND_KEY, label: 'new line' })
        : hint({ key: SEND_KEY, label: 'send' }, { key: NEW_LINE_KEY, label: 'new line' }),
    }
  }
  return { state: null, hint: null }
}
