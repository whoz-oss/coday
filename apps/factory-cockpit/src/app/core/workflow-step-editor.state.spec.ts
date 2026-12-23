import { TestBed } from '@angular/core/testing'
import { of, Subject } from 'rxjs'
import { FactoryApiService, FullWorkflowStep } from './factory-api.service'
import {
  WorkflowStepEditorState,
  explicitContract,
  legacyAdoption,
  validateDraft,
  validateStructure,
} from './workflow-step-editor.state'
import {
  estimateCardHeight,
  layoutDefinition,
  stepCardLines,
} from '../features/workflows/workflow-definition-diagram.component'
import { CODE_VERIFICATION_PRESETS, isCodeVerificationPreset } from './code-verification-presets'

describe('workflow block composition', () => {
  function setup() {
    const response = new Subject<{ workflowType: string; version: string; definitionHash: string }>()
    const api = {
      getNamespaces: jest.fn().mockReturnValue(of([{ id: 'ns', name: 'Team' }])),
      getAgents: jest.fn().mockReturnValue(of([{ name: 'Dev' }, { name: 'Architect' }])),
      createWorkflowDefinition: jest.fn().mockReturnValue(response),
    }
    TestBed.configureTestingModule({
      providers: [WorkflowStepEditorState, { provide: FactoryApiService, useValue: api }],
    })
    const state = TestBed.inject(WorkflowStepEditorState)
    state.startNew()
    return { state, api, response }
  }

  it('exposes only the closed code-verifier authoring presets', () => {
    expect(CODE_VERIFICATION_PRESETS.map((preset) => preset.id)).toEqual([
      'build',
      'frontend-build',
      'frontend-tests',
      'github-pr-checks',
    ])
    expect(isCodeVerificationPreset('build')).toBe(true)
    expect(CODE_VERIFICATION_PRESETS.find((preset) => preset.id === 'frontend-build')?.hint).toContain(
      'buildHosts (default: aphrodite, admin, agentic-studio, copilot-chat)'
    )
    expect(CODE_VERIFICATION_PRESETS.find((preset) => preset.id === 'frontend-tests')?.hint).toContain(
      'claims.modifiedFiles'
    )
    expect(isCodeVerificationPreset('lint')).toBe(false)
    expect(isCodeVerificationPreset('from-inputs')).toBe(false)
  })

  it('adds a code step only with a chosen preset and serializes no shell command', () => {
    const { state, api } = setup()
    state.metadata('workflowType', 'verification')
    state.metadata('title', 'Verification')
    state.addBlock('code')
    expect(state.validation()).toContain('select a code verifier')
    state.setCodeVerification('lint')
    expect(state.selected()?.responsibility?.name).toBe('')
    state.setCodeVerification('build')
    expect(state.validation()).toBeNull()
    state.save()
    expect(api.createWorkflowDefinition).toHaveBeenCalledWith(
      expect.objectContaining({
        steps: [
          expect.objectContaining({
            responsibility: { kind: 'code', name: 'build' },
            dependsOn: [],
          }),
        ],
      })
    )
    expect(JSON.stringify(api.createWorkflowDefinition.mock.calls[0][0])).not.toContain('command')
  })

  it('preserves existing unknown code responsibilities while rejecting an unknown newly-authored value', () => {
    const { state } = setup()
    state.definition.set({
      workflowType: 'existing',
      title: 'Existing',
      version: '1.0.0',
      steps: [
        { id: 'legacy', name: 'Legacy', responsibility: { kind: 'code', name: 'prepare-work-branch' }, dependsOn: [] },
        {
          id: 'neighbour',
          name: 'Neighbour',
          responsibility: { kind: 'human', name: 'Reviewer' },
          dependsOn: ['legacy'],
        },
      ],
    })
    state.select('legacy')
    state.edit()
    state.updateBlock({ id: 'legacy-preserved' })
    expect(state.selected()?.responsibility).toEqual({ kind: 'code', name: 'prepare-work-branch' })
    expect(state.definition()?.steps?.[1]?.dependsOn).toEqual(['legacy-preserved'])
    expect(state.canRemoveSelected()).toBe(false)
    expect(state.validation()).toBeNull()
    state.select('neighbour')
    state.removeBlock()
    expect(state.definition()?.steps).toEqual([
      expect.objectContaining({
        id: 'legacy-preserved',
        responsibility: { kind: 'code', name: 'prepare-work-branch' },
      }),
    ])
    state.addBlock('code')
    state.updateBlock({ responsibility: { kind: 'code', name: 'custom-verifier' } })
    expect(state.validation()).toContain('supported code verifier')
  })

  it('serializes an existing unknown code verifier unchanged in a new immutable version', () => {
    const { state, api } = setup()
    state.definition.set({
      workflowType: 'existing',
      title: 'Existing',
      version: '1.0.0',
      steps: [
        { id: 'legacy', name: 'Legacy', responsibility: { kind: 'code', name: 'custom-verifier' }, dependsOn: [] },
      ],
    })
    state.select('legacy')
    state.edit()
    state.updateBlock({ name: 'Legacy verification' })
    state.targetVersion.set('1.0.1')
    state.save()
    expect(api.createWorkflowDefinition).toHaveBeenCalledWith(
      expect.objectContaining({
        version: '1.0.1',
        steps: [expect.objectContaining({ responsibility: { kind: 'code', name: 'custom-verifier' } })],
      })
    )
  })

  it('removes a known code step and cleans only its direct routing references', () => {
    const { state } = setup()
    state.definition.set({
      workflowType: 'cleanup',
      title: 'Cleanup',
      version: '1.0.0',
      steps: [
        { id: 'verify', name: 'Verify', responsibility: { kind: 'code', name: 'build' }, dependsOn: [] },
        {
          id: 'route',
          name: 'Route',
          responsibility: { kind: 'agent', name: 'Dev' },
          dependsOn: ['verify'],
          decision: { mode: 'single', routes: [{ name: 'checked', target: 'verify' }] },
        },
        {
          id: 'join',
          name: 'Join',
          responsibility: { kind: 'agent', name: 'Dev' },
          dependsOn: ['verify'],
          join: 'route',
        },
      ],
    })
    state.select('verify')
    state.edit()
    state.removeBlock()
    expect(state.definition()?.steps?.map((step) => step.id)).toEqual(['route', 'join'])
    expect(state.definition()?.steps?.[0].dependsOn).toEqual([])
    expect(state.definition()?.steps?.[0].decision?.routes).toEqual([])
    expect(state.definition()?.steps?.[1].join).toBe('route')
    expect(state.validation()).toContain('Configure 2–16')
  })

  it('does not add code steps at the 500-step limit or while saving', () => {
    const { state } = setup()
    state.definition.set({
      ...state.definition(),
      steps: Array.from({ length: 500 }, (_, index) => ({
        id: `step-${index + 1}`,
        name: `Step ${index + 1}`,
        responsibility: { kind: 'human', name: 'Reviewer' },
        dependsOn: [],
      })),
    })
    state.addBlock('code')
    expect(state.definition()?.steps).toHaveLength(500)
    state.definition.set({ ...state.definition(), steps: [] })
    state.saving.set(true)
    state.addBlock('code')
    expect(state.definition()?.steps).toEqual([])
  })

  it('edits and serializes named routes mode targets and join without losing them on selection or rename', () => {
    const { state, api } = setup()
    state.metadata('workflowType', 'routing')
    state.metadata('title', 'Routing')
    state.discoverAgents('ns')
    for (let i = 0; i < 4; i++) {
      state.addBlock()
      state.setAgent(i === 0 ? 'Architect' : 'Dev')
      state.update('mission', 'Scoped work')
    }
    state.select('step-1')
    state.setRoutingMode('multiple')
    state.updateRoute(0, 'target', 'step-2')
    state.updateRoute(1, 'target', 'step-3')
    state.select('step-2')
    state.connect('step-1', true)
    state.select('step-3')
    state.connect('step-1', true)
    state.select('step-4')
    state.connect('step-2', true)
    state.connect('step-3', true)
    state.updateBlock({ join: 'step-1' })
    expect(state.validation()).toBeNull()
    state.select('step-1')
    state.updateBlock({ id: 'architect' })
    expect(state.definition()?.steps?.[3].join).toBe('architect')
    state.select('step-2')
    state.updateBlock({ id: 'frontend' })
    expect(state.definition()?.steps?.[0].decision?.routes[0].target).toBe('frontend')
    state.select('architect')
    state.setRoutingMode('single')
    expect(state.selected()?.decision?.mode).toBe('single')
    expect(layoutDefinition(state.preview()?.steps ?? []).edges.find((edge) => edge.to === 'frontend')?.label).toBe(
      'route-1 (single)'
    )
    state.save()
    const payload = api.createWorkflowDefinition.mock.calls[0][0]
    expect(JSON.parse(JSON.stringify(payload)).steps[0].decision).toEqual({
      mode: 'single',
      routes: [
        { name: 'route-1', target: 'frontend' },
        { name: 'route-2', target: 'step-3' },
      ],
    })
    expect(payload.steps[3].join).toBe('architect')
  })

  it('rejects incomplete duplicate and unsupported routing topologies before save', () => {
    const step = (id: string, dependsOn: string[] = []) => ({
      id,
      name: id,
      dependsOn,
      responsibility: { kind: 'agent', name: 'Dev' },
    })
    const decision = {
      mode: 'multiple' as const,
      routes: [
        { name: 'frontend', target: 'f' },
        { name: 'backend', target: 'b' },
      ],
    }
    const base = {
      workflowType: 'x',
      title: 'X',
      steps: [{ ...step('a'), decision }, step('f', ['a']), step('b', ['a']), { ...step('j', ['f', 'b']), join: 'a' }],
    }
    expect(validateStructure(base)).toBeNull()
    expect(validateStructure({ ...base, steps: base.steps.filter((step) => step.id !== 'j') })).toContain(
      'explicit join'
    )
    expect(validateStructure({ ...base, steps: [...base.steps, step('escape', ['f'])] })).toContain('only and directly')
    expect(
      validateStructure({
        ...base,
        steps: base.steps.map((candidate) =>
          candidate.id === 'a' ? { ...candidate, decision: { ...decision, routes: [decision.routes[0]] } } : candidate
        ),
      })
    ).toContain('Configure 2–16')
    expect(
      validateStructure({
        ...base,
        steps: base.steps.map((step) =>
          step.id === 'a'
            ? { ...step, decision: { ...decision, routes: [decision.routes[0], decision.routes[0]] } }
            : step
        ),
      })
    ).toContain('unique')
  })

  it('round-trips outcome transitions, rewrites targets on rename and resets them when their target is removed', () => {
    const { state, api } = setup()
    state.metadata('workflowType', 'correction')
    state.metadata('title', 'Correction')
    state.discoverAgents('ns')
    for (let i = 0; i < 2; i++) {
      state.addBlock()
      state.setAgent('Dev')
      state.update('mission', 'Work')
    }
    state.select('step-2')
    state.connect('step-1', true)
    state.select('step-1')
    state.updateOutcome('pass', 'activate')
    state.updateOutcomeTarget('pass', 'step-1')
    expect(state.validation()).toContain('direct successor')
    state.updateOutcome('pass', 'continue')
    state.select('step-2')
    state.updateOutcome('fail', 'return')
    state.updateOutcomeTarget('fail', 'step-1')
    state.updateFailBudget('2')
    expect(state.validation()).toBeNull()
    expect(state.canConfigureFailReturn()).toBe(true)
    state.select('step-1')
    state.updateBlock({ id: 'implement' })
    expect(state.definition()?.steps?.[1]?.outcomeTransitions?.fail).toEqual({
      action: 'return',
      target: 'implement',
      maxCycles: 2,
    })
    state.removeBlock()
    expect(state.definition()?.steps?.[0]?.outcomeTransitions?.fail).toEqual({ action: 'block' })
    state.save()
    expect(api.createWorkflowDefinition.mock.calls[0][0].steps[0].outcomeTransitions.fail).toEqual({ action: 'block' })
  })

  it('matches the backend outcome contract: return requires an agent, self/ancestor and a 1–10 integer budget', () => {
    const base: any = {
      workflowType: 'x',
      title: 'X',
      steps: [
        {
          id: 'a',
          name: 'A',
          responsibility: { kind: 'agent', name: 'Dev' },
          dependsOn: [],
          outcomeTransitions: { fail: { action: 'return', target: 'missing', maxCycles: 0 } },
        },
      ],
    }
    expect(validateStructure(base)).toContain('ancestor')
    base.steps[0].outcomeTransitions.fail.target = 'a'
    expect(validateStructure(base)).toContain('budget')
    base.steps[0].outcomeTransitions.fail.maxCycles = 2
    base.steps[0].responsibility.kind = 'code'
    expect(validateStructure(base)).toContain('agent step')
    // The deterministic CI-check code step is the single exception (real red CI only).
    base.steps[0].responsibility.name = 'github-pr-checks'
    expect(validateStructure(base)).toBeNull()
  })

  it('offers FAIL return on the github-pr-checks code step only', () => {
    const { state } = setup()
    state.definition.set({
      workflowType: 'ci',
      title: 'CI',
      version: '1.0.0',
      steps: [
        { id: 'design', name: 'Design', responsibility: { kind: 'agent', name: 'Architect' }, dependsOn: [] },
        { id: 'ci', name: 'CI', responsibility: { kind: 'code', name: 'github-pr-checks' }, dependsOn: ['design'] },
        { id: 'build', name: 'Build', responsibility: { kind: 'code', name: 'build' }, dependsOn: ['design'] },
      ],
    })
    state.select('ci')
    expect(state.canConfigureFailReturn()).toBe(true)
    state.select('build')
    expect(state.canConfigureFailReturn()).toBe(false)
    state.select('ci')
    state.edit()
    state.updateOutcome('fail', 'return')
    state.updateOutcomeTarget('fail', 'design')
    expect(state.selected()?.outcomeTransitions?.fail).toEqual({ action: 'return', target: 'design', maxCycles: 2 })
    expect(state.validation()).toBeNull()
  })

  it('offers FAIL return on a human step as a reviewer Reject, with the same target and budget rules', () => {
    const { state } = setup()
    state.definition.set({
      workflowType: 'review',
      title: 'Review',
      version: '1.0.0',
      steps: [
        { id: 'plan', name: 'Plan', responsibility: { kind: 'agent', name: 'Architect' }, dependsOn: [] },
        { id: 'gate', name: 'Gate', responsibility: { kind: 'human', name: 'Owner' }, dependsOn: ['plan'] },
      ],
    })
    state.select('gate')
    state.edit()
    expect(state.canConfigureFailReturn()).toBe(true)
    state.updateOutcome('fail', 'return')
    state.updateOutcomeTarget('fail', 'plan')
    expect(state.selected()?.outcomeTransitions?.fail).toEqual({ action: 'return', target: 'plan', maxCycles: 2 })
    expect(state.validation()).toBeNull()
    // The target must still be this step or an ancestor.
    state.updateOutcomeTarget('fail', 'missing')
    expect(state.validation()).toContain('ancestor')
  })

  describe('checkpoint settings of a human step', () => {
    function humanSetup() {
      const ctx = setup()
      ctx.state.definition.set({
        workflowType: 'review',
        title: 'Review',
        version: '1.0.0',
        steps: [
          { id: 'plan', name: 'Plan', responsibility: { kind: 'agent', name: 'Architect' }, dependsOn: [] },
          { id: 'gate', name: 'Gate', responsibility: { kind: 'human', name: 'Owner' }, dependsOn: ['plan'] },
        ],
      })
      ctx.state.select('gate')
      ctx.state.edit()
      return ctx
    }

    it('stores a label and a comment rule per button', () => {
      const { state } = humanSetup()
      state.updateCheckpoint('reject', 'label', '  Request changes ')
      state.updateCheckpoint('reject', 'comment', 'required')
      state.updateCheckpoint('approve', 'comment', 'none')

      expect(state.selected()?.checkpoint).toEqual({
        approve: { comment: 'none' },
        reject: { label: 'Request changes', comment: 'required' },
      })
      expect(state.checkpointComment(state.selected(), 'reject')).toBe('required')
      expect(state.validation()).toBeNull()
    })

    it('removes a value back at its default, and the whole setting once nothing is left', () => {
      const { state } = humanSetup()
      state.updateCheckpoint('reject', 'label', 'Request changes')
      state.updateCheckpoint('reject', 'comment', 'required')

      state.updateCheckpoint('reject', 'comment', 'optional')
      expect(state.selected()?.checkpoint).toEqual({ reject: { label: 'Request changes' } })
      state.updateCheckpoint('reject', 'label', '   ')

      // Same shape as a step that never had the setting, so the definition hash does not change.
      expect(state.selected()?.checkpoint).toBeUndefined()
    })

    it('is ignored on a step that is not human', () => {
      const { state } = humanSetup()
      state.select('plan')
      state.updateCheckpoint('reject', 'comment', 'required')
      expect(state.selected()?.checkpoint).toBeUndefined()
    })

    it('matches the backend: human steps only, label 1-64 characters, a known comment rule', () => {
      const base: any = {
        workflowType: 'x',
        title: 'X',
        steps: [
          {
            id: 'a',
            name: 'A',
            responsibility: { kind: 'human', name: 'Owner' },
            dependsOn: [],
            checkpoint: { reject: { label: 'x'.repeat(65) } },
          },
        ],
      }
      expect(validateStructure(base)).toContain('label')
      base.steps[0].checkpoint = { reject: { label: 'Request changes', comment: 'mandatory' } }
      expect(validateStructure(base)).toContain('comment')
      base.steps[0].checkpoint = { reject: { label: 'Request changes', comment: 'required' } }
      expect(validateStructure(base)).toBeNull()
      base.steps[0].responsibility = { kind: 'agent', name: 'Dev' }
      expect(validateStructure(base)).toContain('human step')
    })
  })

  it('configures NEEDS_RESEARCH return, rewrites its target on rename and resets it when the target is removed', () => {
    const { state, api } = setup()
    state.definition.set({
      workflowType: 'research',
      title: 'Research',
      version: '1.0.0',
      steps: [
        { id: 'design', name: 'Design', responsibility: { kind: 'agent', name: 'Architect' }, dependsOn: [] },
        { id: 'build', name: 'Build', responsibility: { kind: 'agent', name: 'Dev' }, dependsOn: ['design'] },
      ],
    })
    state.select('build')
    expect(state.canConfigureNeedsResearchReturn()).toBe(true)
    state.updateOutcome('needsResearch', 'return')
    state.updateOutcomeTarget('needsResearch', 'design')
    state.updateNeedsResearchBudget('3')
    expect(state.selected()?.outcomeTransitions?.needsResearch).toEqual({
      action: 'return',
      target: 'design',
      maxCycles: 3,
    })
    // FAIL is left untouched by a NEEDS_RESEARCH edit.
    expect(state.selected()?.outcomeTransitions?.fail).toBeUndefined()
    expect(state.validation()).toBeNull()
    state.select('design')
    state.updateBlock({ id: 'architect' })
    expect(state.definition()?.steps?.[1]?.outcomeTransitions?.needsResearch).toEqual({
      action: 'return',
      target: 'architect',
      maxCycles: 3,
    })
    state.removeBlock()
    expect(state.definition()?.steps?.[0]?.outcomeTransitions?.needsResearch).toEqual({ action: 'block' })
    state.targetVersion.set('1.0.1')
    state.save()
    expect(api.createWorkflowDefinition.mock.calls[0][0].steps[0].outcomeTransitions.needsResearch).toEqual({
      action: 'block',
    })
  })

  it('keeps the shared budget editable per trigger and switches NEEDS_RESEARCH back to block', () => {
    const { state } = setup()
    state.definition.set({
      workflowType: 'research',
      title: 'Research',
      version: '1.0.0',
      steps: [
        { id: 'design', name: 'Design', responsibility: { kind: 'agent', name: 'Architect' }, dependsOn: [] },
        {
          id: 'build',
          name: 'Build',
          responsibility: { kind: 'agent', name: 'Dev' },
          dependsOn: ['design'],
          outcomeTransitions: { fail: { action: 'return', target: 'design', maxCycles: 2 } },
        },
      ],
    })
    state.select('build')
    // No NEEDS_RESEARCH return yet: a budget edit is a no-op and never touches FAIL.
    state.updateNeedsResearchBudget('5')
    expect(state.selected()?.outcomeTransitions).toEqual({
      fail: { action: 'return', target: 'design', maxCycles: 2 },
    })
    state.updateOutcome('needsResearch', 'return')
    state.updateOutcomeTarget('needsResearch', 'design')
    state.updateFailBudget('2')
    expect(state.selected()?.outcomeTransitions).toEqual({
      fail: { action: 'return', target: 'design', maxCycles: 2 },
      needsResearch: { action: 'return', target: 'design', maxCycles: 2 },
    })
    expect(state.validation()).toBeNull()
    state.updateOutcome('needsResearch', 'block')
    expect(state.selected()?.outcomeTransitions?.needsResearch).toEqual({ action: 'block' })
  })

  it('offers NEEDS_RESEARCH return on agent steps only, never on code (including github-pr-checks) or human steps', () => {
    const { state } = setup()
    state.definition.set({
      workflowType: 'ci',
      title: 'CI',
      version: '1.0.0',
      steps: [
        { id: 'design', name: 'Design', responsibility: { kind: 'agent', name: 'Architect' }, dependsOn: [] },
        { id: 'ci', name: 'CI', responsibility: { kind: 'code', name: 'github-pr-checks' }, dependsOn: ['design'] },
        { id: 'po', name: 'PO', responsibility: { kind: 'human', name: 'Product owner' }, dependsOn: ['design'] },
      ],
    })
    state.select('design')
    expect(state.canConfigureNeedsResearchReturn()).toBe(true)
    for (const id of ['ci', 'po']) {
      state.select(id)
      expect(state.canConfigureNeedsResearchReturn()).toBe(false)
      state.updateOutcome('needsResearch', 'return')
      expect(state.selected()?.outcomeTransitions?.needsResearch).toBeUndefined()
    }
    // FAIL return stays available on the CI code step.
    state.select('ci')
    expect(state.canConfigureFailReturn()).toBe(true)
    expect(state.canConfigureNeedsResearchReturn(null)).toBe(false)
  })

  describe('NEEDS_RESEARCH return validation', () => {
    const agent = (
      id: string,
      dependsOn: string[] = [],
      outcomeTransitions?: FullWorkflowStep['outcomeTransitions'],
      responsibility: { kind: string; name: string } = { kind: 'agent', name: 'Dev' }
    ): FullWorkflowStep => ({
      id,
      name: id,
      dependsOn,
      responsibility,
      ...(outcomeTransitions ? { outcomeTransitions } : {}),
    })
    const definition = (steps: FullWorkflowStep[]) => ({ workflowType: 'x', title: 'X', steps })
    const research = (maxCycles?: number, target = 'a') => ({
      needsResearch: { action: 'return' as const, target, ...(maxCycles !== undefined ? { maxCycles } : {}) },
    })

    it('accepts an agent step returning to itself or an ancestor, with and without an explicit budget', () => {
      expect(validateStructure(definition([agent('a'), agent('b', ['a'], research())]))).toBeNull()
      expect(validateStructure(definition([agent('a'), agent('b', ['a'], research(10))]))).toBeNull()
      expect(validateStructure(definition([agent('a', [], research(2, 'a'))]))).toBeNull()
      expect(
        validateStructure(definition([agent('a'), agent('b', ['a']), agent('c', ['b'], research(2, 'a'))]))
      ).toBeNull()
    })

    it('rejects NEEDS_RESEARCH return on code (including github-pr-checks) and human steps', () => {
      for (const responsibility of [
        { kind: 'code', name: 'github-pr-checks' },
        { kind: 'code', name: 'build' },
        { kind: 'human', name: 'Product owner' },
      ]) {
        expect(validateStructure(definition([agent('a'), agent('b', ['a'], research(), responsibility)]))).toContain(
          'b: NEEDS_RESEARCH return requires an agent step.'
        )
      }
      // FAIL return on github-pr-checks stays valid: only NEEDS_RESEARCH is agent-only.
      expect(
        validateStructure(
          definition([
            agent('a'),
            agent(
              'ci',
              ['a'],
              { fail: { action: 'return', target: 'a', maxCycles: 2 } },
              { kind: 'code', name: 'github-pr-checks' }
            ),
          ])
        )
      ).toBeNull()
    })

    it('rejects a missing or non-ancestor target and an invalid budget', () => {
      expect(validateStructure(definition([agent('a'), agent('b', ['a'], research(2, 'missing'))]))).toContain(
        'NEEDS_RESEARCH return must target this step or an ancestor.'
      )
      expect(
        validateStructure(definition([agent('a'), agent('b', ['a'], research(2, 'c')), agent('c', ['b'])]))
      ).toContain('NEEDS_RESEARCH return must target this step or an ancestor.')
      expect(
        validateStructure(definition([agent('a'), agent('b', ['a'], { needsResearch: { action: 'return' } })]))
      ).toContain('NEEDS_RESEARCH return must target this step or an ancestor.')
      for (const maxCycles of [0, 11, 1.5]) {
        expect(validateStructure(definition([agent('a'), agent('b', ['a'], research(maxCycles))]))).toContain(
          'b: correction budget must be an integer from 1 to 10.'
        )
      }
    })

    it('does not validate a NEEDS_RESEARCH block, which needs no target', () => {
      const human = { kind: 'human', name: 'PO' }
      const blocked = agent('b', ['a'], { needsResearch: { action: 'block' } }, human)
      expect(validateStructure(definition([agent('a'), blocked]))).toBeNull()
    })

    it('cannot replay branch initialization or split a conditional-routing region', () => {
      const gitay = agent('a', [], undefined, { kind: 'agent', name: 'Gitay' })
      expect(validateStructure(definition([gitay, agent('b', ['a'], research())]))).toContain(
        'b: NEEDS_RESEARCH return cannot replay branch initialization.'
      )
      const decision = {
        mode: 'multiple' as const,
        routes: [
          { name: 'frontend', target: 'f' },
          { name: 'backend', target: 'k' },
        ],
      }
      const routed = [
        agent('a'),
        { ...agent('d', ['a']), decision },
        agent('f', ['d']),
        agent('k', ['d']),
        { ...agent('j', ['f', 'k']), join: 'd' },
      ]
      // Returning to a branch splits the decision region; returning above the decision replays it whole.
      expect(validateStructure(definition([...routed, agent('z', ['j'], research(2, 'f'))]))).toContain(
        'z: NEEDS_RESEARCH return cannot split a conditional-routing region.'
      )
      expect(validateStructure(definition([...routed, agent('z', ['j'], research(2, 'a'))]))).toBeNull()
    })

    it('shares one replay region between FAIL and NEEDS_RESEARCH returns with the same budget', () => {
      expect(
        validateStructure(
          definition([
            agent('a'),
            agent('b', ['a'], {
              fail: { action: 'return', target: 'a', maxCycles: 2 },
              needsResearch: { action: 'return', target: 'a', maxCycles: 2 },
            }),
          ])
        )
      ).toBeNull()
      // builder / reviewer / ci all returning to the same design step with the same budget.
      expect(
        validateStructure(
          definition([
            agent('a'),
            agent('b', ['a'], research(2)),
            agent('r', ['b'], { fail: { action: 'return', target: 'a', maxCycles: 2 } }),
            agent(
              'ci',
              ['r'],
              { fail: { action: 'return', target: 'a', maxCycles: 2 } },
              { kind: 'code', name: 'github-pr-checks' }
            ),
          ])
        )
      ).toBeNull()
    })

    it('rejects FAIL and NEEDS_RESEARCH returns that share a scope with different budgets, in either order', () => {
      expect(
        validateStructure(
          definition([
            agent('a'),
            agent('b', ['a'], {
              fail: { action: 'return', target: 'a', maxCycles: 2 },
              needsResearch: { action: 'return', target: 'a', maxCycles: 3 },
            }),
          ])
        )
      ).toContain('b: NEEDS_RESEARCH return overlaps an incompatible correction scope.')
      expect(
        validateStructure(
          definition([
            agent('a'),
            agent('b', ['a'], research(3)),
            agent('r', ['b'], { fail: { action: 'return', target: 'a', maxCycles: 2 } }),
          ])
        )
      ).toContain('r: FAIL return overlaps an incompatible correction scope.')
    })
  })

  it('invalidates server adoption metadata when the loaded responsibility changes', () => {
    const { state } = setup()
    state.definition.set({
      steps: [
        {
          id: 'plan',
          name: 'Plan',
          responsibility: { kind: 'agent', name: 'Dev' },
          legacyContract: { adoptable: true, summary: 'Server default', entry: [], mission: 'Plan', exit: [] },
        },
      ],
    })
    state.select('plan')
    expect(legacyAdoption(state.selected()!)).not.toBeNull()
    state.updateBlock({ responsibility: { kind: 'agent', name: 'Other' } })
    expect(legacyAdoption(state.selected()!)).toBeNull()
  })

  it('strips backend metadata on save', () => {
    const { state, api } = setup()
    state.metadata('workflowType', 'legacy')
    state.metadata('title', 'Legacy')
    state.definition.set({
      ...state.definition(),
      steps: [
        {
          id: 'plan',
          name: 'Plan',
          responsibility: { kind: 'agent', name: 'Dev' },
          dependsOn: [],
          legacyContract: {
            adoptable: true,
            summary: 'Server default',
            entry: ['Read'],
            mission: 'Plan',
            exit: ['Report'],
          },
        },
      ],
    })
    state.select('plan')
    state.adopt()
    state.save()
    expect(api.createWorkflowDefinition.mock.calls[0][0].steps[0].legacyContract).toBeUndefined()
  })

  it('starts pristine, tracks version-only edits, and clears dirty on discard', () => {
    const { state } = setup()
    expect(state.creating()).toBe(true)
    expect(state.dirty()).toBe(false)
    state.targetVersion.set('2.0.0')
    expect(state.dirty()).toBe(true)
    state.discard()
    expect(state.targetVersion()).toBe('1.0.0')
    expect(state.dirty()).toBe(false)
  })

  it('composes, connects, selects, renames and removes blocks without dangling edges', () => {
    const { state } = setup()
    state.loadDiscovery()
    state.discoverAgents('ns')
    state.metadata('workflowType', 'analysis')
    state.metadata('title', 'Analysis')
    state.addBlock()
    state.setAgent('Architect')
    state.update('mission', 'Frame request')
    state.addBlock()
    state.setAgent('Dev')
    state.update('mission', 'Analyze')
    state.connect('step-1', true)
    expect(state.selected()?.dependsOn).toEqual(['step-1'])
    expect(layoutDefinition(state.preview()?.steps ?? []).edges).toHaveLength(1)
    state.select('step-1')
    expect(state.draft()?.mission).toBe('Frame request')
    state.updateBlock({ id: 'frame' })
    expect(state.definition()?.steps?.[1]?.dependsOn).toEqual(['frame'])
    expect(state.draft()?.mission).toBe('Frame request')
    state.connect('step-2', true)
    expect(state.validation()).toContain('cycle')
    state.connect('step-2', false)
    expect(state.validation()).toBeNull()
    state.removeBlock()
    expect(state.selectedId()).toBe('step-2')
    expect(state.selected()?.dependsOn).toEqual([])
    expect(state.drafts()['frame']).toBeUndefined()
    state.discard()
    expect(state.definition()?.steps).toEqual([])
    expect(state.dirty()).toBe(false)
  })

  it('saves a human-only workflow with the exact role payload and no discovery or forced contract', () => {
    const { state, api } = setup()
    state.metadata('workflowType', 'approval')
    state.metadata('title', 'Approval')
    state.addBlock('human')
    expect(state.validation()).toContain('human role')
    state.updateBlock({ responsibility: { kind: 'human', name: 'Product owner' } })
    expect(state.validation()).toBeNull()
    expect(state.draft()).toBeNull()
    state.save()
    expect(api.createWorkflowDefinition).toHaveBeenCalledWith({
      schemaVersion: '1',
      workflowType: 'approval',
      title: 'Approval',
      version: '1.0.0',
      steps: [
        { id: 'step-1', name: 'Human step 1', responsibility: { kind: 'human', name: 'Product owner' }, dependsOn: [] },
      ],
    })
    expect(api.getNamespaces).not.toHaveBeenCalled()
    expect(api.getAgents).not.toHaveBeenCalled()
  })

  it('supports mixed steps with multiple optional dependencies, rejects self/unknown links and blocks cyclic saves', () => {
    const { state, api } = setup()
    state.metadata('workflowType', 'mixed')
    state.metadata('title', 'Mixed')
    state.discoverAgents('ns')
    state.addBlock()
    state.setAgent('Dev')
    state.update('mission', 'Analyze')
    state.addBlock('human')
    state.updateBlock({ responsibility: { kind: 'human', name: 'Product owner' } })
    state.addHumanContract()
    state.update('mission', 'Approve scope')
    state.addBlock('human')
    state.updateBlock({ responsibility: { kind: 'human', name: 'Reviewer' } })
    state.connect('step-3', true)
    state.connect('missing', true)
    expect(state.selected()?.dependsOn).toEqual([])
    state.connect('step-1', true)
    state.connect('step-2', true)
    state.connect('step-1', true)
    expect(state.selected()?.dependsOn).toEqual(['step-1', 'step-2'])
    expect(layoutDefinition(state.preview()?.steps ?? []).edges).toHaveLength(2)
    state.select('step-1')
    state.connect('step-3', true)
    expect(state.validation()).toContain('cycle')
    state.save()
    expect(api.createWorkflowDefinition).not.toHaveBeenCalled()
    state.connect('step-3', false)
    state.select('step-2')
    state.updateBlock({ id: 'approval' })
    expect(state.definition()?.steps?.[2].dependsOn).toEqual(['step-1', 'approval'])
    expect(state.draft()?.mission).toBe('Approve scope')
    state.removeBlock()
    expect(state.definition()?.steps?.[1].dependsOn).toEqual(['step-1'])
    state.select('step-3')
    state.connect('step-1', false)
    expect(state.selected()?.dependsOn).toEqual([])
    expect(state.validation()).toBeNull()
    state.save()
    expect(api.createWorkflowDefinition).toHaveBeenCalled()
  })

  it('requires agent and prompt, saves canonical contract arrays and keeps input on server failure', () => {
    const { state, api, response } = setup()
    state.metadata('workflowType', 'analysis')
    state.metadata('title', 'Analysis')
    state.addBlock()
    expect(state.validation()).toContain('select an agent')
    state.discoverAgents('ns')
    state.setAgent('fabricated')
    expect(state.selected()?.responsibility?.name).toBe('')
    state.setAgent('Dev')
    expect(state.validation()).toContain('Prompt')
    state.update('mission', 'Analyze only')
    state.update('entry', ['Read inputs'])
    state.update('exit', ['Deliver findings'])
    state.save()
    expect(api.createWorkflowDefinition).toHaveBeenCalledWith({
      schemaVersion: '1',
      workflowType: 'analysis',
      title: 'Analysis',
      version: '1.0.0',
      steps: [
        {
          id: 'step-1',
          name: 'Agent step 1',
          responsibility: { kind: 'agent', name: 'Dev' },
          dependsOn: [],
          entry: ['Read inputs'],
          mission: 'Analyze only',
          exit: ['Deliver findings'],
        },
      ],
    })
    expect(state.saving()).toBe(true)
    response.error({ message: 'Conflict', details: { path: 'version' } })
    expect(state.error()).toBe('Conflict (version)')
    expect(state.dirty()).toBe(true)
    expect(state.draft()?.mission).toBe('Analyze only')
    expect(state.editing()).toBe(true)
    expect(state.creating()).toBe(true)
  })

  it('resolves a successful new save into a pristine read-only baseline', () => {
    const { state, response } = setup()
    state.metadata('workflowType', 'analysis')
    state.metadata('title', 'Analysis')
    state.discoverAgents('ns')
    state.addBlock()
    state.setAgent('Dev')
    state.update('mission', 'Analyze')
    state.save()
    response.next({ workflowType: 'analysis', version: '1.0.0', definitionHash: 'hash' })
    response.complete()
    expect(state.editing()).toBe(false)
    expect(state.creating()).toBe(false)
    expect(state.dirty()).toBe(false)
    expect(state.definition()?.version).toBe('1.0.0')
    state.addBlock()
    state.updateBlock({ name: 'Forbidden' })
    state.update('mission', 'Forbidden')
    state.removeBlock()
    expect(state.dirty()).toBe(false)
    expect(state.definition()?.steps).toHaveLength(1)
    state.edit()
    state.update('mission', 'Changed')
    state.cancel()
    expect(state.draft()?.mission).toBe('Analyze')
    expect(state.editing()).toBe(false)
    expect(state.dirty()).toBe(false)
  })

  it('checks duplicates, missing references and preserves selection on an invalid rename', () => {
    const { state } = setup()
    state.addBlock()
    state.addBlock()
    state.updateBlock({ id: 'step-1' })
    expect(state.selectedId()).toBe('step-2')
    expect(state.error()).toContain('unique')
    const base = {
      workflowType: 'x',
      title: 'X',
      steps: [{ id: 'a', name: 'A', responsibility: { kind: 'agent', name: 'Dev' }, dependsOn: ['missing'] }],
    }
    expect(validateStructure(base)).toContain('missing predecessor')
    expect(validateStructure({ ...base, steps: [base.steps[0], base.steps[0]] })).toContain('Duplicate')
  })

  it('ignores late agent discovery from a previously selected namespace', () => {
    const { state, api } = setup()
    const old = new Subject<{ name: string }[]>()
    api.getAgents.mockReturnValueOnce(old)
    state.discoverAgents('old')
    state.discoverAgents('ns')
    old.next([{ name: 'Wrong namespace' }])
    expect(state.agents()).toEqual(['Architect', 'Dev'])
  })
})

