import { Injectable, InjectionToken, NgZone, OnDestroy, inject } from '@angular/core'
import { HttpClient, HttpHeaders } from '@angular/common/http'
import { BehaviorSubject, Observable, Subscription } from 'rxjs'
import { RunEvent } from './models'
import { generateCorrelationId } from './factory-api.service'
import { formatClock } from './mappers/utils'

/**
 * Origin used to prefix AgentOS API calls (`/api/agentos/api/case-events/*`, `/api/agentos/api/cases/*`).
 *
 * The factory-cockpit is deployed under `<base href="/factory/">`. Angular's
 * `HttpClient` uses the fetch API, which resolves relative URLs against
 * `document.baseURI` (i.e. `https://host/factory/`). A path like
 * `/api/agentos/api/case-events/…` is therefore resolved as
 * `https://host/factory/api/agentos/api/case-events/…`, which the gateway does NOT route
 * to the AgentOS backend (it only knows `/api/agentos/api/case-events/…` at the root).
 *
 * Prefixing every AgentOS API call with `window.location.origin` (injected via
 * this token) makes the URL absolute from the true server origin, bypassing the
 * `<base href>` resolution entirely.
 *
 * - **Production / dev-server**: `window.location.origin` (e.g.
 *   `https://host` or `http://localhost:4300`).  The gateway and dev proxy both
 *   route `/api/agentos/api/case-events/*` and `/api/agentos/api/cases/*` from the root origin.
 * - **Tests** (jsdom): the token is overridden with `''` so that
 *   `HttpTestingController` can match bare paths like
 *   `/api/agentos/api/case-events/by-parentId/{caseId}` without an origin prefix.
 */
export const AGENTOS_API_ORIGIN = new InjectionToken<string>('AGENTOS_API_ORIGIN', {
  providedIn: 'root',
  factory: () => (typeof window !== 'undefined' && window.location?.origin ? window.location.origin : ''),
})

/**
 * Load state of the AgentOS case event feed.
 *
 * - `idle`    — no caseId active; Factory events are used.
 * - `loading` — waiting for the first REST history answer.
 * - `error`   — the REST history could not be loaded (yet); the stream stays open and the next
 *               (re)connection retries.
 * - `ready`   — history loaded; SSE may append live events.
 */
export type CaseEventLoadState = 'idle' | 'loading' | 'error' | 'ready'

/**
 * Minimal shape of an AgentOS case event as received over REST/SSE.
 *
 * Declared locally so factory-cockpit does not depend on `agentos-api-client`
 * (which requires `provideApi()` / `Configuration` injection that is not
 * registered in this app's providers).
 *
 * Fields are optional except `type` and `id` (used for deduplication).
 */
export interface AgentOsCaseEvent {
  /** Discriminator — present on every subtype. */
  type: string
  /** Stable UUID used for deduplication between REST history and SSE stream. */
  id: string
  caseId?: string
  timestamp?: string
  /** MessageEvent */
  actor?: { displayName?: string; role?: string }
  /**
   * MessageEvent content. The current AgentOS contract serializes Text as
   * `{ type: 'Text', content: string }`; `text` is retained for older payloads.
   * Image blocks intentionally contribute no textual value.
   */
  content?: Array<{ type?: string; content?: unknown; text?: unknown }>
  /** ToolRequestEvent / ToolResponseEvent */
  toolName?: string
  toolRequestId?: string
  /** ToolResponseEvent */
  durationMs?: number
  success?: boolean
  /** ErrorEvent / WarnEvent */
  message?: string
}

/**
 * Map one {@link AgentOsCaseEvent} to a {@link RunEvent} for the event log.
 *
 * Returns `null` for event types that carry no useful display text
 * (TextChunkEvent, AgentFinishedEvent, AgentRunningEvent, CaseStatusEvent).
 * These are lifecycle/streaming signals that add noise without value in the log.
 *
 * Note on ThinkingEvent: the backend DTO has no text field — it is a pure
 * activity signal. We map it to a fixed label so it appears as a distinct
 * row type (useful for timeline filtering) without fabricating content.
 *
 * MessageContent.Text is serialized by the current AgentOS API as
 * `{ type: 'Text', content: string }`. Older payloads may expose `text`, so both
 * shapes are accepted. Non-text content (currently Image) is not fabricated.
 */
