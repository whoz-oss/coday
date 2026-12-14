import { Injectable, inject, signal } from '@angular/core'
import { Observable, catchError, finalize, map, throwError } from 'rxjs'
import {
  FactoryApiError,
  FactoryApiService,
  WorkflowDefinition,
  WorkflowDefinitionDiagnostic,
  extractWorkflowDefinitionDiagnostics,
} from './factory-api.service'

/** Normalize supported registry payload envelopes without fabricating entries. */
export function extractWorkflowDefinitions(payload: unknown): WorkflowDefinition[] {
  if (Array.isArray(payload)) return payload as WorkflowDefinition[]
  const object = (typeof payload === 'object' && payload !== null ? payload : {}) as {
    items?: unknown
    data?: unknown
  }
  if (Array.isArray(object.items)) return object.items as WorkflowDefinition[]
  if (Array.isArray(object.data)) return object.data as WorkflowDefinition[]
  const nested = (typeof object.data === 'object' && object.data !== null ? object.data : {}) as { items?: unknown }
  return Array.isArray(nested.items) ? (nested.items as WorkflowDefinition[]) : []
}

/** Page-scoped coordination for the workflow catalog (registry + repository files). */
@Injectable()
export class WorkflowDefinitionsStateService {
  private readonly api = inject(FactoryApiService)

  readonly definitions = signal<WorkflowDefinition[]>([])
  /** Problems found in the repository files of the viewed destination(s); empty when the backend sends none. */
  readonly diagnostics = signal<WorkflowDefinitionDiagnostic[]>([])
  readonly loading = signal(false)
  readonly error = signal<FactoryApiError | null>(null)
  readonly uploading = signal(false)
  readonly deletingKey = signal<string | null>(null)
  /** When true, archived (`DEPRECATED`) definitions are listed too. Hidden by default. */
  readonly showArchived = signal(false)

  /** Destination of the catalog being viewed; `null` is the global view. */
  private namespaceId: string | null = null
  /** Identifies the latest request: an older, slower response must never overwrite a newer one. */
  private request = 0

  /**
   * Loads the catalog of a destination (its registry and repository files), or the global view when `null`. Without
   * argument, reloads the last viewed destination.
   */
  load(namespaceId: string | null = this.namespaceId): void {
    this.namespaceId = namespaceId
    const request = ++this.request
    this.loading.set(true)
    this.error.set(null)
    this.api.getWorkflowDefinitions(namespaceId ?? undefined, this.showArchived()).subscribe({
      next: (payload) => {
        if (request !== this.request) return
        this.definitions.set(extractWorkflowDefinitions(payload))
        this.diagnostics.set(extractWorkflowDefinitionDiagnostics(payload))
        this.loading.set(false)
      },
      error: (error: FactoryApiError) => {
        if (request !== this.request) return
        this.definitions.set([])
        this.diagnostics.set([])
        this.error.set(error)
        this.loading.set(false)
      },
    })
  }

  /** Shows or hides archived definitions, then reloads the list from the backend. */
  setShowArchived(value: boolean): void {
    this.showArchived.set(value)
    this.load()
  }

  upload(file: File): Observable<void> {
    this.uploading.set(true)
    this.error.set(null)
    return this.api.uploadWorkflowDefinition(file).pipe(
      map(() => undefined),
      catchError((error: FactoryApiError) => {
        this.error.set(error)
        return throwError(() => error)
      }),
      finalize(() => this.uploading.set(false))
    )
  }

  delete(workflowType: string, version: string): Observable<void> {
    const key = `${workflowType}@${version}`
    this.deletingKey.set(key)
    this.error.set(null)
    return this.api.deleteWorkflowDefinition(workflowType, version).pipe(
      map(() => undefined),
      catchError((error: FactoryApiError) => {
        this.error.set(error)
        return throwError(() => error)
      }),
      finalize(() => this.deletingKey.set(null))
    )
  }
}