describe('agent step model override (WZ-36392)', () => {
  function setup() {
    const api = {
      getNamespaces: jest.fn(),
      getAgents: jest.fn().mockReturnValue(of([{ name: 'Dev' }])),
      createWorkflowDefinition: jest.fn(),
    }
    TestBed.configureTestingModule({
      providers: [WorkflowStepEditorState, { provide: FactoryApiService, useValue: api }],
    })
    const state = TestBed.inject(WorkflowStepEditorState)
    state.definition.set({
      workflowType: 'model',
      title: 'Model',
      version: '1.0.0',
      steps: [
        { id: 'a', name: 'A', responsibility: { kind: 'agent', name: 'Dev' }, dependsOn: [] },
        { id: 'h', name: 'H', responsibility: { kind: 'human', name: 'Reviewer' }, dependsOn: [] },
      ],
    })
    state.agents.set(['Dev', 'Architect'])
    state.edit()
    return state
  }

  it('sets a trimmed model on an agent step and removes the key when cleared', () => {
    const state = setup()
    state.select('a')
    state.setModel('  small  ')
    expect(state.selected()?.responsibility).toEqual({ kind: 'agent', name: 'Dev', model: 'small' })
    state.setModel('   ')
    expect(state.selected()?.responsibility).toEqual({ kind: 'agent', name: 'Dev' })
    expect(state.selected()?.responsibility).not.toHaveProperty('model')
  })

  it('ignores a model on a human step', () => {
    const state = setup()
    state.select('h')
    state.setModel('small')
    expect(state.selected()?.responsibility).toEqual({ kind: 'human', name: 'Reviewer' })
  })

  it('keeps the model when the agent of the step changes', () => {
    const state = setup()
    state.select('a')
    state.setModel('small')
    state.setAgent('Architect')
    expect(state.selected()?.responsibility).toEqual({ kind: 'agent', name: 'Architect', model: 'small' })
  })

  it('uses the shared model identifier vectors', () => {
    const definition = (model: string) => ({
      workflowType: 'm',
      title: 'M',
      steps: [{ id: 'a', name: 'A', responsibility: { kind: 'agent', name: 'Dev', model }, dependsOn: [] }],
    })
    for (const valid of ['small', 'claude-sonnet-4-5', 'anthropic.claude-3-5-sonnet-20240620-v1:0']) {
      expect(validateStructure(definition(valid))).toBeNull()
    }
    for (const invalid of ['', '  ', 'has space', 'a://b', 'https://x/m', 'a'.repeat(129), '-lead']) {
      expect(validateStructure(definition(invalid))).toContain('model must be')
    }
  })

  it('validates the model format and refuses a model on a non-agent step', () => {
    const base = {
      workflowType: 'm',
      title: 'M',
      steps: [
        {
          id: 'a',
          name: 'A',
          responsibility: { kind: 'agent', name: 'Dev', model: 'https://example.invalid/m' },
          dependsOn: [],
        },
      ],
    }
    expect(validateStructure(base)).toContain('model must be')
    base.steps[0].responsibility = { kind: 'agent', name: 'Dev', model: 'small' }
    expect(validateStructure(base)).toBeNull()
    base.steps[0].responsibility = { kind: 'human', name: 'R', model: 'small' }
    expect(validateStructure(base)).toContain('only be set on an agent step')
  })
})

