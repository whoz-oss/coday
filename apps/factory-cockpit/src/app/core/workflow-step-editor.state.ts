import { Injectable, computed, inject, signal } from '@angular/core'
import { finalize } from 'rxjs'
import { CODE_VERIFICATION_PRESETS, isCodeVerificationPreset } from './code-verification-presets'
import {
  FactoryApiError,
  FactoryApiService,
  FullWorkflowDefinition,
  FullWorkflowStep,
  CheckpointCommentRule,
  CheckpointSettings,
  NamespaceOption,
  extractNamespaceOptions,
} from './factory-api.service'

export interface StepDraft {
  entry: string[]
  mission: string
  exit: string[]
}

export function explicitContract(step: FullWorkflowStep): StepDraft | null {
  return Array.isArray(step['entry']) && typeof step['mission'] === 'string' && Array.isArray(step['exit'])
    ? { entry: [...step['entry']], mission: step['mission'], exit: [...step['exit']] }
    : null
}

/** Only the backend can authorize adoption and supply legacy obligations. */
export function legacyAdoption(step: FullWorkflowStep): StepDraft | null {
  const contract = step.legacyContract
  return contract?.adoptable && contract.entry && typeof contract.mission === 'string' && contract.exit
    ? { entry: [...contract.entry], mission: contract.mission, exit: [...contract.exit] }
    : null
}

export function validateDraft(draft: StepDraft): string | null {
  if (!draft.mission.trim() || draft.mission.length > 16000) return 'Prompt must contain 1–16,000 characters.'
  for (const [label, items] of [
    ['Pre-actions', draft.entry],
    ['Post-actions', draft.exit],
  ] as const) {
    if (items.length > 50 || items.some((item) => !item.trim() || item.length > 4000)) {
      return `${label}: at most 50 actions, each containing 1–4,000 characters. Remove empty actions.`
    }
  }
  return null
}

const SAFE_ID = /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/
/** Keep in sync with CheckpointSettings in Factory workflow/domain. */
const CHECKPOINT_LABEL_MAX = 64
const CHECKPOINT_COMMENTS: readonly string[] = ['none', 'optional', 'required']
/** Keep in sync with ModelIdentifier in Factory workflow/domain. */
const MODEL_ID = /^(?!.*:\/\/)[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}$/

/** The deterministic CI-check code step is the only non-agent step allowed to return on FAIL (real red CI only). */
export function isCiCheckStep(step: FullWorkflowStep): boolean {
  return step.responsibility?.kind === 'code' && step.responsibility.name === 'github-pr-checks'
}

const SEMVER = /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$/

