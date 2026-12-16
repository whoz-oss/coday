import { HttpErrorResponse } from '@angular/common/http'
import { DestroyRef, inject, Injectable, signal } from '@angular/core'
import { CaseEvent, CaseSteeringControllerService } from '@whoz-oss/agentos-api-client'
import { firstValueFrom } from 'rxjs'
import { runningAfter } from '../components/case-chat/case-chat.utils'

/** localStorage key prefix of the messages waiting for the agent: one key per message, `<caseId>.<messageId>` (#1785). */
export const STEERING_KEY_PREFIX = 'agentos.steering.'

/** A message written to the agent while it works, that the agent has not read yet. */
export interface SteeringMessage {
  /** The id its message event will have in the case. */
  id: string
  text: string
  /** When it was sent, ISO. */
  sentAt: string
  /** Id of the last status event of the case when it was sent: the run it was written to ends after this event. */
  after: string | null
}

/** [text] in front of what is being typed, apart from it by a blank line. */
export function beforeDraft(text: string, draft: string): string {
  return draft.trim() ? `${text}\n\n${draft}` : text
}

/** What was typed after [sent] while it was on its way. A draft that no longer starts with it is left as it is. */
export function withoutSent(sent: string, draft: string): string {
  const start = draft.trimStart()
  const rest = start.slice(sent.length)
  return start.startsWith(sent) && /^(\s|$)/.test(rest) ? rest.trimStart() : draft
}

/** The events of the run that followed the event [after], up to the status that ended it; null while it goes on. */
function endedRun(events: CaseEvent[], after: string | null): CaseEvent[] | null {
  const start = after === null ? 0 : events.findIndex((event) => event.id === after) + 1
  // The history is still being replayed: the ends seen so far are those of earlier runs.
  if (after !== null && start === 0) return null
  const end = events.findIndex(
    (event, index) => index >= start && event.type === 'CaseStatusEvent' && runningAfter(event) === false
  )
  return end < 0 ? null : events.slice(start, end + 1)
}

/** Whether a run ended idle, with no error and nothing asked to the user. */
function endedWell(run: CaseEvent[]): boolean {
  const last = run.at(-1)
  return (
    last?.type === 'CaseStatusEvent' &&
    last.status === 'IDLE' &&
    !run.some((event) => ['ErrorEvent', 'WarnEvent', 'QuestionEvent', 'PendingConfirmationEvent'].includes(event.type))
  )
}

/**
 * CaseSteeringStateService — the messages written to the agent while it works, until it reads them. The server keeps
 * them in memory only, so they are also kept in the local storage: a reload or a case switch loses none. What becomes
 * of them is read from the events of the case, never from the moment an event arrives, so that a replayed history
 * gives the same result.
 *
 * Provided by the chat component (NOT root), which shows [messages], those of the case it is bound to.
 */
@Injectable()
export class CaseSteeringStateService {
  private readonly api = inject(CaseSteeringControllerService)

  /** The messages of the case on display, in the order they were sent. */
  readonly messages = signal<SteeringMessage[]>([])

  private caseId = ''
  /**
   * Ids of the messages to send once the run ends well. In memory only: after a reload, or in another tab, they go
   * back to the composer instead, so that none is sent twice or long after it was written.
   */
  private readonly toSend = new Set<string>()
  /** A message to send now that the agent read just before it was stopped: it is to go on once the run is over. */
  private readBeforeStop: SteeringMessage | null = null

  constructor() {
    // Read, taken back or given back in another tab: it no longer waits here.
    const forget = (event: StorageEvent) => {
      if (event.newValue !== null || !event.key?.startsWith(STEERING_KEY_PREFIX)) return
      this.messages.update((messages) =>
        messages.filter((message) => event.key !== `${STEERING_KEY_PREFIX}${this.caseId}.${message.id}`)
      )
    }
    window.addEventListener('storage', forget)
    inject(DestroyRef).onDestroy(() => window.removeEventListener('storage', forget))
  }

