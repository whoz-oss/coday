import { Injectable, computed, inject, signal } from '@angular/core'
import { Observable, catchError, finalize, of, tap } from 'rxjs'
import {
  CreateWorkflowRunRequest,
  CreateWorkflowRunResponse,
  FactoryApiError,
  FactoryApiService,
  NamespaceOption,
  WorkflowDefinition,
  extractNamespaceOptions,
  generateCorrelationId,
} from './factory-api.service'
import { extractWorkflowDefinitions } from './workflow-definitions-state.service'
import { compareSemver, groupLaunchWorkflows } from './launch-definitions'

/** Page-scoped state and coordination for launching a Factory run. */
@Injectable()
export class LaunchStateService {
  private readonly api = inject(FactoryApiService)

  readonly definitions = signal<WorkflowDefinition[]>([])
  /** Launchable workflows by name, each with its versions newest first (semantic order). */
  readonly workflows = computed(() => groupLaunchWorkflows(this.definitions()))
  /** Versions the catalog lists but that cannot be launched (e.g. a registry/repository conflict), by name then version. */
  readonly blocked = signal<WorkflowDefinition[]>([])
  readonly namespaces = signal<NamespaceOption[]>([])
  /** Loading of the workstream options. */
  readonly loading = signal(false)
  /** Loading of the workflow catalog of the current destination. */
  readonly definitionsLoading = signal(false)
  readonly definitionsError = signal<FactoryApiError | null>(null)
  readonly namespacesError = signal<FactoryApiError | null>(null)
  readonly submitting = signal(false)
  readonly submissionError = signal<FactoryApiError | null>(null)

  /** Identifies the latest catalog request: a slower, older response must never overwrite a newer one. */
  private definitionsRequest = 0

  /** Loads the workstreams the user can launch into. The workflow catalog is loaded per destination. */
  loadOptions(): void {
    this.loading.set(true)
    this.namespacesError.set(null)
    this.api
      .getNamespaces()
      .pipe(
        catchError((error: FactoryApiError) => {
          this.namespacesError.set(error)
          return of([])
        }),
        finalize(() => this.loading.set(false))
      )
      .subscribe((namespaces) => this.namespaces.set(extractNamespaceOptions(namespaces)))
  }

  /**
   * Loads the launchable catalog (registry + repository files) of one destination, or the global view when no
   * destination is chosen yet. Only the latest call wins.
   */
  loadDefinitions(namespaceId: string | null): void {
    const request = ++this.definitionsRequest
    this.definitionsLoading.set(true)
    this.definitionsError.set(null)
    this.api.getWorkflowDefinitions(namespaceId ?? undefined).subscribe({
      next: (payload) => {
        if (request !== this.definitionsRequest) return
        const listed = extractWorkflowDefinitions(payload)
        this.blocked.set(
          listed
            .filter(
              (definition) =>
                !!definition.workflowType &&
                !!definition.version &&
                definition.status !== 'DEPRECATED' &&
                definition.launchable === false
            )
            .sort(
              (left, right) =>
                left.workflowType!.localeCompare(right.workflowType!) || compareSemver(left.version, right.version)
            )
        )
        this.definitions.set(
          listed.filter(
            (definition) =>
              !!definition.workflowType &&
              !!definition.version &&
              definition.status !== 'DEPRECATED' &&
              definition.launchable !== false &&
              /^[0-9a-f]{64}$/.test(definition.definitionHash ?? '')
          )
        )
        this.definitionsLoading.set(false)
      },
      error: (error: FactoryApiError) => {
        if (request !== this.definitionsRequest) return
        this.definitions.set([])
        this.blocked.set([])
        this.definitionsError.set(error)
        this.definitionsLoading.set(false)
      },
    })
  }

  /** No destination is chosen: nothing is offered, and any request still in flight is ignored. */
  clearDefinitions(): void {
    this.definitionsRequest++
    this.definitions.set([])
    this.blocked.set([])
    this.definitionsError.set(null)
    this.definitionsLoading.set(false)
  }

  launch(request: CreateWorkflowRunRequest): Observable<CreateWorkflowRunResponse> {
    this.submitting.set(true)
    this.submissionError.set(null)
    return this.api.createWorkflowRun(request, generateCorrelationId()).pipe(
      tap({ error: (error: FactoryApiError) => this.submissionError.set(error) }),
      finalize(() => this.submitting.set(false))
    )
  }
}