/** Helpful early feedback only: registration always uses the canonical backend validator. */
export function validateStructure(
  definition: FullWorkflowDefinition,
  newCodeStepIds: ReadonlySet<string> = new Set()
): string | null {
  if (!SAFE_ID.test(definition.workflowType ?? ''))
    return 'Workflow type: use 1–128 letters, digits, dots, underscores or hyphens, starting with a letter or digit.'
  if (!definition.title?.trim() || definition.title.length > 256) return 'Workflow name must contain 1–256 characters.'
  const steps = definition.steps ?? []
  if (!steps.length || steps.length > 500) return 'Add between 1 and 500 blocks.'
  const ids = new Set(steps.map((step) => step.id))
  if (ids.size !== steps.length) return 'Duplicate block IDs are not allowed.'
  for (const step of steps) {
    if (!SAFE_ID.test(step.id)) return `Invalid block ID: ${step.id}`
    if (!step.name.trim() || step.name.length > 256) return `${step.id}: block name must contain 1–256 characters.`
    if (!step.responsibility?.name?.trim())
      return `${step.id}: ${
        step.responsibility?.kind === 'human'
          ? 'enter a human role.'
          : step.responsibility?.kind === 'code'
            ? 'select a code verifier.'
            : 'select an agent.'
      }`
    if (
      step.responsibility?.kind === 'code' &&
      newCodeStepIds.has(step.id) &&
      !isCodeVerificationPreset(step.responsibility.name)
    )
      return `${step.id}: select a supported code verifier.`
    const model = step.responsibility?.model
    if (model !== undefined) {
      if (step.responsibility?.kind !== 'agent') return `${step.id}: a model can only be set on an agent step.`
      if (!MODEL_ID.test(model))
        return `${step.id}: model must be an alias or API model name (letters, digits, . _ : / -), up to 128 characters.`
    }
    // Same rules as the Factory validators: absent, null and false mean no delegation on any step (and are dropped
    // from the stored definition); true is an agent-step opt-in only.
    const delegation: unknown = step.responsibility?.delegation
    if (delegation !== undefined && delegation !== null) {
      if (typeof delegation !== 'boolean') return `${step.id}: delegation must be true or false.`
      if (delegation && step.responsibility?.kind !== 'agent')
        return `${step.id}: delegation can only be set on an agent step.`
    }
    if (step.dependsOn?.some((id) => !ids.has(id))) return `${step.id}: missing predecessor.`
    if (step.checkpoint) {
      if (step.responsibility?.kind !== 'human') return `${step.id}: checkpoint settings only apply to a human step.`
      for (const [button, settings] of Object.entries(step.checkpoint)) {
        if (settings?.label !== undefined && (!settings.label.trim() || settings.label.length > CHECKPOINT_LABEL_MAX))
          return `${step.id}: the ${button} button label must contain 1–${CHECKPOINT_LABEL_MAX} characters.`
        if (settings?.comment !== undefined && !CHECKPOINT_COMMENTS.includes(settings.comment))
          return `${step.id}: the ${button} comment must be none, optional or required.`
      }
    }
    if (new Set(step.dependsOn).size !== (step.dependsOn?.length ?? 0)) return `${step.id}: duplicate predecessor.`
    const contract = explicitContract(step)
    if (contract) {
      const error = validateDraft(contract)
      if (error) return `${step.id}: ${error}`
    }
  }
  const visited = new Set<string>()
  const visiting = new Set<string>()
  const index = new Map(steps.map((step) => [step.id, step]))
  function cycle(id: string): boolean {
    if (visiting.has(id)) return true
    if (visited.has(id)) return false
    visiting.add(id)
    if (index.get(id)?.dependsOn?.some(cycle)) return true
    visiting.delete(id)
    visited.add(id)
    return false
  }
  if (steps.some((step) => cycle(step.id))) return 'Dependency cycle: remove a predecessor connection.'
  const routingError = validateRouting(steps)
  if (routingError) return routingError
  const replayScope = (target: string): Set<string> => {
    const scope = new Set([target])
    let changed = true
    while (changed) {
      changed = false
      for (const candidate of steps) {
        if (!scope.has(candidate.id) && candidate.dependsOn?.some((dependency) => scope.has(dependency))) {
          scope.add(candidate.id)
          changed = true
        }
      }
    }
    return scope
  }
  const returnRegions: Array<{ scope: Set<string>; maxCycles: number }> = []
  for (const step of steps) {
    const transitions = step.outcomeTransitions
    const pass = transitions?.pass
    const fail = transitions?.fail
    if (
      pass?.action === 'activate' &&
      (step.decision ||
        !pass.target ||
        !ids.has(pass.target) ||
        pass.target === step.id ||
        !steps.find((candidate) => candidate.id === pass.target)?.dependsOn?.includes(step.id) ||
        steps.some((candidate) => candidate.decision?.routes.some((route) => route.target === pass.target)))
    )
      return `${step.id}: PASS activation must target a non-conditional direct successor of a non-decision step.`
    const isSelfOrAncestor = (target: string): boolean => {
      if (target === step.id) return true
      const visited = new Set<string>()
      const visit = (id: string): boolean => {
        if (!visited.add(id)) return false
        const candidate = index.get(id)
        return candidate?.dependsOn?.some((dependency) => dependency === target || visit(dependency)) ?? false
      }
      return visit(step.id)
    }
    // FAIL and NEEDS_RESEARCH returns share the exact same replay rules and the same region budget.
    // Only the trigger eligibility differs: the CI-check code step may return on a real red CI, a human step on a
    // Reject, and only an agent step on NEEDS_RESEARCH.
    const returns = [
      {
        label: 'FAIL',
        outcome: fail,
        eligible: step.responsibility?.kind === 'agent' || step.responsibility?.kind === 'human' || isCiCheckStep(step),
      },
      {
        label: 'NEEDS_RESEARCH',
        outcome: transitions?.needsResearch,
        eligible: step.responsibility?.kind === 'agent',
      },
    ]
    for (const { label, outcome, eligible } of returns) {
      if (outcome?.action !== 'return') continue
      if (!eligible) return `${step.id}: ${label} return requires an agent step.`
      if (!outcome.target || !ids.has(outcome.target) || !isSelfOrAncestor(outcome.target))
        return `${step.id}: ${label} return must target this step or an ancestor.`
      if (
        outcome.maxCycles !== undefined &&
        (!Number.isInteger(outcome.maxCycles) || outcome.maxCycles < 1 || outcome.maxCycles > 10)
      )
        return `${step.id}: correction budget must be an integer from 1 to 10.`
      const scope = replayScope(outcome.target)
      for (const decision of steps.filter((candidate) => candidate.decision)) {
        const region = new Set([
          decision.id,
          ...(decision.decision?.routes.map((route) => route.target) ?? []),
          ...steps.filter((candidate) => candidate.join === decision.id).map((candidate) => candidate.id),
        ])
        if ([...region].some((id) => scope.has(id)) && ![...region].every((id) => scope.has(id)))
          return `${step.id}: ${label} return cannot split a conditional-routing region.`
      }
      if (
        steps.some(
          (candidate) =>
            scope.has(candidate.id) && ['Gitay', 'prepare-work-branch'].includes(candidate.responsibility?.name ?? '')
        )
      )
        return `${step.id}: ${label} return cannot replay branch initialization.`
      const maxCycles = outcome.maxCycles ?? 2
      if (
        returnRegions.some(
          (other) =>
            [...other.scope].some((id) => scope.has(id)) &&
            (![...other.scope].every((id) => scope.has(id)) ||
              ![...scope].every((id) => other.scope.has(id)) ||
              other.maxCycles !== maxCycles)
        )
      )
        return `${step.id}: ${label} return overlaps an incompatible correction scope.`
      returnRegions.push({ scope, maxCycles })
    }
  }
  return null
}

