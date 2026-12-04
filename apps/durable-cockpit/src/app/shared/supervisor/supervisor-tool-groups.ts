import { SupervisorMessage, SupervisorToolCall } from '../../core/models'
import { formatDuration } from './narrative'

/** How many distinct tool names the collapsed summary of a finished group lists. */
const DETAIL_TOOL_COUNT = 3

export type SupervisorChatItem =
  | { kind: 'message'; message: SupervisorMessage }
  | { kind: 'tool'; message: SupervisorMessage; toolCall: SupervisorToolCall }
  | { kind: 'toolGroup'; groupId: string; messages: SupervisorMessage[]; calls: SupervisorToolCall[] }

export interface SupervisorToolGroupSummary {
  total: number
  running: number
  failed: number
  held: number
  /** Headline: the live running tool while one is active, `Used n tools` once all are done. */
  label: string
  /** Muted detail: distinct tool names, `+n more` beyond the cap. Empty while running. */
  detail: string
  /** Sum of known call durations when all calls are finished and at least one reported a duration. */
  totalDuration?: string
  /** Overall tone for the leading icon (`running`, `failed`, `held`, `ok`). */
  status: 'running' | 'failed' | 'held' | 'ok'
  /** Name of the live tool when running (to pick a matching icon). */
  liveTool?: string
}

/**
 * Identity of a run of tool calls, derived from its first message id: a lone tool call and the group it grows into
 * share the same key, so Angular keeps the entry alive and expanded state survives live updates as new calls arrive.
 */
export function supervisorToolRunKey(firstId: string): string {
  return `tool-group-${firstId}`
}

/**
 * Collapses every run of two or more consecutive tool messages (`role === 'tool'` with a `toolCall`) into one
 * `toolGroup` item, mirroring `groupToolCalls` in Coday's case chat.
 *
 * A lone tool call stays as a single `tool` item, and any non-tool message ends a run.
 */
export function groupSupervisorMessages(messages: SupervisorMessage[]): SupervisorChatItem[] {
  const result: SupervisorChatItem[] = []
  let runMessages: SupervisorMessage[] = []
  let runCalls: SupervisorToolCall[] = []

  const flush = (): void => {
    const firstMsg = runMessages[0]
    const firstCall = runCalls[0]
    if (firstMsg && firstCall && runMessages.length === 1) {
      result.push({ kind: 'tool', message: firstMsg, toolCall: firstCall })
    } else if (firstMsg) {
      result.push({
        kind: 'toolGroup',
        groupId: supervisorToolRunKey(firstMsg.id),
        messages: runMessages,
        calls: runCalls,
      })
    }
    runMessages = []
    runCalls = []
  }

  for (const message of messages) {
    if (message.role === 'tool' && message.toolCall) {
      runMessages.push(message)
      runCalls.push(message.toolCall)
    } else {
      flush()
      result.push({ kind: 'message', message })
    }
  }
  flush()

  return result
}

export function summarizeSupervisorToolGroup(calls: SupervisorToolCall[]): SupervisorToolGroupSummary {
  const total = calls.length
  const runningCalls = calls.filter((c) => c.status === 'running')
  const running = runningCalls.length
  const failed = calls.filter((c) => c.status === 'failed').length
  const held = calls.filter((c) => c.status === 'held' || c.status === 'asked').length

  const live = runningCalls[runningCalls.length - 1]
  if (live) {
    return {
      total,
      running,
      failed,
      held,
      label: live.tool,
      detail: live.summary,
      status: 'running',
      liveTool: live.tool,
    }
  }

  const distinctTools = [...new Set(calls.map((c) => c.tool))]
  const shown = distinctTools.slice(0, DETAIL_TOOL_COUNT).join(' · ')
  const more = distinctTools.length - DETAIL_TOOL_COUNT

  let durationSum = 0
  let hasDuration = false
  for (const call of calls) {
    if (call.durationMs !== undefined && call.durationMs >= 0) {
      durationSum += call.durationMs
      hasDuration = true
    }
  }

  const status: SupervisorToolGroupSummary['status'] = failed > 0 ? 'failed' : held > 0 ? 'held' : 'ok'

  return {
    total,
    running,
    failed,
    held,
    label: `Used ${total} ${total === 1 ? 'tool' : 'tools'}`,
    detail: more > 0 ? `${shown} · +${more} more` : shown,
    totalDuration: hasDuration ? formatDuration(durationSum) : undefined,
    status,
  }
}
