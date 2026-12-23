import { Injectable, OnDestroy, inject, signal } from '@angular/core'
import { Subscription } from 'rxjs'
import { FactoryApiService } from './factory-api.service'
import { FrozenUsage, UsageSummary } from './models'

const TERMINAL_RUN_STATUSES = new Set(['completed', 'failed', 'cancelled'])
const MAX_PARALLEL_SUMMARIES = 4

/**
 * Merges a fresh summary of one namespace into the per-run state already displayed (per-run freeze).
 *
 * A previously shown state is kept only while the run is still running AND active now AND was active when it was
 * observed. A finished, removed, restored, new or previously unloaded run takes the fresh value, so a running run's
 * cost only moves when that run finishes. The lifecycle always comes from `workflowStates`, which also covers the
 * unavailable workflows; a workflow absent from it (purged) is dropped.
 */
export function mergeFrozen(
  previous: ReadonlyMap<string, FrozenUsage> | undefined,
  summary: UsageSummary
): Map<string, FrozenUsage> {
  const next = new Map<string, FrozenUsage>()
  for (const [workflowId, { status, lifecycle }] of Object.entries(summary.workflowStates)) {
    const usage = summary.byWorkflow[workflowId]
    const fresh: FrozenUsage = usage ? { kind: 'entry', usage, lifecycle } : { kind: 'unavailable', lifecycle }
    const prev = previous?.get(workflowId)
    const keep = prev && !TERMINAL_RUN_STATUSES.has(status) && lifecycle === 'active' && prev.lifecycle === 'active'
    next.set(workflowId, keep ? prev : fresh)
  }
  return next
}

/**
 * Per-workflow lifetime usage of the namespaces in scope, the single source of every cost surface.
 *
 * A summary is loaded when the scope changes and reloaded only on demand ({@link reload}, {@link reloadAll}), driven by
 * the run-finished and reconnect events of the store. It never polls and never retries by itself.
 */
@Injectable({ providedIn: 'root' })
export class UsageSummaryState implements OnDestroy {
  private readonly api = inject(FactoryApiService)

  /** Last raw response per namespace, for diagnostics and tests. */
  readonly summaries = signal<ReadonlyMap<string, UsageSummary>>(new Map())
  /** Per namespace, per workflow: the state the UI shows (see {@link mergeFrozen}). */
  readonly displayed = signal<ReadonlyMap<string, ReadonlyMap<string, FrozenUsage>>>(new Map())
  /** Namespaces whose first load failed (no previous value to keep). */
  readonly failedNamespaceIds = signal<ReadonlySet<string>>(new Set())

  private scope: string[] = []
  private readonly pending = new Map<string, Subscription>()
  private queue: string[] = []

  /** Sets the namespaces to cover. The same set is a no-op; a different one is a fresh first load. */
  setScope(ids: readonly string[]): void {
    const next = [...new Set(ids.map((id) => id.trim()).filter(Boolean))].sort()
    if (next.length === this.scope.length && next.every((id, index) => id === this.scope[index])) return
    this.scope = next
    this.cancelAll()
    this.queue = [...next]
    this.summaries.set(new Map())
    this.displayed.set(new Map())
    this.failedNamespaceIds.set(new Set())
    this.drain()
  }

  inScope(namespaceId: string): boolean {
    return this.scope.includes(namespaceId)
  }

  /** Reloads one namespace of the scope; an out-of-scope id is ignored. */
  reload(namespaceId: string): void {
    if (!this.inScope(namespaceId)) return
    this.pending.get(namespaceId)?.unsubscribe()
    this.pending.delete(namespaceId)
    this.queue = this.queue.filter((id) => id !== namespaceId)
    this.queue.push(namespaceId)
    this.drain()
  }

  /** Reloads every namespace of the scope (SSE reconnect). Running runs stay frozen. */
  reloadAll(): void {
    this.cancelAll()
    this.queue = [...this.scope]
    this.drain()
  }

  ngOnDestroy(): void {
    this.scope = []
    this.cancelAll()
  }

  private cancelAll(): void {
    for (const request of this.pending.values()) request.unsubscribe()
    this.pending.clear()
    this.queue = []
  }

  private drain(): void {
    while (this.pending.size < MAX_PARALLEL_SUMMARIES && this.queue.length > 0) {
      const namespaceId = this.queue.shift() as string
      const request = new Subscription()
      this.pending.set(namespaceId, request)
      request.add(
        this.api.getUsageSummary(namespaceId).subscribe({
          next: (summary) => this.apply(namespaceId, summary),
          error: () => {
            this.markFailed(namespaceId)
            this.release(namespaceId, request)
          },
          complete: () => this.release(namespaceId, request),
        })
      )
    }
  }

  private release(namespaceId: string, request: Subscription): void {
    if (this.pending.get(namespaceId) === request) this.pending.delete(namespaceId)
    this.drain()
  }

  /** One atomic update per response; a response for a namespace no longer in scope is dropped. */
  private apply(namespaceId: string, summary: UsageSummary): void {
    if (!this.inScope(namespaceId)) return
    this.summaries.update((map) => new Map(map).set(namespaceId, summary))
    this.displayed.update((map) => new Map(map).set(namespaceId, mergeFrozen(map.get(namespaceId), summary)))
    this.failedNamespaceIds.update((ids) => {
      const next = new Set(ids)
      next.delete(namespaceId)
      return next
    })
  }

  /** A failure keeps the previous value when there is one; otherwise the namespace is flagged as failed. */
  private markFailed(namespaceId: string): void {
    if (!this.inScope(namespaceId) || this.summaries().has(namespaceId)) return
    this.failedNamespaceIds.update((ids) => new Set(ids).add(namespaceId))
  }
}