export function validateRouting(steps: FullWorkflowStep[]): string | null {
  const decisions = steps.filter((step) => step.decision)
  const joins = steps.filter((step) => step.join)
  if (!decisions.length && !joins.length) return null
  if (decisions.length !== 1 || joins.length !== 1)
    return 'Routing requires exactly one decision and one explicit join.'
  const decision = decisions[0]!
  const join = joins[0]!
  const config = decision.decision!
  if (decision.responsibility?.kind !== 'agent' || !['single', 'multiple'].includes(config.mode))
    return 'Decision requires an agent and single/multiple mode.'
  const routes = config.routes
  if (
    routes.length < 2 ||
    routes.length > 16 ||
    routes.some((route) => !SAFE_ID.test(route.name) || !SAFE_ID.test(route.target)) ||
    new Set(routes.map((route) => route.name)).size !== routes.length ||
    new Set(routes.map((route) => route.target)).size !== routes.length
  )
    return 'Configure 2–16 unique route names and distinct targets.'
  if (join.join !== decision.id || join.id === decision.id) return 'Join must reference the decision.'
  const targets = routes.map((route) => route.target)
  for (const target of targets) {
    const branch = steps.find((step) => step.id === target)
    if (
      !branch ||
      [decision.id, join.id].includes(target) ||
      branch.dependsOn?.length !== 1 ||
      branch.dependsOn[0] !== decision.id
    )
      return 'Each route targets one step depending only on the decision.'
    if (
      steps.filter((step) => step.dependsOn?.includes(target)).some((step) => step.id !== join.id) ||
      !join.dependsOn?.includes(target)
    )
      return 'Every branch must lead only and directly to the explicit join. Multi-step/nested branches are not supported.'
  }
  if (steps.some((step) => step.dependsOn?.includes(decision.id) && !targets.includes(step.id) && step.id !== join.id))
    return 'Decision fanout must use named routes.'
  return null
}