export function mapAgentOsEventToRunEvent(e: AgentOsCaseEvent): RunEvent | null {
  const time = formatClock(e.timestamp)

  switch (e.type) {
    case 'MessageEvent': {
      const name = e.actor?.displayName ?? e.actor?.role ?? 'agent'
      const messageText = (e.content ?? [])
        .map((item) => {
          if (typeof item.content === 'string' && item.type?.toLowerCase() !== 'image') return item.content
          return typeof item.text === 'string' ? item.text : ''
        })
        .filter((part) => part.length > 0)
        .join('\n')
      return {
        time,
        type: 'agent_message',
        text: messageText ? `[${name}] ${messageText}` : `[${name}]`,
        messageText,
        actorLabel: name,
      }
    }
    case 'ToolRequestEvent':
      return {
        time,
        type: 'tool_call',
        tool: e.toolName,
        text: e.toolName ?? 'tool request',
      }
    case 'ToolResponseEvent': {
      const durationSec = typeof e.durationMs === 'number' && isFinite(e.durationMs) ? e.durationMs / 1000 : undefined
      return {
        time,
        type: 'tool_call',
        tool: e.toolName,
        text: `${e.toolName ?? 'tool'} → ${e.success ? 'ok' : 'error'}`,
        durationSec,
      }
    }
    case 'ThinkingEvent':
      // ThinkingEvent has no text field in the backend DTO.
      // Map as a fixed label so the row appears with the 'thinking' type.
      return { time, type: 'thinking', text: '(thinking)' }
    case 'ErrorEvent':
    case 'WarnEvent':
      return { time, type: 'log', text: `[${e.type}] ${e.message ?? ''}` }
    // Lifecycle / streaming events: skip — no display value.
    case 'TextChunkEvent':
    case 'AgentFinishedEvent':
    case 'AgentRunningEvent':
    case 'AgentSelectedEvent':
    case 'CaseStatusEvent':
    case 'CaseUpdatedEvent':
      return null
    default:
      return { time, type: 'log', text: `[${e.type}]` }
  }
}

/**
 * State service for AgentOS case event loading.
 *
 * Implements the two-layer pattern: this service owns all HTTP + SSE
 * communication for case events; the EventLogComponent injects this service
 * and never touches HttpClient or EventSource directly.
 *
 * Lifecycle:
 *  1. Call `activate(caseId)` when a case is selected.
 *     → Opens the SSE stream first, without replay (`includePreviousEvents=false`): it only
 *       carries live events. On every `open` of the stream (first connection and each native
 *       reconnection) the REST history is fetched and merged, which covers both the gap between
 *       the subscription and the fetch and whatever was missed while reconnecting.
 *     → Deduplicates by event `id` (history and live events overlap) and keeps the events in
 *       timestamp order, since history may arrive after live events.
 *     → A failed history fetch keeps the stream; the next `open` retries.
 *  2. Call `clear()` when the selection is removed.
 *     → Closes SSE, resets state to idle.
 *  3. `ngOnDestroy` closes any open SSE connection.
 *
 * Observables exposed:
 *  - `state$`  — current {@link CaseEventLoadState}
 *  - `events$` — accumulated {@link RunEvent}[] (history + live)
 *
 * URL construction:
 *  All AgentOS API paths are prefixed with {@link AGENTOS_API_ORIGIN} so that
 *  the absolute URL bypasses the `<base href="/factory/">` resolution that
 *  Angular's fetch-based HttpClient would otherwise apply, which would prepend
 *  `/factory/` to every `/api/*` path and make the gateway unable to route
 *  the request to the AgentOS backend.
 */
@Injectable()
export class CaseEventStateService implements OnDestroy {
  private readonly http = inject(HttpClient)
  private readonly zone = inject(NgZone)
  private readonly apiOrigin = inject(AGENTOS_API_ORIGIN)

  private readonly _state$ = new BehaviorSubject<CaseEventLoadState>('idle')
  private readonly _events$ = new BehaviorSubject<RunEvent[]>([])

  /** Emits the current load state. */
  readonly state$: Observable<CaseEventLoadState> = this._state$.asObservable()
  /** Emits the accumulated display events (REST history + SSE live). */
  readonly events$: Observable<RunEvent[]> = this._events$.asObservable()

  /**
   * Set of event ids already merged (history or live), whether or not they map to a display row.
   * Used to skip an event delivered twice (history fetch overlapping the live stream).
   */
  private readonly seenIds = new Set<string>()

  /** Displayed rows with the instant of their source event, kept in timestamp order. */
  private rows: Array<{ at: number; event: RunEvent }> = []

  /** Active SSE connection; also identifies the current activation (a replaced source is stale). */
  private source: EventSource | null = null

  /** In-flight history fetch of the active source, if any. */
  private historyFetch: Subscription | null = null