describe('agent step delegation opt-in (WZ-36816)', () => {
  function setup() {
    const api = {
      getNamespaces: jest.fn(),
      getAgents: jest.fn().mockReturnValue(of([{ name: 'Dev' }])),
      createWorkflowDefinition: jest.fn(),
    }
    TestBed.configureTestingModule({
      providers: [WorkflowStepEditorState, { provide: FactoryApiService, useValue: api }],
    })
    const state = TestBed.inject(WorkflowStepEditorState)
    state.definition.set({
      workflowType: 'delegation',
      title: 'Delegation',
      version: '1.0.0',
      steps: [
        { id: 'a', name: 'A', responsibility: { kind: 'agent', name: 'Dev' }, dependsOn: [] },
        { id: 'h', name: 'H', responsibility: { kind: 'human', name: 'Reviewer' }, dependsOn: [] },
        { id: 'c', name: 'C', responsibility: { kind: 'code', name: 'build' }, dependsOn: [] },
      ],
    })
    state.agents.set(['Dev', 'Architect'])
    state.edit()
    return state
  }

  it('has no delegation key on a step that never opted in', () => {
    const state = setup()
    state.select('a')
    expect(state.selected()?.responsibility).not.toHaveProperty('delegation')
  })

  it('sets delegation: true and removes the key when turned off (never false)', () => {
    const state = setup()
    state.select('a')
    state.setDelegation(true)
    expect(state.selected()?.responsibility).toEqual({ kind: 'agent', name: 'Dev', delegation: true })
    state.setDelegation(false)
    expect(state.selected()?.responsibility).toEqual({ kind: 'agent', name: 'Dev' })
    expect(state.selected()?.responsibility).not.toHaveProperty('delegation')
  })

  it('turning delegation off on a step that never had it keeps it key-free', () => {
    const state = setup()
    state.select('a')
    state.setDelegation(false)
    expect(state.selected()?.responsibility).toEqual({ kind: 'agent', name: 'Dev' })
    expect(state.selected()?.responsibility).not.toHaveProperty('delegation')
  })

  it('is a no-op on a human or code step', () => {
    const state = setup()
    state.select('h')
    state.setDelegation(true)
    expect(state.selected()?.responsibility).toEqual({ kind: 'human', name: 'Reviewer' })
    state.select('c')
    state.setDelegation(true)
    expect(state.selected()?.responsibility).toEqual({ kind: 'code', name: 'build' })
  })

  it('keeps delegation when the agent or the model changes', () => {
    const state = setup()
    state.select('a')
    state.setDelegation(true)
    state.setAgent('Architect')
    expect(state.selected()?.responsibility).toEqual({ kind: 'agent', name: 'Architect', delegation: true })
    state.setModel('small')
    expect(state.selected()?.responsibility).toEqual({
      kind: 'agent',
      name: 'Architect',
      model: 'small',
      delegation: true,
    })
    state.setModel('')
    expect(state.selected()?.responsibility).toEqual({ kind: 'agent', name: 'Architect', delegation: true })
  })

  it('keeps the model when delegation changes', () => {
    const state = setup()
    state.select('a')
    state.setModel('small')
    state.setDelegation(true)
    expect(state.selected()?.responsibility).toEqual({
      kind: 'agent',
      name: 'Dev',
      model: 'small',
      delegation: true,
    })
    state.setDelegation(false)
    expect(state.selected()?.responsibility).toEqual({ kind: 'agent', name: 'Dev', model: 'small' })
  })

  it('refuses delegation on a non-agent step and a non-boolean value', () => {
    const definition = (responsibility: Record<string, unknown>) => ({
      workflowType: 'd',
      title: 'D',
      steps: [
        {
          id: 'a',
          name: 'A',
          responsibility: responsibility as FullWorkflowStep['responsibility'],
          dependsOn: [],
        },
      ],
    })
    expect(validateStructure(definition({ kind: 'agent', name: 'Dev', delegation: true }))).toBeNull()
    expect(validateStructure(definition({ kind: 'human', name: 'R', delegation: true }))).toBe(
      'a: delegation can only be set on an agent step.'
    )
    expect(validateStructure(definition({ kind: 'code', name: 'build', delegation: true }))).toBe(
      'a: delegation can only be set on an agent step.'
    )
    expect(validateStructure(definition({ kind: 'agent', name: 'Dev', delegation: 'yes' }))).toBe(
      'a: delegation must be true or false.'
    )
    expect(validateStructure(definition({ kind: 'human', name: 'R', delegation: 'yes' }))).toBe(
      'a: delegation must be true or false.'
    )
  })

  it('accepts false and null on every step kind, like the Factory validators', () => {
    const definition = (responsibility: Record<string, unknown>) => ({
      workflowType: 'd',
      title: 'D',
      steps: [
        {
          id: 'a',
          name: 'A',
          responsibility: responsibility as FullWorkflowStep['responsibility'],
          dependsOn: [],
        },
      ],
    })
    for (const delegation of [false, null]) {
      expect(validateStructure(definition({ kind: 'agent', name: 'Dev', delegation }))).toBeNull()
      expect(validateStructure(definition({ kind: 'human', name: 'R', delegation }))).toBeNull()
      expect(validateStructure(definition({ kind: 'code', name: 'build', delegation }))).toBeNull()
    }
  })
})