/** Page-scoped composer. Existing definitions are immutable; edits only create a new version. */
@Injectable()
export class WorkflowStepEditorState {
  private readonly api = inject(FactoryApiService)
  private baseline: FullWorkflowDefinition | null = null
  readonly creating = signal(false)
  readonly editing = signal(false)
  readonly structureDirty = signal(false)
  readonly namespaces = signal<NamespaceOption[]>([])
  readonly namespaceId = signal('')
  readonly agents = signal<string[]>([])
  readonly codeVerificationPresets = CODE_VERIFICATION_PRESETS
  private readonly newCodeStepIds = signal<ReadonlySet<string>>(new Set())
  readonly agentsLoading = signal(false)
  readonly discoveryError = signal<string | null>(null)
  private discoverySequence = 0
  readonly definition = signal<FullWorkflowDefinition | null>(null)
  readonly selectedId = signal<string | null>(null)
  readonly drafts = signal<Record<string, StepDraft>>({})
  readonly loading = signal(false)
  readonly saving = signal(false)
  readonly error = signal<string | null>(null)
  readonly saved = signal<string | null>(null)
  readonly targetVersion = signal('')
  readonly selected = computed(() => this.definition()?.steps?.find((step) => step.id === this.selectedId()) ?? null)
  readonly draft = computed(() => {
    const step = this.selected()
    return step ? (this.drafts()[step.id] ?? explicitContract(step)) : null
  })
  readonly dirty = computed(
    () =>
      this.structureDirty() ||
      Object.keys(this.drafts()).length > 0 ||
      this.targetVersion() !== (this.creating() ? '1.0.0' : '')
  )
  readonly validation = computed(() => {
    for (const draft of Object.values(this.drafts())) {
      const error = validateDraft(draft)
      if (error) return error
    }
    const definition = this.preview()
    return this.structureDirty() && definition ? validateStructure(definition, this.newCodeStepIds()) : null
  })
  readonly preview = computed(() => {
    const definition = this.definition()
    return definition
      ? { ...definition, steps: definition.steps?.map((step) => ({ ...step, ...this.drafts()[step.id] })) }
      : null
  })

  startNew(): void {
    this.creating.set(true)
    this.editing.set(true)
    this.baseline = { schemaVersion: '1', workflowType: '', version: '', title: '', steps: [] }
    this.definition.set(this.baseline)
    this.targetVersion.set('1.0.0')
    this.newCodeStepIds.set(new Set())
  }

  loadDiscovery(): void {
    this.api.getNamespaces().subscribe({
      next: (items) => this.namespaces.set(extractNamespaceOptions(items)),
      error: (error: FactoryApiError) => this.discoveryError.set(error.message || 'Unable to load namespaces.'),
    })
  }

  discoverAgents(namespaceId: string): void {
    this.namespaceId.set(namespaceId)
    this.agents.set([])
    this.discoveryError.set(null)
    const sequence = ++this.discoverySequence
    this.agentsLoading.set(!!namespaceId)
    if (!namespaceId) return
    this.api.getAgents(namespaceId).subscribe({
      next: (items) => {
        if (sequence !== this.discoverySequence) return
        this.agents.set([...new Set(items.map((item) => item.name))].sort())
        this.agentsLoading.set(false)
      },
      error: (error: FactoryApiError) => {
        if (sequence !== this.discoverySequence) return
        this.discoveryError.set(error.message || 'Unable to discover agents.')
        this.agentsLoading.set(false)
      },
    })
  }

  metadata(field: 'workflowType' | 'title', value: string): void {
    if (field === 'workflowType' && !this.creating()) return
    this.changeDefinition({ ...this.definition(), [field]: value })
  }

  addBlock(kind: 'agent' | 'human' | 'code' = 'agent'): void {
    if (!this.editing() || this.saving()) return
    const definition = this.definition()
    if (!definition || (definition.steps?.length ?? 0) >= 500) return
    let number = 1
    while (definition.steps?.some((step) => step.id === `step-${number}`)) number++
    const id = `step-${number}`
    this.changeDefinition({
      ...definition,
      steps: [
        ...(definition.steps ?? []),
        {
          id,
          name: `${kind === 'human' ? 'Human' : kind === 'code' ? 'Code' : 'Agent'} step ${number}`,
          responsibility: { kind, name: '' },
          dependsOn: [],
          ...(kind === 'agent' ? { entry: [], mission: '', exit: [] } : {}),
        },
      ],
    })
    if (kind === 'code') this.newCodeStepIds.update((ids) => new Set([...ids, id]))
    this.selectedId.set(id)
  }

  isNewCodeStep(id: string): boolean {
    return this.newCodeStepIds().has(id)
  }

  canRemoveSelected(): boolean {
    const step = this.selected()
    if (!this.editing() || !step || this.saving()) return false
    return (
      step.responsibility?.kind === 'agent' ||
      step.responsibility?.kind === 'human' ||
      (step.responsibility?.kind === 'code' &&
        (this.isNewCodeStep(step.id) || isCodeVerificationPreset(step.responsibility.name)))
    )
  }

  setCodeVerification(name: string): void {
    if (this.selected()?.responsibility?.kind === 'code' && isCodeVerificationPreset(name)) {
      this.updateBlock({ responsibility: { kind: 'code', name } })
    }
  }