  bind(caseId: string): void {
    this.caseId = caseId
    this.atRunEnd(false)
    this.messages.set(this.load(caseId))
  }

  /** Sends [text] to the agent at work. False when no turn runs any more (409): the server did not take it. */
  async send(caseId: string, text: string, events: CaseEvent[]): Promise<boolean> {
    const after = events.findLast((event) => event.type === 'CaseStatusEvent')?.id ?? null
    const sentAt = new Date().toISOString()
    const id = await firstValueFrom(this.api.sendSteeringMessageCaseSteering(caseId, { content: text })).then(
      (message) => message.id,
      (err: unknown) => {
        if (err instanceof HttpErrorResponse && err.status === 409) return null
        throw err
      }
    )
    if (id === null) return false
    const message = { id, text, sentAt, after }
    try {
      localStorage.setItem(`${STEERING_KEY_PREFIX}${caseId}.${message.id}`, JSON.stringify(message))
    } catch {
      // localStorage may be unavailable (e.g. private mode): the message then lives only in the chat.
    }
    if (caseId === this.caseId) this.messages.update((messages) => [...messages, message])
    return true
  }

  /** Takes [message] back from the server. False when the agent has it already (409). */
  async withdraw(caseId: string, message: SteeringMessage): Promise<boolean> {
    return firstValueFrom(this.api.takeBackSteeringMessageCaseSteering(caseId, message.id)).then(
      () => true,
      (err: unknown) => {
        if (err instanceof HttpErrorResponse && err.status === 409) return false
        throw err
      }
    )
  }

  remove(caseId: string, messages: SteeringMessage[]): void {
    const ids = new Set(messages.map((message) => message.id))
    this.messages.update((current) => current.filter((message) => !ids.has(message.id)))
    try {
      for (const id of ids) localStorage.removeItem(`${STEERING_KEY_PREFIX}${caseId}.${id}`)
    } catch {
      // Nothing to remove when the storage is unavailable.
    }
  }

  /** Everything that waits is to be sent when the run ends ([send] true), or nothing: it goes back to the composer. */
  atRunEnd(send: boolean): void {
    this.toSend.clear()
    this.readBeforeStop = null
    if (send) this.messages().forEach((message) => this.toSend.add(message.id))
  }

  /**
   * Drops the messages that [events] say the agent has read, and gives the ones whose run ended without it: those to
   * send now, and those to put back in the composer. They stay in the list until [remove]. [resume] tells that the
   * agent read a message to send now and was stopped before it could answer.
   */
  settle(events: CaseEvent[]): { toSend: SteeringMessage[]; toReturn: SteeringMessage[]; resume: boolean } {
    const read = this.messages().filter((message) => events.some((event) => event.id === message.id))
    if (read.length > 0) this.remove(this.caseId, read)
    this.readBeforeStop = read.find((message) => this.toSend.has(message.id)) ?? this.readBeforeStop
    const toSend: SteeringMessage[] = []
    const toReturn: SteeringMessage[] = []
    for (const message of this.messages()) {
      const run = endedRun(events, message.after)
      if (run) (this.toSend.has(message.id) && endedWell(run) ? toSend : toReturn).push(message)
    }
    const stopped = this.readBeforeStop && endedRun(events, this.readBeforeStop.after)
    if (stopped) this.readBeforeStop = null
    return { toSend, toReturn, resume: !!stopped && endedWell(stopped) }
  }

  private load(caseId: string): SteeringMessage[] {
    try {
      return Object.keys(localStorage)
        .filter((key) => key.startsWith(`${STEERING_KEY_PREFIX}${caseId}.`))
        .map((key) => JSON.parse(localStorage.getItem(key) ?? '') as SteeringMessage)
        .sort((a, b) => a.sentAt.localeCompare(b.sentAt))
    } catch {
      return []
    }
  }
}
