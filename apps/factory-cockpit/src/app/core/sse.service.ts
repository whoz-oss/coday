import { InjectionToken, Injectable, OnDestroy, inject } from '@angular/core'
import { Observable, Subject } from 'rxjs'

/** Named SSE events published by the workflow projection hub, each one an invalidation. */
export const SSE_EVENT_NAMES = [
  'workflow-projection-updated',
  'workflow-projection-removed',
  'workflow-projection-restored',
  'workflow-projection-purged',
] as const

export type SseEventName = (typeof SSE_EVENT_NAMES)[number]

/** A single projection invalidation received over the SSE stream. */
export interface SseInvalidation {
  type: SseEventName
  data: unknown
  workflowId?: string
  namespaceId?: string
  revision?: number
  receivedAt: number
}

/** A run reached a terminal status (`workflow-run-finished`). It is NOT an invalidation: it only refreshes costs. */
export interface SseRunFinished {
  workflowId: string
  namespaceId: string
  status: string
  receivedAt: number
}

/** Factory used to instantiate the underlying `EventSource` (overridable in tests). */
export type EventSourceFactory = (url: string) => EventSource

export const EVENT_SOURCE_FACTORY = new InjectionToken<EventSourceFactory>('FACTORY_COCKPIT_EVENT_SOURCE_FACTORY', {
  providedIn: 'root',
  factory: () => (url: string) => {
    if (typeof EventSource === 'undefined') {
      throw new Error('EventSource is not available in this environment')
    }
    return new EventSource(url)
  },
})

/** Server limit of `namespaceId` values per stream (`WorkflowSseController`); larger sets are split over several streams. */
export const MAX_STREAM_NAMESPACES = 100

const STREAM_PATH = '/api/factory/workflows/stream'
const MAX_RECONNECT_DELAY_MS = 30_000

/** One `EventSource` of at most {@link MAX_STREAM_NAMESPACES} namespaces, with its own reconnect backoff. */
interface StreamSlot {
  ids: string[]
  source: EventSource | null
  reconnectTimer: ReturnType<typeof setTimeout> | null
  reconnectAttempts: number
  hasConnected: boolean
  isOpen: boolean
}

/**
 * Resilient client for the factory workflow projection SSE stream.
 *
 * The service subscribes to the four named projection events and turns each one
 * into an {@link SseInvalidation} on `invalidations$`. The `workflow-run-finished`
 * event goes to `runFinished$` only. When a connection drops it schedules a
 * bounded-backoff reconnect; once a dropped connection is restored it emits on
 * `reconnected$` so subscribers know to re-fetch the REST state (SSE carries
 * invalidations, not payloads).
 *
 * One connection covers one or several namespaces (repeated `namespaceId` query
 * parameter). A set of more than {@link MAX_STREAM_NAMESPACES} namespaces is split
 * over several independent connections. Asking for the set that is already
 * connected is a no-op, and a changed set opens a fresh connection without
 * emitting `reconnected$`.
 *
 * All socket access is funneled through {@link EVENT_SOURCE_FACTORY}, letting
 * tests inject a fake `EventSource` (jsdom does not implement one).
 */
@Injectable({ providedIn: 'root' })
export class SseService implements OnDestroy {
  private readonly eventSourceFactory = inject(EVENT_SOURCE_FACTORY)

  private namespaceIds: string[] = []
  private slots: StreamSlot[] = []
  private disposed = false

  private readonly invalidationsSubject = new Subject<SseInvalidation>()
  private readonly runFinishedSubject = new Subject<SseRunFinished>()
  private readonly reconnectedSubject = new Subject<void>()
  private readonly connectionSubject = new Subject<boolean>()

  /** Emits once per received projection event. */
  readonly invalidations$: Observable<SseInvalidation> = this.invalidationsSubject.asObservable()
  /** Emits once per run that reached completed, failed or cancelled. */
  readonly runFinished$: Observable<SseRunFinished> = this.runFinishedSubject.asObservable()
  /** Emits after a dropped connection (any of them) has been re-established. */
  readonly reconnected$: Observable<void> = this.reconnectedSubject.asObservable()
  /** Emits `true` when every connection is open and `false` as soon as one closes or drops. */
  readonly connectionState$: Observable<boolean> = this.connectionSubject.asObservable()