  updateBlock(patch: Partial<FullWorkflowStep>): void {
    const selected = this.selected()
    if (!this.editing() || !selected || this.saving()) return
    const id = patch.id ?? selected.id
    if (id !== selected.id && (!SAFE_ID.test(id) || this.definition()?.steps?.some((step) => step.id === id))) {
      this.error.set('Block ID must be unique and use 1–128 safe characters, starting with a letter or digit.')
      return
    }
    const steps = this.definition()?.steps?.map((step) => ({
      ...(step.id === selected.id
        ? {
            ...step,
            ...patch,
            // Metadata was computed for the loaded role/dependency position. Never adopt stale obligations.
            legacyContract: patch.responsibility || patch.dependsOn || patch.name ? undefined : step.legacyContract,
          }
        : step),
      dependsOn: (step.id === selected.id ? (patch.dependsOn ?? step.dependsOn) : step.dependsOn)?.map((dep) =>
        dep === selected.id ? id : dep
      ),
      ...(id !== selected.id && step.decision
        ? {
            decision: {
              ...step.decision,
              routes: step.decision.routes.map((route) => ({
                ...route,
                target: route.target === selected.id ? id : route.target,
              })),
            },
          }
        : {}),
      ...(id !== selected.id && step.join ? { join: step.join === selected.id ? id : step.join } : {}),
      ...(id !== selected.id && step.outcomeTransitions
        ? {
            outcomeTransitions: {
              ...step.outcomeTransitions,
              ...(step.outcomeTransitions.pass?.target === selected.id
                ? { pass: { ...step.outcomeTransitions.pass, target: id } }
                : {}),
              ...(step.outcomeTransitions.fail?.target === selected.id
                ? { fail: { ...step.outcomeTransitions.fail, target: id } }
                : {}),
              ...(step.outcomeTransitions.needsResearch?.target === selected.id
                ? { needsResearch: { ...step.outcomeTransitions.needsResearch, target: id } }
                : {}),
            },
          }
        : {}),
    }))
    if (id !== selected.id) {
      const drafts = { ...this.drafts() }
      const draft = drafts[selected.id]
      if (draft) {
        drafts[id] = draft
        delete drafts[selected.id]
      }
      this.drafts.set(drafts)
      this.newCodeStepIds.update((ids) => {
        if (!ids.has(selected.id)) return ids
        const next = new Set(ids)
        next.delete(selected.id)
        next.add(id)
        return next
      })
    }
    this.changeDefinition({ ...this.definition(), steps })
    this.selectedId.set(id)
  }

  setRoutingMode(mode: string): void {
    const step = this.selected()
    if (!step || step.responsibility?.kind !== 'agent') return
    if (mode === '') {
      this.updateBlock({ decision: undefined })
      return
    }
    if (mode !== 'single' && mode !== 'multiple') return
    this.updateBlock({
      decision: {
        mode,
        routes: step.decision?.routes ?? [
          { name: 'route-1', target: '' },
          { name: 'route-2', target: '' },
        ],
      },
    })
  }

  /**
   * Sets the label or the comment rule of one checkpoint button of the selected human step. A value that equals the
   * default (an empty label, or an `optional` comment) is removed, and an emptied setting disappears entirely, so a
   * step left at its defaults serializes exactly like one that never had the setting (same definition hash).
   */
  updateCheckpoint(button: 'approve' | 'reject', field: 'label' | 'comment', raw: string): void {
    const step = this.selected()
    if (step?.responsibility?.kind !== 'human') return
    const value = field === 'label' ? raw.trim() : raw
    const kept = value && !(field === 'comment' && value === 'optional') ? value : undefined
    const next: Record<string, string> = { ...step.checkpoint?.[button] }
    if (kept === undefined) delete next[field]
    else next[field] = kept
    const checkpoint: CheckpointSettings = { ...step.checkpoint }
    if (Object.keys(next).length > 0) checkpoint[button] = next
    else delete checkpoint[button]
    this.updateBlock({ checkpoint: Object.keys(checkpoint).length > 0 ? checkpoint : undefined })
  }

  checkpointComment(step: FullWorkflowStep | null, button: 'approve' | 'reject'): CheckpointCommentRule {
    return step?.checkpoint?.[button]?.comment ?? 'optional'
  }

  checkpointLabel(step: FullWorkflowStep | null, button: 'approve' | 'reject'): string {
    return step?.checkpoint?.[button]?.label ?? ''
  }

