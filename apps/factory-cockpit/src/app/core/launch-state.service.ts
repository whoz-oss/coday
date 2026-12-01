import { Injectable, computed, inject, signal } from '@angular/core'
import { Observable, catchError, finalize, forkJoin, of, tap } from 'rxjs'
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
import { groupLaunchWorkflows } from './launch-definitions'

/** Page-scoped state and coordination for launching a Factory run. */
@Injectable()
export class LaunchStateService {
  private readonly api = inject(FactoryApiService)

  readonly definitions = signal<WorkflowDefinition[]>([])
  /** Launchable workflows by name, each with its versions newest first (semantic order). */
  readonly workflows = computed(() => groupLaunchWorkflows(this.definitions()))
  readonly namespaces = signal<NamespaceOption[]>([])
  readonly loading = signal(false)
  readonly definitionsError = signal<FactoryApiError | null>(null)
  readonly namespacesError = signal<FactoryApiError | null>(null)
  readonly submitting = signal(false)
  readonly submissionError = signal<FactoryApiError | null>(null)

  loadOptions(): void {
    this.loading.set(true)
    this.definitionsError.set(null)
    this.namespacesError.set(null)
    forkJoin({
      definitions: this.api.getWorkflowDefinitions().pipe(
        catchError((error: FactoryApiError) => {
          this.definitionsError.set(error)
          return of([])
        })
      ),
      namespaces: this.api.getNamespaces().pipe(
        catchError((error: FactoryApiError) => {
          this.namespacesError.set(error)
          return of([])
        })
      ),
    })
      .pipe(finalize(() => this.loading.set(false)))
      .subscribe(({ definitions, namespaces }) => {
        this.definitions.set(
          extractWorkflowDefinitions(definitions).filter(
            (definition) =>
              !!definition.workflowType &&
              !!definition.version &&
              definition.status !== 'DEPRECATED' &&
              /^[0-9a-f]{64}$/.test(definition.definitionHash ?? '')
          )
        )
        this.namespaces.set(extractNamespaceOptions(namespaces))
      })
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