  /** Open the stream for one or several namespaces. The same set as the current one is a no-op. */
  connect(namespaceIds: string | readonly string[]): void {
    const requested = typeof namespaceIds === 'string' ? [namespaceIds] : namespaceIds
    const ids = [...new Set(requested.map((id) => id.trim()).filter(Boolean))].sort()
    if (ids.length === 0) {
      this.close()
      return
    }
    const unchanged =
      ids.length === this.namespaceIds.length && ids.every((id, index) => id === this.namespaceIds[index])
    if (unchanged && this.slots.every((slot) => slot.source !== null || slot.reconnectTimer !== null)) return
    this.close()
    this.namespaceIds = ids
    for (let index = 0; index < ids.length; index += MAX_STREAM_NAMESPACES) {
      this.slots.push({
        ids: ids.slice(index, index + MAX_STREAM_NAMESPACES),
        source: null,
        reconnectTimer: null,
        reconnectAttempts: 0,
        hasConnected: false,
        isOpen: false,
      })
    }
    for (const slot of [...this.slots]) this.open(slot)
  }

  /** Close every stream and cancel any pending reconnect. */
  close(): void {
    for (const slot of this.slots) {
      this.clearReconnect(slot)
      this.closeSource(slot)
    }
    this.slots = []
    this.namespaceIds = []
    this.connectionSubject.next(false)
  }

  ngOnDestroy(): void {
    this.disposed = true
    this.close()
    this.invalidationsSubject.complete()
    this.runFinishedSubject.complete()
    this.reconnectedSubject.complete()
    this.connectionSubject.complete()
  }

  private open(slot: StreamSlot): void {
    if (this.disposed || !this.slots.includes(slot)) return
    this.clearReconnect(slot)
    this.closeSource(slot)

    let source: EventSource
    try {
      source = this.eventSourceFactory(this.buildUrl(slot.ids))
    } catch {
      // EventSource unavailable (SSR/jsdom) or construction failed: retry later.
      this.scheduleReconnect(slot)
      return
    }

    slot.source = source
    source.onopen = () => this.handleOpen(slot)
    source.onerror = () => this.handleError(slot)
    for (const name of SSE_EVENT_NAMES) {
      source.addEventListener(name, (event) => this.handleEvent(name, event as MessageEvent))
    }
    source.addEventListener('workflow-run-finished', (event) => this.handleRunFinished(event as MessageEvent))
  }

  private buildUrl(ids: readonly string[]): string {
    return `${STREAM_PATH}?${ids.map((id) => `namespaceId=${encodeURIComponent(id)}`).join('&')}`
  }

  private handleOpen(slot: StreamSlot): void {
    slot.reconnectAttempts = 0
    slot.isOpen = true
    if (slot.hasConnected) this.reconnectedSubject.next()
    slot.hasConnected = true
    this.connectionSubject.next(this.slots.every((item) => item.isOpen))
  }

  private handleEvent(type: SseEventName, event: MessageEvent): void {
    const data = this.parse(event.data)
    const payload = typeof data === 'object' && data !== null ? (data as Record<string, unknown>) : undefined
    const invalidation: SseInvalidation = { type, data, receivedAt: Date.now() }
    if (typeof payload?.['workflowId'] === 'string') invalidation.workflowId = payload['workflowId']
    if (typeof payload?.['namespaceId'] === 'string') invalidation.namespaceId = payload['namespaceId']
    if (typeof payload?.['revision'] === 'number') invalidation.revision = payload['revision']
    this.invalidationsSubject.next(invalidation)
  }

  private handleRunFinished(event: MessageEvent): void {
    const data = this.parse(event.data)
    const payload = typeof data === 'object' && data !== null ? (data as Record<string, unknown>) : undefined
    const workflowId = payload?.['workflowId']
    const namespaceId = payload?.['namespaceId']
    if (typeof workflowId !== 'string' || typeof namespaceId !== 'string') return
    const status = typeof payload?.['status'] === 'string' ? payload['status'] : ''
    this.runFinishedSubject.next({ workflowId, namespaceId, status, receivedAt: Date.now() })
  }

  private parse(raw: unknown): unknown {
    if (typeof raw !== 'string' || raw.length === 0) return raw
    try {
      return JSON.parse(raw)
    } catch {
      return raw
    }
  }

  private handleError(slot: StreamSlot): void {
    this.closeSource(slot)
    this.connectionSubject.next(false)
    this.scheduleReconnect(slot)
  }

  private scheduleReconnect(slot: StreamSlot): void {
    if (this.disposed || slot.reconnectTimer !== null) return
    const delay = Math.min(2000 * 2 ** slot.reconnectAttempts, MAX_RECONNECT_DELAY_MS)
    slot.reconnectAttempts += 1
    slot.reconnectTimer = setTimeout(() => {
      slot.reconnectTimer = null
      this.open(slot)
    }, delay)
  }

  private clearReconnect(slot: StreamSlot): void {
    if (slot.reconnectTimer !== null) {
      clearTimeout(slot.reconnectTimer)
      slot.reconnectTimer = null
    }
  }

  private closeSource(slot: StreamSlot): void {
    slot.isOpen = false
    if (!slot.source) return
    slot.source.onopen = null
    slot.source.onerror = null
    slot.source.close()
    slot.source = null
  }
}