describe('step instruction editing', () => {
  it('retains ordered multiline action values without flattening them into lines', () => {
    const step = { id: 'x', name: 'X', entry: ['First\ncontinued', 'Second'], mission: 'Do work', exit: [] }
    const draft = explicitContract(step)
    expect(draft?.entry).toEqual(['First\ncontinued', 'Second'])
    draft?.entry.push('Third')
    expect(step.entry).toHaveLength(2)
  })

  it('copies downstream legacy handoff obligations on explicit adoption', () => {
    const draft = legacyAdoption({
      id: 'work',
      name: 'Work',
      responsibility: { kind: 'agent', name: 'Dev' },
      dependsOn: ['plan'],
      legacyContract: {
        adoptable: true,
        summary: 'Backend contract',
        mission: 'Work',
        entry: ['Consume structured dependency inputs'],
        exit: ['Preserve run briefs unchanged; never rewrite or merge independent framings'],
      },
    })
    expect(draft?.entry.join('\n')).toContain('structured dependency inputs')
    expect(draft?.exit.join('\n')).toContain('unchanged')
    expect(draft?.exit.join('\n')).toContain('never rewrite or merge independent framings')
  })

  it('does not invent legacy obligations when backend metadata is absent', () => {
    expect(legacyAdoption({ id: 'x', name: 'Work', responsibility: { kind: 'agent', name: 'Dev' } })).toBeNull()
  })

  it('does not treat partial contracts as explicit or auto-adopt non-agent execution', () => {
    expect(explicitContract({ id: 'x', name: 'X', mission: 'Partial' })).toBeNull()
    expect(legacyAdoption({ id: 'x', name: 'X', responsibility: { kind: 'human' } })).toBeNull()
  })

  it('matches server prose bounds, allows empty action arrays and rejects blank actions', () => {
    expect(validateDraft({ entry: [], mission: 'Work', exit: [] })).toBeNull()
    expect(validateDraft({ entry: [' '], mission: 'Work', exit: [] })).toContain('Pre-actions')
    expect(validateDraft({ entry: [], mission: 'x'.repeat(16001), exit: [] })).toContain('Prompt')
    expect(validateDraft({ entry: [], mission: 'Work', exit: ['x'.repeat(4001)] })).toContain('Post-actions')
    expect(validateDraft({ entry: Array(51).fill('x'), mission: 'Work', exit: [] })).toContain('Pre-actions')
  })
})