  canConfigureFailReturn(step: FullWorkflowStep | null = this.selected()): boolean {
    const kind = step?.responsibility?.kind
    return kind === 'agent' || kind === 'human' || (!!step && isCiCheckStep(step))
  }

  /** Unlike FAIL, only an agent step can report NEEDS_RESEARCH: not the CI-check code step, not a human gate. */
  canConfigureNeedsResearchReturn(step: FullWorkflowStep | null = this.selected()): boolean {
    return step?.responsibility?.kind === 'agent'
  }

  canConfigurePassActivate(step: FullWorkflowStep | null = this.selected()): boolean {
    return !!step && !step.decision && this.passActivationTargets(step).length > 0
  }

  passActivationTargets(step: FullWorkflowStep | null = this.selected()): FullWorkflowStep[] {
    if (!step || step.decision) return []
    return (this.definition()?.steps ?? []).filter(
      (candidate) =>
        candidate.dependsOn?.includes(step.id) &&
        !(this.definition()?.steps ?? []).some((source) =>
          source.decision?.routes.some((route) => route.target === candidate.id)
        )
    )
  }

  updateOutcome(action: 'pass' | 'fail' | 'needsResearch', value: 'continue' | 'activate' | 'block' | 'return'): void {
    const step = this.selected()
    if (
      !step ||
      (action === 'fail' && value === 'return' && !this.canConfigureFailReturn(step)) ||
      (action === 'needsResearch' && value === 'return' && !this.canConfigureNeedsResearchReturn(step)) ||
      (action === 'pass' && value === 'activate' && !this.canConfigurePassActivate(step))
    )
      return
    const current = step.outcomeTransitions ?? {}
    if (action === 'pass') {
      this.updateBlock({
        outcomeTransitions: {
          ...current,
          pass: value === 'activate' ? { action: 'activate' } : { action: 'continue' },
        },
      })
    } else {
      const next = value === 'return' ? { action: 'return' as const, maxCycles: 2 } : { action: 'block' as const }
      this.updateBlock({
        outcomeTransitions: action === 'fail' ? { ...current, fail: next } : { ...current, needsResearch: next },
      })
    }
  }

  updateOutcomeTarget(action: 'pass' | 'fail' | 'needsResearch', target: string): void {
    const current = this.selected()?.outcomeTransitions
    if (!current) return
    const branch = current[action]
    if (!branch) return
    this.updateBlock({ outcomeTransitions: { ...current, [action]: { ...branch, target } } })
  }

  updateFailBudget(raw: string): void {
    this.updateReturnBudget('fail', raw)
  }

  updateNeedsResearchBudget(raw: string): void {
    this.updateReturnBudget('needsResearch', raw)
  }

  private updateReturnBudget(action: 'fail' | 'needsResearch', raw: string): void {
    const current = this.selected()?.outcomeTransitions
    const branch = current?.[action]
    if (!current || branch?.action !== 'return') return
    const maxCycles = Number(raw)
    this.updateBlock({
      outcomeTransitions:
        action === 'fail'
          ? { ...current, fail: { ...branch, maxCycles } }
          : { ...current, needsResearch: { ...branch, maxCycles } },
    })
  }

  updateRoute(index: number, field: 'name' | 'target', value: string): void {
    const decision = this.selected()?.decision
    if (!decision) return
    this.updateBlock({
      decision: {
        ...decision,
        routes: decision.routes.map((route, i) => (i === index ? { ...route, [field]: value } : route)),
      },
    })
  }

  addRoute(): void {
    const decision = this.selected()?.decision
    if (decision && decision.routes.length < 16)
      this.updateBlock({ decision: { ...decision, routes: [...decision.routes, { name: '', target: '' }] } })
  }

  removeRoute(index: number): void {
    const decision = this.selected()?.decision
    if (decision) this.updateBlock({ decision: { ...decision, routes: decision.routes.filter((_, i) => i !== index) } })
  }

  setAgent(name: string): void {
    const step = this.selected()
    if (step?.responsibility?.kind === 'agent' && this.agents().includes(name)) {
      // The model override and the delegation opt-in belong to the step, not to the chosen agent: keep them.
      this.updateBlock({
        responsibility: {
          kind: 'agent',
          name,
          ...(step.responsibility.model ? { model: step.responsibility.model } : {}),
          ...(step.responsibility.delegation ? { delegation: true } : {}),
        },
      })
    }
  }

