import { SupervisorMessage, SupervisorToolCall } from '../../core/models'
import {
  groupSupervisorMessages,
  summarizeSupervisorToolGroup,
  supervisorToolRunKey,
} from './supervisor-tool-groups'

const call = (
  tool: string,
  status: string = 'ok',
  summary: string = '',
  durationMs?: number
): SupervisorToolCall => ({
  tool,
  status,
  summary,
  durationMs,
})

const toolMsg = (
  id: string,
  tool: string,
  status: string = 'ok',
  summary: string = '',
  durationMs?: number
): SupervisorMessage => ({
  id,
  role: 'tool',
  content: `${tool} ${summary}`.trim(),
  at: '2026-04-12T09:00:00Z',
  toolCall: call(tool, status, summary, durationMs),
})

const textMsg = (id: string, role: 'user' | 'agent' | 'supervisor' = 'agent'): SupervisorMessage => ({
  id,
  role,
  content: 'hello',
  at: '2026-04-12T09:00:00Z',
})

describe('groupSupervisorMessages', () => {
  it('leaves a lone tool call ungrouped', () => {
    const items = groupSupervisorMessages([textMsg('m-1', 'user'), toolMsg('t-1', 'get_workflow'), textMsg('m-2')])

    expect(items.map((item) => item.kind)).toEqual(['message', 'tool', 'message'])
  })

  it('groups two or more consecutive tool calls into one toolGroup', () => {
    const items = groupSupervisorMessages([
      textMsg('m-1', 'user'),
      toolMsg('t-1', 'get_workflow'),
      toolMsg('t-2', 'sweep_watch'),
      toolMsg('t-3', 'start_workflow'),
    ])

    expect(items).toHaveLength(2)
    expect(items[1]).toEqual({
      kind: 'toolGroup',
      groupId: 'tool-group-t-1',
      messages: [toolMsg('t-1', 'get_workflow'), toolMsg('t-2', 'sweep_watch'), toolMsg('t-3', 'start_workflow')],
      calls: [call('get_workflow'), call('sweep_watch'), call('start_workflow')],
    })
  })

  it('splits runs across user or agent messages', () => {
    const items = groupSupervisorMessages([
      toolMsg('t-1', 'get_workflow'),
      toolMsg('t-2', 'list_workflows'),
      textMsg('m-1', 'agent'),
      toolMsg('t-3', 'sweep_watch'),
      textMsg('m-2', 'user'),
      toolMsg('t-4', 'start_workflow'),
      toolMsg('t-5', 'get_workstream'),
    ])

    expect(items.map((item) => item.kind)).toEqual(['toolGroup', 'message', 'tool', 'message', 'toolGroup'])
  })

  it('keeps the groupId stable as new tool calls arrive', () => {
    const two = groupSupervisorMessages([toolMsg('t-1', 'get_workflow'), toolMsg('t-2', 'list_workflows')])[0]
    const four = groupSupervisorMessages([
      toolMsg('t-1', 'get_workflow'),
      toolMsg('t-2', 'list_workflows'),
      toolMsg('t-3', 'sweep_watch'),
      toolMsg('t-4', 'start_workflow'),
    ])[0]

    expect(two?.kind === 'toolGroup' && two.groupId).toBe(supervisorToolRunKey('t-1'))
    expect(four?.kind === 'toolGroup' && four.groupId).toBe(supervisorToolRunKey('t-1'))
  })

  it('returns an empty list for empty input', () => {
    expect(groupSupervisorMessages([])).toEqual([])
  })
})

describe('summarizeSupervisorToolGroup', () => {
  it('surfaces the last running tool while a call is still in flight', () => {
    const summary = summarizeSupervisorToolGroup([
      call('get_workflow', 'ok', '{"workflowId":"1"}', 12),
      call('start_workflow', 'running', '{"ticket":"WZ-1"}'),
      call('sweep_watch', 'running', '{"id":"w-1"}'),
    ])

    expect(summary).toEqual({
      total: 3,
      running: 2,
      failed: 0,
      held: 0,
      label: 'sweep_watch',
      detail: '{"id":"w-1"}',
      status: 'running',
      liveTool: 'sweep_watch',
    })
  })

  it('summarizes completed tools with distinct names, +n more, and total duration', () => {
    const summary = summarizeSupervisorToolGroup([
      call('get_workflow', 'ok', '{}', 8),
      call('sweep_watch', 'ok', '{}', 21),
      call('get_workflow', 'ok', '{}', 56),
      call('start_workflow', 'failed', '{}', 5),
      call('list_workflows', 'ok', '{}', 11),
      call('get_workstream', 'ok', '{}', 18),
    ])

    expect(summary).toEqual({
      total: 6,
      running: 0,
      failed: 1,
      held: 0,
      label: 'Used 6 tools',
      detail: 'get_workflow · sweep_watch · start_workflow · +2 more',
      totalDuration: '119ms',
      status: 'failed',
    })
  })

  it('uses held status when no call failed and at least one is held or asked', () => {
    const summary = summarizeSupervisorToolGroup([
      call('sequence_after', 'held', 'WZ-2 after WZ-1'),
      call('complete_sweep', 'ok', 'done'),
    ])

    expect(summary.status).toBe('held')
    expect(summary.held).toBe(1)
    expect(summary.totalDuration).toBeUndefined()
  })

  it('uses the singular for one tool', () => {
    expect(summarizeSupervisorToolGroup([call('get_workflow', 'ok', '{}', 10)]).label).toBe('Used 1 tool')
  })
})
