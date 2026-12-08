import { Injectable, computed, inject, signal } from '@angular/core'
import { FactoryStore, buildAgentOsCaseUrl } from '../../core/factory.store'
import { BlockSelection, CaseCost, TimelineBlock } from '../../core/models'

/** Page-scoped selection and derived presentation model for one session. */
@Injectable()
export class SessionPageState {
  private readonly store = inject(FactoryStore)
  private readonly runId = signal('')
  private readonly namespace = signal<string | undefined>(undefined)

  readonly selection = signal<BlockSelection | null>(null)
  /**
   * Automatic selection follows the current backend phase after every live
   * projection update. A selection made from the diagram or timeline pins the
   * requested step instead.
   */
  private readonly selectionPinnedByUser = signal(false)
  readonly session = computed(() => this.store.session(this.runId()))
  readonly parentRun = computed(() => this.store.parentRunFor(this.runId()))
  readonly run = computed(() => this.store.runs().find((candidate) => candidate.id === this.runId()))
  readonly selectedStepId = computed(() => this.selection()?.stepId ?? '')
  readonly selectedPhase = computed(() => {
    const session = this.session()
    if (!session) return undefined
    const selection = this.selection()
    if (!selection) return session.phase
    if (selection.kind === 'launch_request') return session.launchRequest
    if (selection.kind === 'human_wait') return session.phaseByWaitId?.get(selection.waitId ?? '')
    // An outcome ledger selection is more specific than its linked agent attempt.
    if (selection.executionId) return session.phaseByExecutionId?.get(selection.executionId)
    if (selection.attemptId) return session.phaseByAttemptId?.get(selection.attemptId)
    return session.phaseByStepId?.get(selection.stepId)
  })
  readonly selectedAttemptCaseId = computed(() => this.selection()?.caseId ?? this.selectedPhase()?.caseId)
  readonly selectedCaseCost = computed<CaseCost | null | undefined>(() => {
    const id = this.selectedAttemptCaseId()
    const costs = this.session()?.caseCostsByCaseId
    if (!id || costs === undefined) return undefined
    return costs && Object.hasOwn(costs, id) ? costs[id] : null
  })
  readonly selectedAttempt = computed(() => {
    const session = this.session()
    const attemptId = this.selection()?.attemptId
    return attemptId ? (session?.attempts?.find((attempt) => attempt.attemptId === attemptId) ?? null) : null
  })
  readonly selectedEvents = computed(() => {
    const session = this.session()
    if (!session) return []
    const selection = this.selection()
    if (!selection) return session.events
    if (selection.kind === 'launch_request' || selection.kind === 'human_wait') return []
    if (selection.executionId) {
      return session.eventsByExecutionId ? (session.eventsByExecutionId.get(selection.executionId) ?? []) : null
    }
    if (selection.attemptId) {
      return session.eventsByAttemptId ? (session.eventsByAttemptId.get(selection.attemptId) ?? []) : null
    }
    return session.eventsByStepId ? (session.eventsByStepId.get(selection.stepId) ?? []) : null
  })
  readonly namespaceId = computed(() => {
    const runNamespace = this.run()?.namespaceId
    if (runNamespace) return runNamespace
    const session = this.session()
    return (
      session?.agentQuestions?.find((question) => question.case?.namespaceId)?.case?.namespaceId ??
      session?.agentQuestionsError?.namespaceId ??
      ''
    )
  })

  selectSession(runId: string, namespaceId?: string): void {
    const ns = namespaceId ?? (runId === this.runId() ? this.namespace() : undefined)
    if (runId === this.runId() && ns === this.namespace()) return
    const previous = this.runId()
    if (previous) this.store.clearSessionSelection(previous)
    this.runId.set(runId)
    this.namespace.set(ns)
    this.selection.set(null)
    this.selectionPinnedByUser.set(false)
    if (runId) {
      this.store.selectSession(runId, ns)
      if (runId.includes('__f')) {
        this.store.loadParentRun(runId, ns)
      }
    }
  }

  selectDefaultStep(): void {
    const stepId = this.session()?.phase.stepId
    const currentSelection = this.selection()
    // Retain the selection object for an unchanged active step. Consumers use
    // its identity as a context-change signal (for example, EventLog resets
    // filters), so every SSE projection must not look like a new selection.
    if (stepId && !this.selectionPinnedByUser() && currentSelection?.stepId !== stepId) {
      this.selection.set({ stepId })
    }
  }

  selectStep(stepId: string): void {
    this.selectionPinnedByUser.set(true)
    this.selection.set({ stepId })
  }

  reconcileSelection(): void {
    // Automatic selection follows the current phase directly; only a pinned
    // user selection needs validity reconciliation against the refreshed view.
    if (!this.selectionPinnedByUser()) return
    const session = this.session()
    const selection = this.selection()
    if (!session || !selection) return
    const blocks = session.lanes.flatMap((lane) => [lane.request, ...lane.blocks]).filter(Boolean) as TimelineBlock[]
    const stillExists = blocks.some((block) => {
      if (selection.kind === 'human_wait') return block.kind === 'human_wait' && block.waitId === selection.waitId
      if (block.kind === 'human_wait') return false
      if (selection.kind === 'launch_request') return block.kind === 'launch_request'
      if (selection.executionId) return block.executionId === selection.executionId
      if (selection.attemptId) return block.attemptId === selection.attemptId
      return (block.stepId ?? block.label) === selection.stepId && !block.attemptId && !block.executionId
    })
    if (
      stillExists ||
      (selection.kind !== 'human_wait' &&
        !selection.attemptId &&
        !selection.executionId &&
        session.routingSteps?.some((step) => step.id === selection.stepId))
    )
      return
    const fallback = blocks.find((block) => block.kind !== 'human_wait') ?? blocks[0]
    if (fallback) this.selectBlock(fallback)
    else this.selection.set(null)
  }

  selectBlock(block: TimelineBlock): void {
    this.selectionPinnedByUser.set(true)
    const selection: BlockSelection = { stepId: block.stepId ?? block.label }
    if (block.kind === 'human_wait') {
      this.selection.set({ ...selection, kind: 'human_wait', waitId: block.waitId, caseId: block.caseId })
      return
    }
    if (block.kind === 'launch_request') selection.kind = 'launch_request'
    if (block.attemptId) selection.attemptId = block.attemptId
    if (block.caseId) selection.caseId = block.caseId
    if (block.executionId) selection.executionId = block.executionId
    this.selection.set(selection)
  }

  caseLink(caseId: string): string {
    return buildAgentOsCaseUrl(caseId, this.namespaceId() || undefined)
  }

  destroy(): void {
    const runId = this.runId()
    if (runId) this.store.clearSessionSelection(runId)
  }
}
