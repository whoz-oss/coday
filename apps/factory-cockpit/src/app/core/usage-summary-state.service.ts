import { Injectable, OnDestroy, inject, signal } from '@angular/core'
import { Subscription } from 'rxjs'
import { FactoryApiService } from './factory-api.service'
import { FrozenUsage, UsageSummary } from './models'

const TERMINAL_RUN_STATUSES = new Set(['completed', 'failed', 'cancelled'])

export function mergeFrozen(previous: ReadonlyMap<string, FrozenUsage> | undefined, summary: UsageSummary): Map<string, FrozenUsage> {
  const next = new Map<string, FrozenUsage>()
  for (const [id, { status, lifecycle }] of Object.entries(summary.workflowStates)) {
    const prev = previous?.get(id)
    const usage = summary.byWorkflow[id]
    const fresh: FrozenUsage = usage ? { kind: 'entry', usage, lifecycle } : { kind: 'unavailable', lifecycle }
    next.set(id, prev && !TERMINAL_RUN_STATUSES.has(status) && lifecycle === 'active' && prev.lifecycle === 'active' ? prev : fresh)
  }
  return next
}

@Injectable({ providedIn: 'root' })
export class UsageSummaryState implements OnDestroy {
  private readonly api = inject(FactoryApiService)
  readonly summaries = signal<ReadonlyMap<string, UsageSummary>>(new Map())
  readonly displayed = signal<ReadonlyMap<string, ReadonlyMap<string, FrozenUsage>>>(new Map())
  readonly failedNamespaceIds = signal<ReadonlySet<string>>(new Set())
  private scope: string[] = []
  private readonly pending = new Map<string, Subscription>()
  private queue: string[] = []

  setScope(ids: readonly string[]): void {
    const next = [...new Set(ids.map((id) => id.trim()).filter(Boolean))].sort()
    if (next.length === this.scope.length && next.every((id, i) => id === this.scope[i])) return
    this.scope = next
    for (const request of this.pending.values()) request.unsubscribe()
    this.pending.clear()
    this.queue = [...next]
    this.summaries.set(new Map())
    this.displayed.set(new Map())
    this.failedNamespaceIds.set(new Set())
    this.drain()
  }

  inScope(id: string): boolean { return this.scope.includes(id) }
  reload(id: string): void {
    if (!this.inScope(id)) return
    this.pending.get(id)?.unsubscribe()
    this.pending.delete(id)
    this.queue = this.queue.filter((value) => value !== id)
    this.queue.push(id)
    this.drain()
  }
  reloadAll(): void {
    for (const request of this.pending.values()) request.unsubscribe()
    this.pending.clear()
    this.queue = [...this.scope]
    this.drain()
  }
  ngOnDestroy(): void {
    this.scope = []
    for (const request of this.pending.values()) request.unsubscribe()
    this.pending.clear()
    this.queue = []
  }

  private drain(): void {
    while (this.pending.size < 4 && this.queue.length) {
      const id = this.queue.shift()!
      const holder = new Subscription()
      this.pending.set(id, holder)
      holder.add(this.api.getUsageSummary(id).subscribe({
        next: (summary) => {
          if (!this.inScope(id)) return
          this.summaries.update((m) => new Map(m).set(id, summary))
          this.displayed.update((m) => new Map(m).set(id, mergeFrozen(m.get(id), summary)))
          this.failedNamespaceIds.update((s) => { const next = new Set(s); next.delete(id); return next })
        },
        error: () => {
          if (this.inScope(id) && !this.summaries().has(id)) this.failedNamespaceIds.update((s) => new Set(s).add(id))
          this.pending.delete(id); this.drain()
        },
        complete: () => { this.pending.delete(id); this.drain() },
      }))
    }
  }
}