  /**
   * Optional AgentOS model override of an agent step. An empty value removes the key entirely, so a cleared step
   * serializes exactly like a legacy one (never `model: ''`).
   */
  setModel(raw: string): void {
    const step = this.selected()
    if (step?.responsibility?.kind !== 'agent') return
    const model = raw.trim()
    const { kind, name, delegation } = step.responsibility
    this.updateBlock({
      responsibility: { kind, name, ...(model ? { model } : {}), ...(delegation ? { delegation: true } : {}) },
    })
  }

  /**
   * Opt-in delegation of an agent step to its sub-agents. Off removes the key entirely, so an unchanged step
   * serializes exactly like a legacy one (never `delegation: false`).
   */
  setDelegation(enabled: boolean): void {
    const step = this.selected()
    if (step?.responsibility?.kind !== 'agent') return
    const { kind, name, model } = step.responsibility
    this.updateBlock({
      responsibility: { kind, name, ...(model ? { model } : {}), ...(enabled ? { delegation: true } : {}) },
    })
  }

  addHumanContract(): void {
    const step = this.selected()
    if (this.editing() && !this.saving() && step?.responsibility?.kind === 'human' && !this.draft()) {
      this.setDraft(step.id, { entry: [], mission: step.name, exit: [] })
    }
  }

  addExistingCodeInstructions(): void {
    const step = this.selected()
    if (
      this.editing() &&
      !this.saving() &&
      step?.responsibility?.kind === 'code' &&
      !this.isNewCodeStep(step.id) &&
      !this.draft()
    ) {
      this.setDraft(step.id, { entry: [], mission: step.name, exit: [] })
    }
  }

  connect(predecessor: string, checked: boolean): void {
    const step = this.selected()
    if (
      !step ||
      predecessor === step.id ||
      !this.definition()?.steps?.some((candidate) => candidate.id === predecessor)
    )
      return
    this.updateBlock({
      dependsOn: checked
        ? [...new Set([...(step.dependsOn ?? []), predecessor])]
        : step.dependsOn?.filter((id) => id !== predecessor),
    })
  }

  removeBlock(): void {
    const selected = this.selected()
    if (!this.canRemoveSelected() || !selected) return
    const steps =
      this.definition()
        ?.steps?.filter((step) => step.id !== selected.id)
        .map((step) => ({
          ...step,
          dependsOn: step.dependsOn?.filter((id) => id !== selected.id),
          ...(step.decision
            ? {
                decision: {
                  ...step.decision,
                  routes: step.decision.routes.filter((route) => route.target !== selected.id),
                },
              }
            : {}),
          ...(step.join === selected.id ? { join: undefined } : {}),
          ...(step.outcomeTransitions
            ? {
                outcomeTransitions: {
                  ...(step.outcomeTransitions.pass?.target === selected.id
                    ? { pass: { action: 'continue' as const } }
                    : step.outcomeTransitions.pass
                      ? { pass: step.outcomeTransitions.pass }
                      : {}),
                  ...(step.outcomeTransitions.fail?.target === selected.id
                    ? { fail: { action: 'block' as const } }
                    : step.outcomeTransitions.fail
                      ? { fail: step.outcomeTransitions.fail }
                      : {}),
                  ...(step.outcomeTransitions.needsResearch?.target === selected.id
                    ? { needsResearch: { action: 'block' as const } }
                    : step.outcomeTransitions.needsResearch
                      ? { needsResearch: step.outcomeTransitions.needsResearch }
                      : {}),
                },
              }
            : {}),
          legacyContract: step.dependsOn?.includes(selected.id) ? undefined : step.legacyContract,
        })) ?? []
    const drafts = { ...this.drafts() }
    delete drafts[selected.id]
    this.drafts.set(drafts)
    this.newCodeStepIds.update((ids) => {
      const next = new Set(ids)
      next.delete(selected.id)
      return next
    })
    this.changeDefinition({ ...this.definition(), steps })
    this.selectedId.set(steps[0]?.id ?? null)
  }

  private changeDefinition(definition: FullWorkflowDefinition): void {
    if (!this.editing() || this.saving()) return
    this.definition.set(definition)
    this.structureDirty.set(true)
    this.saved.set(null)
    this.error.set(null)
  }

