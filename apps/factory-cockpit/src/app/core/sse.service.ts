import { InjectionToken, Injectable, OnDestroy, inject } from '@angular/core'
import { Observable, Subject } from 'rxjs'

export const SSE_EVENT_NAMES = ['workflow-projection-updated', 'workflow-projection-removed', 'workflow-projection-restored', 'workflow-projection-purged'] as const
export type SseEventName = (typeof SSE_EVENT_NAMES)[number]
export interface SseInvalidation { type: SseEventName; data: unknown; workflowId?: string; namespaceId?: string; revision?: number; receivedAt: number }
export interface SseRunFinished { workflowId: string; namespaceId: string; status: string; receivedAt: number }
export type EventSourceFactory = (url: string) => EventSource
export const EVENT_SOURCE_FACTORY = new InjectionToken<EventSourceFactory>('FACTORY_COCKPIT_EVENT_SOURCE_FACTORY', {
  providedIn: 'root', factory: () => (url: string) => new EventSource(url),
})
export const MAX_STREAM_NAMESPACES = 100
const STREAM_PATH = '/api/factory/workflows/stream'
interface Slot { ids: string[]; source: EventSource | null; timer: ReturnType<typeof setTimeout> | null; attempts: number; connected: boolean; open: boolean }

@Injectable({ providedIn: 'root' })
export class SseService implements OnDestroy {
  private readonly factory = inject(EVENT_SOURCE_FACTORY)
  private ids: string[] = []
  private slots: Slot[] = []
  private disposed = false
  private readonly invalidationsSubject = new Subject<SseInvalidation>()
  private readonly finishedSubject = new Subject<SseRunFinished>()
  private readonly reconnectedSubject = new Subject<void>()
  private readonly connectionSubject = new Subject<boolean>()
  readonly invalidations$: Observable<SseInvalidation> = this.invalidationsSubject.asObservable()
  readonly runFinished$: Observable<SseRunFinished> = this.finishedSubject.asObservable()
  readonly reconnected$: Observable<void> = this.reconnectedSubject.asObservable()
  readonly connectionState$: Observable<boolean> = this.connectionSubject.asObservable()

  connect(namespaceIds: string | readonly string[]): void {
    const ids = [...new Set((typeof namespaceIds === 'string' ? [namespaceIds] : namespaceIds).map((id) => id.trim()).filter(Boolean))].sort()
    if (!ids.length) { this.close(); return }
    if (ids.length === this.ids.length && ids.every((id, i) => id === this.ids[i]) && this.slots.every((slot) => slot.source || slot.timer)) return
    this.close(); this.ids = ids
    for (let i = 0; i < ids.length; i += MAX_STREAM_NAMESPACES) {
      const slot: Slot = { ids: ids.slice(i, i + MAX_STREAM_NAMESPACES), source: null, timer: null, attempts: 0, connected: false, open: false }
      this.slots.push(slot)
    }
    for (const slot of this.slots) this.open(slot)
  }
  close(): void {
    for (const slot of this.slots) { if (slot.timer) clearTimeout(slot.timer); this.closeSource(slot) }
    this.slots = []; this.ids = []; this.connectionSubject.next(false)
  }
  ngOnDestroy(): void { this.disposed = true; this.close(); this.invalidationsSubject.complete(); this.finishedSubject.complete(); this.reconnectedSubject.complete(); this.connectionSubject.complete() }
  private open(slot: Slot): void {
    if (this.disposed || !this.slots.includes(slot)) return
    slot.timer = null
    try { slot.source = this.factory(`${STREAM_PATH}?${slot.ids.map((id) => `namespaceId=${encodeURIComponent(id)}`).join('&')}`) }
    catch { this.reconnect(slot); return }
    const source = slot.source
    source.onopen = () => {
      slot.open = true; slot.attempts = 0
      if (slot.connected) this.reconnectedSubject.next()
      slot.connected = true; this.connectionSubject.next(this.slots.every((item) => item.open))
    }
    source.onerror = () => { this.closeSource(slot); this.connectionSubject.next(false); this.reconnect(slot) }
    for (const name of SSE_EVENT_NAMES) source.addEventListener(name, (event) => {
      const data = this.parse((event as MessageEvent).data)
      const p = typeof data === 'object' && data !== null ? data as Record<string, unknown> : undefined
      const result: SseInvalidation = { type: name, data, receivedAt: Date.now() }
      if (typeof p?.['workflowId'] === 'string') result.workflowId = p['workflowId']
      if (typeof p?.['namespaceId'] === 'string') result.namespaceId = p['namespaceId']
      if (typeof p?.['revision'] === 'number') result.revision = p['revision']
      this.invalidationsSubject.next(result)
    })
    source.addEventListener('workflow-run-finished', (event) => {
      const data = this.parse((event as MessageEvent).data)
      const p = typeof data === 'object' && data !== null ? data as Record<string, unknown> : undefined
      if (typeof p?.['workflowId'] === 'string' && typeof p?.['namespaceId'] === 'string' && typeof p?.['status'] === 'string')
        this.finishedSubject.next({ workflowId: p['workflowId'], namespaceId: p['namespaceId'], status: p['status'], receivedAt: Date.now() })
    })
  }
  private parse(raw: unknown): unknown { if (typeof raw !== 'string') return raw; try { return JSON.parse(raw) } catch { return raw } }
  private reconnect(slot: Slot): void {
    if (this.disposed || slot.timer) return
    const delay = Math.min(2000 * 2 ** slot.attempts++, 30_000)
    slot.timer = setTimeout(() => this.open(slot), delay)
  }
  private closeSource(slot: Slot): void { slot.open = false; if (slot.source) { slot.source.onopen = null; slot.source.onerror = null; slot.source.close(); slot.source = null } }
}
