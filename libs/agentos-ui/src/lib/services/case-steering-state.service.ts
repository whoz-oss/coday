import { HttpClient, HttpErrorResponse } from '@angular/common/http'
import { inject, Injectable, signal } from '@angular/core'
import { Configuration } from '@whoz-oss/agentos-api-client'
import { firstValueFrom } from 'rxjs'

/** localStorage key prefix of the messages waiting for the agent of the cases (#1785), next to the reply drafts. */
export const STEERING_KEY_PREFIX = 'agentos.steering-pending.'

/** A message written to the agent while it works, accepted by the server and not yet read by the agent. */
export interface SteeringMessage {
  /** The id the server gave it: the one of the message event that comes back on the stream once the agent has it. */
  id: string
  text: string
  /** When it was sent, ISO. */
  sentAt: string
  /**
   * The id of the last event the chat had when it was sent, null when it had none. The end of a run gives the message
   * back only once this event has been seen on the stream: the history replayed when a case is opened holds the ends
   * of earlier runs, which are not the end of the run the message was written to.
   */
  after: string | null
}

/** How a send ended: `refused` is the server saying the run takes no message (409, 403), `failed` anything else. */
export type SteeringSendOutcome = 'sent' | 'refused' | 'failed'

/** The text before the draft being typed, apart from it by a blank line: what a message taken back goes in front of. */
export function textBeforeDraft(texts: readonly string[], draft: string): string {
  const before = texts.join('\n\n')
  return draft.trim() ? `${before}\n\n${draft}` : before
}

/**
 * What stays of [draft] once the text [sent] has been sent: what was typed after it. Null when the draft no longer
 * starts with it (it was edited): then it is left as it is.
 */
export function withoutSentText(draft: string, sent: string): string | null {
  const start = draft.trimStart()
  return start.startsWith(sent) ? start.slice(sent.length).trimStart() : null
}

function isSteeringMessage(value: unknown): value is SteeringMessage {
  const message = value as Partial<SteeringMessage> | null
  return (
    typeof message?.id === 'string' &&
    typeof message.text === 'string' &&
    typeof message.sentAt === 'string' &&
    (message.after === null || typeof message.after === 'string')
  )
}

/**
 * CaseSteeringStateService — the messages the user wrote to the agent while it works, from their sending until the
 * agent reads them (see `POST /api/cases/{caseId}/steering-messages`). They are not in the case log until the agent
 * reads them, and the server keeps them: like the reply drafts, they are kept per case in the local storage, so that
 * leaving the case or reloading the page loses nothing (storage failures are ignored: they then live as long as the
 * chat). A message leaves the list when the agent reads it ([markTaken]), when it is taken back ([takeBack]) or when
 * the run ends without it ([release]); nothing is ever sent again from here.
 *
 * Provided by the chat component (NOT root). [messages] is the list of the case the chat is bound to; the other cases'
 * lists stay in the storage.
 */
@Injectable()
export class CaseSteeringStateService {
  private readonly http = inject(HttpClient)
  private readonly config = inject(Configuration)

  /** The messages of the case on display, in the order they were sent. */
  readonly messages = signal<SteeringMessage[]>([])

  private boundCaseId: string | null = null
  /** How many sends wait for their answer. */
  private sending = 0
  /** Ids of the messages the agent took while a send was waiting: its answer may come after the stream's event. */
  private readonly taken = new Set<string>()
  /** Ids being taken back, so that a second click does not ask twice. */
  private readonly takingBack = new Set<string>()

  /** Shows the messages of [caseId]: the chat opens it (or moves to it). */
  bind(caseId: string): void {
    this.boundCaseId = caseId
    this.taken.clear()
    this.messages.set(this.read(caseId))
  }

