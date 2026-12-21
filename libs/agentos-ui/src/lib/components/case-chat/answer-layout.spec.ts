import { ActorRoleEnum, MessageEvent as CaseMessageEvent } from '@whoz-oss/agentos-api-client'
import { foldAgentAnswers, MessageItem } from './answer-layout'
import { TimelineItem, ToolCall } from './case-chat.models'

function message(id: string, role: 'AGENT' | 'USER', actorId = role === 'AGENT' ? 'agent-1' : 'user-1'): MessageItem {
  return {
    kind: 'message',
    event: {
      id,
      type: 'MessageEvent',
      actor: { id: actorId, role: role === 'AGENT' ? ActorRoleEnum.AGENT : ActorRoleEnum.USER, displayName: actorId },
    } as unknown as CaseMessageEvent,
    html: '',
    files: [],
    annotations: [],
    isFirstInGroup: false,
    isLastInGroup: false,
    pending: false,
  }
}

const tool = { kind: 'tool', call: { requestId: 't-1' } as unknown as ToolCall } as TimelineItem
const question = { kind: 'question', event: { id: 'q-1' } } as unknown as TimelineItem

/** Stands for the merged answer: carries the ids of the run, in order. */
const merge = (run: MessageItem[]): MessageItem => message(run.map((answer) => answer.event.id).join('+'), 'AGENT')

const idsOf = (items: TimelineItem[]): string[] =>
  items.map((item) => (item.kind === 'message' ? item.event.id : item.kind))

describe('foldAgentAnswers', () => {
  it('folds the answers of one agent separated by tool calls into one, at the place of the last', () => {
    const items = [message('u', 'USER'), message('a1', 'AGENT'), tool, message('a2', 'AGENT'), tool, message('a3', 'AGENT')]

    expect(idsOf(foldAgentAnswers(items, merge))).toEqual(['u', 'tool', 'tool', 'a1+a2+a3'])
  })

  it('also folds across a group of tool calls', () => {
    const group = { kind: 'toolGroup', groupId: 'g', calls: [] } as TimelineItem

    expect(idsOf(foldAgentAnswers([message('a1', 'AGENT'), group, message('a2', 'AGENT')], merge))).toEqual([
      'toolGroup',
      'a1+a2',
    ])
  })

  it('keeps a single answer, and the items that are not answers, as they are', () => {
    const items = [message('u', 'USER'), tool, message('a1', 'AGENT'), question]

    expect(foldAgentAnswers(items, merge)).toEqual(items)
  })

  it('does not fold across anything but tool calls: a person, a question, another agent', () => {
    expect(idsOf(foldAgentAnswers([message('a1', 'AGENT'), message('u', 'USER'), message('a2', 'AGENT')], merge))).toEqual([
      'a1',
      'u',
      'a2',
    ])
    expect(idsOf(foldAgentAnswers([message('a1', 'AGENT'), question, message('a2', 'AGENT')], merge))).toEqual([
      'a1',
      'question',
      'a2',
    ])
    expect(
      idsOf(foldAgentAnswers([message('a1', 'AGENT'), tool, message('b1', 'AGENT', 'agent-2')], merge))
    ).toEqual(['a1', 'tool', 'b1'])
  })

  it('leaves an answer being re-run alone', () => {
    const pending = { ...message('a2', 'AGENT'), pending: true }

    expect(idsOf(foldAgentAnswers([message('a1', 'AGENT'), tool, pending], merge))).toEqual(['a1', 'tool', 'a2'])
  })
})
