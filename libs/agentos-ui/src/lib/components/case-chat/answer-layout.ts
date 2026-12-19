import { TimelineItem } from './case-chat.models'

/** A message of the timeline. */
export type MessageItem = Extract<TimelineItem, { kind: 'message' }>

/** An answer of an agent, as opposed to a message of a person or one being re-run. */
function isAgentAnswer(item: TimelineItem): item is MessageItem {
  return item.kind === 'message' && item.event.actor.role === 'AGENT' && !item.pending
}

/**
 * Folds the answers an agent wrote around its tool calls into one, the layout where the answer is a single block.
 *
 * A run is the answers of one agent that follow each other, with only tool calls between them, all of the same run of
 * the agent (open or over, see `runOpen`): any other item (a message of someone else, a question, a notice, a
 * delegation...) ends it. A run of several answers becomes one, at
 * the place of the last: [mergeRun] builds it from the whole run. A single answer, and everything else, is kept as it
 * is.
 *
 * Runs on the items before the tool calls are grouped, which is why both kinds of tool item are let through.
 */
export function foldAgentAnswers(
  items: TimelineItem[],
  mergeRun: (run: MessageItem[]) => MessageItem
): TimelineItem[] {
  const dropped = new Set<TimelineItem>()
  const replacedBy = new Map<TimelineItem, TimelineItem>()
  let run: MessageItem[] = []

  const closeRun = (): void => {
    const last = run[run.length - 1]
    if (last && run.length > 1) {
      run.slice(0, -1).forEach((answer) => dropped.add(answer))
      replacedBy.set(last, mergeRun(run))
    }
    run = []
  }

  for (const item of items) {
    if (isAgentAnswer(item)) {
      if (run[0] && (run[0].event.actor.id !== item.event.actor.id || !!run[0].runOpen !== !!item.runOpen)) closeRun()
      run.push(item)
    } else if (item.kind !== 'tool' && item.kind !== 'toolGroup') {
      closeRun()
    }
  }
  closeRun()

  return items.filter((item) => !dropped.has(item)).map((item) => replacedBy.get(item) ?? item)
}