  /**
   * Sends [text] to the agent of the case [caseId], [after] being the last event the chat has. On `sent` the message is
   * kept for that case, unless the agent has it already; the chat may have moved to another case meanwhile.
   */
  async send(caseId: string, text: string, after: string | null): Promise<SteeringSendOutcome> {
    this.sending++
    try {
      const { id } = await firstValueFrom(
        this.http.post<{ id: string }>(`${this.config.basePath}/api/cases/${caseId}/steering-messages`, {
          content: text,
        })
      )
      // The event of the stream can come before the answer of the request: nothing is left waiting then.
      if (!this.taken.has(id))
        this.write(caseId, [...this.read(caseId), { id, text, sentAt: new Date().toISOString(), after }])
      return 'sent'
    } catch (err) {
      console.error('[CaseChat] Failed to send a message to the agent', err)
      return err instanceof HttpErrorResponse && (err.status === 409 || err.status === 403) ? 'refused' : 'failed'
    } finally {
      if (--this.sending === 0) this.taken.clear()
    }
  }

  /** The agent has the message [id] (its event came on the stream of the case on display): it no longer waits. */
  markTaken(id: string): void {
    if (this.sending > 0) this.taken.add(id)
    if (this.boundCaseId !== null && this.messages().some((message) => message.id === id)) {
      this.write(
        this.boundCaseId,
        this.messages().filter((message) => message.id !== id)
      )
    }
  }

  /**
   * Takes the message [id] back from the agent of the case [caseId]. Gives its text once it is out of the list, or null
   * when it stays: the agent already has it (409, its event is coming), the request failed, or it was taken back already.
   * Without a run ([running] false) a 409 means that nobody holds it any more (the server restarted): it is given back.
   */
  async takeBack(caseId: string, id: string, running: () => boolean): Promise<string | null> {
    const message = this.read(caseId).find((candidate) => candidate.id === id)
    if (!message || this.takingBack.has(id)) return null
    this.takingBack.add(id)
    try {
      await firstValueFrom(this.http.delete(`${this.config.basePath}/api/cases/${caseId}/steering-messages/${id}`))
      return this.remove(caseId, message)
    } catch (err) {
      // A 409 is no failure: the agent has the message, and the stream is about to say so.
      if (err instanceof HttpErrorResponse && err.status === 409) return running() ? null : this.remove(caseId, message)
      console.error('[CaseChat] Failed to take a message back from the agent', err)
      return null
    } finally {
      this.takingBack.delete(id)
    }
  }

  /** Takes [message] out of the list and gives its text, or null when the end of the run gave it back meanwhile. */
  private remove(caseId: string, message: SteeringMessage): string | null {
    const waiting = this.read(caseId)
    if (!waiting.some((candidate) => candidate.id === message.id)) return null
    this.write(
      caseId,
      waiting.filter((candidate) => candidate.id !== message.id)
    )
    return message.text
  }

  /**
   * The stream says a run ended: gives the texts of the messages of the case on display that were written to it, in
   * order, and takes them out of the list. A message is of that run once [seen] knows its `after` event. The others
   * stay: they were sent to a run that has not ended yet, and this end is one of an earlier run.
   */
  release(seen: (eventId: string) => boolean): string[] {
    const all = this.messages()
    const released = all.filter((message) => message.after === null || seen(message.after))
    if (released.length === 0 || this.boundCaseId === null) return []
    this.write(
      this.boundCaseId,
      all.filter((message) => !released.includes(message))
    )
    return released.map((message) => message.text)
  }

  private read(caseId: string): SteeringMessage[] {
    try {
      const parsed: unknown = JSON.parse(localStorage.getItem(STEERING_KEY_PREFIX + caseId) ?? '[]')
      return Array.isArray(parsed) ? parsed.filter(isSteeringMessage) : []
    } catch {
      // Unavailable or unreadable storage: the list lives in the chat only.
      return caseId === this.boundCaseId ? this.messages() : []
    }
  }

  private write(caseId: string, list: SteeringMessage[]): void {
    try {
      if (list.length === 0) localStorage.removeItem(STEERING_KEY_PREFIX + caseId)
      else localStorage.setItem(STEERING_KEY_PREFIX + caseId, JSON.stringify(list))
    } catch {
      // localStorage may be unavailable (e.g. private mode); the list then lives only in the chat.
    }
    if (caseId === this.boundCaseId) this.messages.set(list)
  }
}