  load(type: string, version: string, namespaceId?: string): void {
    if (!type || !version) {
      this.error.set('Missing route parameters (type or version).')
      return
    }
    this.loading.set(true)
    this.saved.set(null)
    this.error.set(null)
    // Without a destination the call keeps its historical two-argument shape.
    const request = namespaceId
      ? this.api.getWorkflowDefinition(type, version, namespaceId)
      : this.api.getWorkflowDefinition(type, version)
    request.pipe(finalize(() => this.loading.set(false))).subscribe({
      next: (definition) => {
        this.baseline = definition
        this.definition.set(definition)
        this.creating.set(false)
        this.editing.set(false)
        this.drafts.set({})
        this.structureDirty.set(false)
        this.selectedId.set(definition.steps?.[0]?.id ?? null)
        this.targetVersion.set('')
        this.newCodeStepIds.set(new Set())
      },
      error: (error: FactoryApiError) => this.error.set(error.message || 'Unable to load workflow definition.'),
    })
  }

  select(id: string): void {
    if (!this.saving()) this.selectedId.set(id)
  }

  adopt(): void {
    const step = this.selected()
    const draft = step && legacyAdoption(step)
    if (this.editing() && step && draft && !this.saving()) this.setDraft(step.id, draft)
  }

  update(field: keyof StepDraft, value: string | string[]): void {
    const step = this.selected()
    const draft = this.draft()
    if (!this.editing() || !step || !draft || this.saving()) return
    this.setDraft(step.id, { ...draft, [field]: value })
  }

  private setDraft(id: string, draft: StepDraft): void {
    this.drafts.update((drafts) => ({ ...drafts, [id]: draft }))
    this.saved.set(null)
    this.error.set(null)
  }

  edit(): void {
    if (this.definition() && !this.saving()) {
      this.editing.set(true)
      this.saved.set(null)
    }
  }

  cancel(): void {
    if (this.saving()) return
    this.discard()
    this.editing.set(false)
  }

  discard(): void {
    if (!this.saving()) {
      this.drafts.set({})
      this.definition.set(this.baseline)
      this.structureDirty.set(false)
      this.targetVersion.set(this.creating() ? '1.0.0' : '')
      this.newCodeStepIds.set(new Set())
      this.selectedId.set(this.baseline?.steps?.[0]?.id ?? null)
      this.error.set(null)
      this.saved.set(null)
    }
  }

  save(): void {
    const source = this.definition()
    if (!this.editing() || !source || !this.dirty() || this.saving()) return
    const validation = this.validation()
    if (validation) {
      this.error.set(validation)
      return
    }
    const workflowType = source.workflowType?.trim()
    const version = this.targetVersion().trim()
    if (!workflowType || !SEMVER.test(version) || version === source.version) {
      this.error.set(
        'Choose a new version in MAJOR.MINOR.PATCH format. Existing definitions and active runs are never modified.'
      )
      return
    }
    const drafts = this.drafts()
    const definition: FullWorkflowDefinition = {
      ...source,
      version,
      steps: source.steps?.map((step) => {
        const authored = { ...step, ...drafts[step.id] }
        delete authored.legacyContract
        return authored
      }),
    }
    // Registry status and provenance are read-only metadata: they must never reach the authored payload (the backend rejects them).
    delete definition.registryStatus
    delete definition.registrySources
    this.saving.set(true)
    this.error.set(null)
    this.api
      .createWorkflowDefinition(definition)
      .pipe(finalize(() => this.saving.set(false)))
      .subscribe({
        next: (record) => {
          this.saved.set(
            `Saved ${record.workflowType}@${record.version} · hash ${record.definitionHash ?? 'unavailable'}. Original definition and runs unchanged.`
          )
          // Resolve the saved identity from the registration response, not the creation route.
          const savedDefinition = {
            ...definition,
            workflowType: record.workflowType ?? definition.workflowType,
            version: record.version ?? definition.version,
            // A newly saved version is always active, even when the edited one was archived.
            registryStatus: 'ACTIVE' as const,
            // The saved version lives in the registry only (a repository file is never written by Factory).
            registrySources: ['REGISTRY' as const],
          }
          this.baseline = savedDefinition
          this.definition.set(savedDefinition)
          this.editing.set(false)
          this.drafts.set({})
          this.structureDirty.set(false)
          this.creating.set(false)
          this.newCodeStepIds.set(new Set())
          this.targetVersion.set('')
        },
        error: (error: FactoryApiError) => {
          const path = error.details?.['path']
          this.error.set(`${error.message || 'Save failed.'}${path ? ` (${path})` : ''}`)
        },
      })
  }
}