describe('workflow definition diagram', () => {
  const returnToDesign = { action: 'return' as const, target: 'design' }
  const steps: FullWorkflowStep[] = [
    {
      id: 'design',
      name: 'Design a detailed solution for this complex workflow and delivery process',
      responsibility: { kind: 'agent', name: 'Architect' },
      status: 'running',
      activation: 'active',
    },
    {
      id: 'build',
      name: 'Build a detailed solution for this complex workflow and delivery process',
      responsibility: { kind: 'agent', name: 'Dev' },
      dependsOn: ['design'],
      status: 'running',
      activation: 'active',
      outcomeTransitions: { fail: returnToDesign, needsResearch: returnToDesign },
    },
    {
      id: 'review',
      name: 'Review a detailed solution for this complex workflow and delivery process',
      responsibility: { kind: 'agent', name: 'Reviewer' },
      dependsOn: ['build'],
      status: 'running',
      activation: 'active',
      outcomeTransitions: { fail: returnToDesign },
    },
    {
      id: 'ci',
      name: 'Check a detailed solution for this complex workflow and delivery process',
      responsibility: { kind: 'code', name: 'github-pr-checks' },
      dependsOn: ['review'],
      status: 'running',
      activation: 'active',
      outcomeTransitions: { fail: returnToDesign },
    },
  ]
  const context = {
    executions: steps.map((step) => ({ executionId: step.id, stepId: step.id, executionNumber: 1, status: 'running' })),
    correction: {
      cycleId: 'cycle',
      cycleNumber: 1,
      maxCycles: 2,
      status: 'running',
      triggeringStepId: 'review',
      returnTargetStepId: 'design',
    },
  }

  it('sizes the canvas to the run-detail cards', () => {
    const layout = layoutDefinition(steps, context)
    expect(layout.cardHeight).toBeGreaterThan(80)
    for (const node of layout.nodes) {
      expect(layout.cardHeight).toBeGreaterThanOrEqual(
        estimateCardHeight(node.step.name, stepCardLines(node.step, context))
      )
      expect(node.y + layout.cardHeight).toBeLessThanOrEqual(layout.height - 24)
    }
    expect(layout.height).toBeGreaterThan(layoutDefinition(steps).height)
  })

  it('anchors return edges on the card bottoms and separates their lanes', () => {
    const layout = layoutDefinition(steps, context)
    const returns = layout.edges.filter((edge) => edge.kind !== 'dependency')
    expect(returns).toHaveLength(4)
    const endpoints: number[] = []
    for (const edge of returns) {
      const source = layout.nodes.find((node) => node.step.id === edge.from)!
      const target = layout.nodes.find((node) => node.step.id === edge.to)!
      const start = edge.path.match(/^M ([\d.]+) ([\d.]+)/)!
      const end = edge.path.match(/ ([\d.]+) ([\d.]+)$/)!
      expect(Number(start[2])).toBe(source.y + layout.cardHeight)
      expect(Number(end[2])).toBe(target.y + layout.cardHeight)
      expect(Number(start[1])).toBeGreaterThanOrEqual(source.x + 12)
      expect(Number(start[1])).toBeLessThanOrEqual(source.x + 204)
      expect(Number(end[1])).toBeGreaterThanOrEqual(target.x + 12)
      expect(Number(end[1])).toBeLessThanOrEqual(target.x + 204)
      endpoints.push(Number(end[1]))
      expect(edge.y).toBeGreaterThan(Math.max(...layout.nodes.map((node) => node.y)) + layout.cardHeight)
      expect(edge.y).toBeLessThan(layout.height)
    }
    expect(new Set(returns.map((edge) => edge.path)).size).toBe(4)
    expect(new Set(endpoints).size).toBe(4)
    for (let i = 0; i < returns.length; i++) {
      for (let j = i + 1; j < returns.length; j++)
        expect(Math.abs(returns[i].y - returns[j].y)).toBeGreaterThanOrEqual(12)
    }
  })

  it('reserves exactly the canvas padding without returns and space for return labels', () => {
    const pair: FullWorkflowStep[] = [
      { id: 'a', name: 'A' },
      { id: 'b', name: 'B', dependsOn: ['a'] },
    ]
    const plain = layoutDefinition(pair)
    expect(plain.height).toBe(Math.max(180, 24 + plain.cardHeight + 24))
    const returned = layoutDefinition([
      pair[0],
      { ...pair[1], outcomeTransitions: { fail: { action: 'return', target: 'a' } } },
    ])
    expect(returned.height).toBeGreaterThanOrEqual(returned.edges.find((edge) => edge.kind === 'fail-return')!.y + 4)
  })

  it('stays deterministic and preserves column and row order with context', () => {
    const layout = layoutDefinition(steps, context)
    expect(layoutDefinition(steps, context)).toEqual(layout)
    expect(layoutDefinition(steps).nodes.map((node) => [node.step.id, node.x])).toEqual(
      layout.nodes.map((node) => [node.step.id, node.x])
    )
    expect(layout.nodes.map((node) => node.y)).toEqual(layoutDefinition(steps).nodes.map((node) => node.y))
  })

  it('keeps the visible card lines in order', () => {
    expect(stepCardLines(steps[1], context)).toEqual([
      'agent · Dev',
      'running · active',
      'FAIL → design · ≤2 cycles',
      'NEEDS_RESEARCH → design · ≤2 cycles',
      'execution 1 · cycle 0 · running',
    ])
    expect(stepCardLines({ id: 'x', name: 'X', responsibility: { kind: 'agent', name: 'Dev' } })).toEqual([
      'agent · Dev',
    ])
  })

  it('adds a FAIL return edge without changing DAG dependency layout', () => {
    const layout = layoutDefinition([
      { id: 'implement', name: 'Implement', dependsOn: [] },
      {
        id: 'review',
        name: 'Review',
        dependsOn: ['implement'],
        outcomeTransitions: { fail: { action: 'return', target: 'implement', maxCycles: 2 } },
      },
    ])
    expect(layout.edges.filter((edge) => edge.kind === 'dependency')).toHaveLength(1)
    expect(layout.edges.find((edge) => edge.kind === 'fail-return')).toMatchObject({
      from: 'review',
      to: 'implement',
      label: 'FAIL → correction (≤2)',
    })
  })

  it('adds a dashed NEEDS_RESEARCH return edge with its budget label, defaulting to 2 cycles', () => {
    const layout = layoutDefinition([
      { id: 'design', name: 'Design', dependsOn: [] },
      {
        id: 'build',
        name: 'Build',
        dependsOn: ['design'],
        outcomeTransitions: { needsResearch: { action: 'return', target: 'design' } },
      },
    ])
    expect(layout.edges.filter((edge) => edge.kind === 'dependency')).toHaveLength(1)
    expect(layout.edges.filter((edge) => edge.kind === 'fail-return')).toHaveLength(0)
    expect(layout.edges.find((edge) => edge.kind === 'research-return')).toMatchObject({
      from: 'build',
      to: 'design',
      label: 'NEEDS_RESEARCH → correction (≤2)',
    })
    const custom = layoutDefinition([
      { id: 'design', name: 'Design', dependsOn: [] },
      {
        id: 'build',
        name: 'Build',
        dependsOn: ['design'],
        outcomeTransitions: { needsResearch: { action: 'return', target: 'design', maxCycles: 4 } },
      },
    ])
    expect(custom.edges.find((edge) => edge.kind === 'research-return')?.label).toBe('NEEDS_RESEARCH → correction (≤4)')
  })

  it('draws no NEEDS_RESEARCH edge for a block or a dangling target', () => {
    const layout = layoutDefinition([
      { id: 'design', name: 'Design', dependsOn: [] },
      {
        id: 'build',
        name: 'Build',
        dependsOn: ['design'],
        outcomeTransitions: { needsResearch: { action: 'block' } },
      },
      {
        id: 'review',
        name: 'Review',
        dependsOn: ['build'],
        outcomeTransitions: { needsResearch: { action: 'return', target: 'missing' } },
      },
    ])
    expect(layout.edges.some((edge) => edge.kind === 'research-return')).toBe(false)
  })

  it('keeps FAIL and NEEDS_RESEARCH return edges to the same target on distinct curves and labels', () => {
    const layout = layoutDefinition([
      { id: 'design', name: 'Design', dependsOn: [] },
      {
        id: 'build',
        name: 'Build',
        dependsOn: ['design'],
        outcomeTransitions: {
          fail: { action: 'return', target: 'design', maxCycles: 2 },
          needsResearch: { action: 'return', target: 'design', maxCycles: 2 },
        },
      },
    ])
    const fail = layout.edges.find((edge) => edge.kind === 'fail-return')
    const research = layout.edges.find((edge) => edge.kind === 'research-return')
    expect(fail).toBeDefined()
    expect(research).toBeDefined()
    expect(fail?.path).not.toBe(research?.path)
    expect(fail?.y).not.toBe(research?.y)
    expect(fail?.label).toBe('FAIL → correction (≤2)')
    expect(research?.label).toBe('NEEDS_RESEARCH → correction (≤2)')
  })

  it('represents branching and merging dependencies even when steps are not topologically ordered', () => {
    const steps = [
      { id: 'end', name: 'End', dependsOn: ['left', 'right'] },
      { id: 'left', name: 'Left', dependsOn: ['start'] },
      { id: 'start', name: 'Start', dependsOn: [] },
      { id: 'right', name: 'Right', dependsOn: ['start'] },
    ]
    const layout = layoutDefinition(steps)
    expect(layout.edges.map((edge) => `${edge.from}:${edge.to}`)).toEqual([
      'left:end',
      'right:end',
      'start:left',
      'start:right',
    ])
    const nodes = new Map(layout.nodes.map((node) => [node.step.id, node]))
    expect(nodes.get('end')?.x).toBeGreaterThan(nodes.get('left')?.x ?? 0)
    expect(nodes.get('left')?.x).toBe(nodes.get('right')?.x)
    expect(nodes.get('left')?.y).not.toBe(nodes.get('right')?.y)
    expect(steps[0].dependsOn).toEqual(['left', 'right'])
  })
})