  /**
   * Activate the service for a specific case.
   *
   * Cancels any existing stream (previous case), resets state to `loading` and opens the SSE
   * stream; the REST history is fetched each time the stream opens.
   */
  activate(caseId: string): void {
    this.cancelStream()
    this._state$.next('loading')
    this._events$.next([])
    this.seenIds.clear()
    this.rows = []
    this.openSse(caseId)
  }

  /**
   * Deactivate: close SSE, reset to idle state.
   */
  clear(): void {
    this.cancelStream()
    this._state$.next('idle')
    this._events$.next([])
    this.seenIds.clear()
    this.rows = []
  }

  ngOnDestroy(): void {
    this.cancelStream()
    this._state$.complete()
    this._events$.complete()
  }

  // ─────────────────────────────────────────────────────────────────
  // Private helpers
  // ─────────────────────────────────────────────────────────────────

  /**
   * Build an absolute AgentOS API URL that bypasses `<base href="/factory/">`.
   *
   * Prefixing with `this.apiOrigin` (= `window.location.origin` at runtime,
   * `''` in tests) ensures the browser sends the request to the root origin
   * path, not to `/factory/api/…`.
   */
  private agentOsUrl(path: string): string {
    return `${this.apiOrigin}${path}`
  }

  private fetchHistory(caseId: string): Observable<AgentOsCaseEvent[]> {
    const headers = new HttpHeaders().set('X-Correlation-Id', generateCorrelationId())
    return this.http.get<AgentOsCaseEvent[]>(
      this.agentOsUrl(`/api/agentos/api/case-events/by-parentId/${encodeURIComponent(caseId)}`),
      { headers }
    )
  }

  /**
   * Open the live stream, without replay: the history is the REST endpoint's job. An answer or
   * event belonging to a replaced source (another case, or a re-activation) is ignored.
   */
  private openSse(caseId: string): void {
    const path = `/api/agentos/api/cases/${encodeURIComponent(caseId)}/events?includePreviousEvents=false`
    const source = this.zone.runOutsideAngular(() => new EventSource(this.agentOsUrl(path)))
    this.source = source

    // Fired on the first connection and on every native reconnection: each one refetches.
    source.onopen = () => {
      this.zone.run(() => {
        if (this.source === source) this.loadHistory(caseId, source)
      })
    }
    source.addEventListener('case-event', (event: MessageEvent) => {
      try {
        const parsed = JSON.parse(event.data as string) as AgentOsCaseEvent
        this.zone.run(() => {
          if (this.source === source) this.merge([parsed])
        })
      } catch {
        // Malformed SSE frame: skip silently — do not kill the stream.
      }
    })
    // onerror: EventSource reconnects by design, and the next onopen refetches.
    source.onerror = () => undefined
  }

  /**
   * Fetch the history and merge it. The first answer makes the state `ready`. A failure keeps the
   * stream: it is the `error` state while nothing was loaded, and only logged once the feed is ready.
   */
  private loadHistory(caseId: string, source: EventSource): void {
    this.historyFetch?.unsubscribe()
    this.historyFetch = this.fetchHistory(caseId).subscribe({
      next: (rawEvents) => {
        if (this.source !== source) return
        this.merge(rawEvents)
        this._state$.next('ready')
      },
      error: (error: unknown) => {
        if (this.source !== source) return
        if (this._state$.getValue() === 'ready') {
          console.warn('AgentOS case history refetch failed; the next reconnection retries', error)
        } else {
          this._state$.next('error')
        }
      },
    })
  }

  /**
   * Merge events (history or live) into the displayed rows: ids already seen are dropped, the others
   * are inserted by timestamp, so history arriving after live events lands in its place.
   */
  private merge(rawEvents: AgentOsCaseEvent[]): void {
    let changed = false
    for (const raw of rawEvents) {
      if (this.seenIds.has(raw.id)) continue
      this.seenIds.add(raw.id)
      const event = mapAgentOsEventToRunEvent(raw)
      if (!event) continue
      // An event without a valid timestamp goes last (NaN never compares as earlier).
      const at = Date.parse(raw.timestamp ?? '')
      let index = this.rows.length
      while (index > 0 && this.rows[index - 1]!.at > at) index--
      this.rows.splice(index, 0, { at, event })
      changed = true
    }
    if (changed) this._events$.next(this.rows.map((row) => row.event))
  }

  private cancelStream(): void {
    this.historyFetch?.unsubscribe()
    this.historyFetch = null
    this.source?.close()
    this.source = null
  }
}
