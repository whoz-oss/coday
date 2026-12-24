import { signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { ActivatedRoute, Router, provideRouter, withComponentInputBinding } from '@angular/router'
import { RouterTestingHarness } from '@angular/router/testing'
import { routes } from '../../app.routes'
import { MatDialog } from '@angular/material/dialog'
import { dsDialogSize } from '@whoz-oss/design-system'
import { BehaviorSubject, of } from 'rxjs'
import { FactoryStore } from '../../core/factory.store'
import { AgentQuestion, FactoryRun, SessionDetail } from '../../core/models'
import { ShellState } from '../../core/shell-state'
import { SessionPageComponent } from './session-page.component'
import { SessionPageState } from './session-page.state'

/**
 * Focused unit tests for `currentNamespaceId()` — the namespace resolution
 * used to build AgentOS deep-link URLs in the session detail panel.
 *
 * The fix (2025): `run.namespaceId` is now the primary source. The previous
 * implementation only looked at `agentQuestions[].case.namespaceId` and
 * `agentQuestionsError.namespaceId`, causing the Case link to open AgentOS
 * without a namespace (wrong context) whenever no agent questions were active.
 */
describe('SessionPageComponent — currentNamespaceId()', () => {
  /** Minimal FactoryRun for tests that need a run with a known namespace. */
  const runWithNs = (namespaceId: string): FactoryRun =>
    ({
      id: 'wf-1',
      governed: true,
      namespaceId,
      title: 'Test run',
      project: namespaceId,
      status: 'working',
      costUsd: 0,
      durationSec: 0,
      tokens: 0,
      phases: [],
    }) as FactoryRun

  /** Minimal SessionDetail for tests that need session-level data. */
  const sessionBase = (): SessionDetail =>
    ({
      id: 'wf-1',
      sandbox: 'test',
      goal: 'Test',
      status: 'running',
      executionState: 'running',
      activelyRunning: true,
      startedAt: new Date().toISOString(),
      workflow: 'test',
      costUsd: 0,
      durationSec: 0,
      tokens: 0,
      tokensRead: 0,
      tokensWritten: 0,
      steps: [],
      lanes: [],
      nowSec: 0,
      events: [],
      phase: {
        name: 'test',
        status: 'running',
        stepStatus: 'running',
        durationSec: 0,
        owner: 'agent',
        kind: 'agent',
        attempt: '1/1',
        sections: [],
      },
    }) as SessionDetail

  function makeStore(
    runs: FactoryRun[] = [],
    session?: SessionDetail
  ): {
    session: jest.Mock
    runs: ReturnType<typeof signal<FactoryRun[]>>
    namespaces: ReturnType<typeof signal<Map<string, string>>>
    answeringQuestionId: ReturnType<typeof signal<string | null>>
    questionFeedback: ReturnType<typeof signal<null>>
    replyingInteractionId: ReturnType<typeof signal<null>>
    replyFeedback: ReturnType<typeof signal<null>>
    selectSession: jest.Mock
    clearSessionSelection: jest.Mock
  } {
    return {
      session: jest.fn().mockReturnValue(session),
      runs: signal(runs),
      namespaces: signal(new Map()),
      answeringQuestionId: signal(null),
      questionFeedback: signal(null),
      replyingInteractionId: signal(null),
      replyFeedback: signal(null),
      selectSession: jest.fn(),
      clearSessionSelection: jest.fn(),
    }
  }

  function makeComponent(runId: string, runs: FactoryRun[], session?: SessionDetail): SessionPageComponent {
    const store = makeStore(runs, session)
    TestBed.configureTestingModule({
      providers: [
        provideRouter([]),
        SessionPageState,
        { provide: FactoryStore, useValue: store },
        {
          provide: ActivatedRoute,
          useValue: {
            paramMap: of(new Map([['runId', runId]])),
            queryParamMap: of(new Map<string, string>()),
          },
        },
        {
          provide: ShellState,
          useValue: { crumbs: signal([]) },
        },
      ],
    })
    const component = TestBed.runInInjectionContext(() => new SessionPageComponent())
    return component
  }

  afterEach(() => TestBed.resetTestingModule())

  it('navigates to the new run after relaunch succeeds', () => {
    const component = makeComponent('wf-1', [runWithNs('ns-1')], sessionBase())
    const dialog = TestBed.inject(MatDialog)
    const router = TestBed.inject(Router)
    const open = jest
      .spyOn(dialog, 'open')
      .mockReturnValue({ afterClosed: () => of({ workflowId: 'new', namespaceId: 'ns-1' }) } as never)
    const navigate = jest.spyOn(router, 'navigate').mockResolvedValue(true)
    component['openRelaunch'](runWithNs('ns-1'))
    expect(open).toHaveBeenCalledWith(expect.anything(), {
      ...dsDialogSize('md'),
      data: { workflowId: 'wf-1', namespaceId: 'ns-1' },
    })
    expect(navigate).toHaveBeenCalledWith(['/sessions', 'new'], { queryParams: { namespaceId: 'ns-1' } })
  })

  it.each([
    ['declarative', { governed: false }],
    ['fragment', { governed: true, parentRunId: 'parent' }],
  ])('hides relaunch on a %s run', (_label, overrides) => {
    const run = { ...runWithNs('ns-1'), ...overrides }
    const store = {
      ...makeStore([run], sessionBase()),
      parentRunFor: jest.fn().mockReturnValue(undefined),
      renameFeedback: signal(null),
      renamingRunId: signal(null),
      stopFeedback: signal(null),
      resumingResearchStepId: signal(null),
      researchResumptionFeedback: signal(null),
      retryingStepId: signal(null),
      retryFeedback: signal(null),
      decidingCorrectionInteractionId: signal(null),
      correctionDecisionFeedback: signal(null),
      continuingAgentStepIds: signal(new Set<string>()),
      continueAgentFeedback: signal(null),
    }
    TestBed.configureTestingModule({
      imports: [SessionPageComponent],
      providers: [
        provideRouter([]),
        { provide: FactoryStore, useValue: store },
        {
          provide: ActivatedRoute,
          useValue: { paramMap: of(new Map([['runId', 'wf-1']])), queryParamMap: of(new Map()) },
        },
      ],
    })
    const fixture = TestBed.createComponent(SessionPageComponent)
    fixture.detectChanges()
    expect((fixture.nativeElement as HTMLElement).querySelector('[data-session-relaunch]')).toBeNull()
  })

  it.each([
    ['enabled', 'case-ctl', '.title-row a[href*="case-ctl"]'],
    ['disabled', undefined, '.title-row button[disabled]'],
  ])('renders the forum icon and label on the %s Conversation control', (_label, controllerCaseId, selector) => {
    const session = { ...sessionBase(), controllerCaseId }
    const store = {
      ...makeStore([runWithNs('ns-1')], session),
      parentRunFor: jest.fn().mockReturnValue(undefined),
      renameFeedback: signal(null),
      renamingRunId: signal(null),
      stopFeedback: signal(null),
      resumingResearchStepId: signal(null),
      researchResumptionFeedback: signal(null),
      retryingStepId: signal(null),
      retryFeedback: signal(null),
      decidingCorrectionInteractionId: signal(null),
      correctionDecisionFeedback: signal(null),
      continuingAgentStepIds: signal(new Set<string>()),
      continueAgentFeedback: signal(null),
    }
    TestBed.configureTestingModule({
      imports: [SessionPageComponent],
      providers: [
        provideRouter([]),
        { provide: FactoryStore, useValue: store },
        {
          provide: ActivatedRoute,
          useValue: { paramMap: of(new Map([['runId', 'wf-1']])), queryParamMap: of(new Map()) },
        },
      ],
    })
    const fixture = TestBed.createComponent(SessionPageComponent)
    fixture.detectChanges()
    const control = (fixture.nativeElement as HTMLElement).querySelector(selector)
    expect(control).not.toBeNull()
    expect(control?.classList.contains('ds-button--secondary')).toBe(true)
    expect(control?.querySelector('mat-icon')?.textContent?.trim()).toBe('forum')
    expect(control?.querySelector('mat-icon')?.getAttribute('aria-hidden')).toBe('true')
    expect(control?.querySelector('.label')?.textContent?.trim()).toBe('Conversation')
  })

  it.each([[[]], [['case-1', 'case-2']]])(
    'renders the wait visibility note only for unreadable cases (%j)',
    (caseIds) => {
      const session = { ...sessionBase(), humanWaitsUnreadableCaseIds: caseIds }
      const store = {
        ...makeStore([runWithNs('ns-1')], session),
        parentRunFor: jest.fn().mockReturnValue(undefined),
        renameFeedback: signal(null),
        renamingRunId: signal(null),
        stopFeedback: signal(null),
        resumingResearchStepId: signal(null),
        researchResumptionFeedback: signal(null),
        retryingStepId: signal(null),
        retryFeedback: signal(null),
        decidingCorrectionInteractionId: signal(null),
        correctionDecisionFeedback: signal(null),
        continuingAgentStepIds: signal(new Set<string>()),
        continueAgentFeedback: signal(null),
      }
      TestBed.configureTestingModule({
        imports: [SessionPageComponent],
        providers: [
          provideRouter([]),
          { provide: FactoryStore, useValue: store },
          {
            provide: ActivatedRoute,
            useValue: { paramMap: of(new Map([['runId', 'wf-1']])), queryParamMap: of(new Map()) },
          },
        ],
      })
      const fixture = TestBed.createComponent(SessionPageComponent)
      fixture.detectChanges()
      const note = (fixture.nativeElement as HTMLElement).querySelector('[data-human-waits-incomplete]')
      if (caseIds.length > 0) expect(note?.textContent).toContain(`cannot read ${caseIds.length} case(s)`)
      else expect(note).toBeNull()
    }
  )

  it('renders the routing and correction panels with the padded panel layout', () => {
    const session = sessionBase()
    session.routingSteps = [
      { id: 'design', name: 'Design' },
      {
        id: 'build',
        name: 'Build',
        dependsOn: ['design'],
        outcomeTransitions: { fail: { action: 'return', target: 'design' } },
      },
    ]
    session.correction = {
      cycleId: 'c',
      cycleNumber: 1,
      maxCycles: 2,
      status: 'running',
      triggeringStepId: 'build',
      returnTargetStepId: 'design',
    }
    const store = {
      ...makeStore([runWithNs('ns-1')], session),
      parentRunFor: jest.fn().mockReturnValue(undefined),
      renameFeedback: signal(null),
      renamingRunId: signal(null),
      stopFeedback: signal(null),
      resumingResearchStepId: signal(null),
      researchResumptionFeedback: signal(null),
      retryingStepId: signal(null),
      retryFeedback: signal(null),
      decidingCorrectionInteractionId: signal(null),
      correctionDecisionFeedback: signal(null),
      continuingAgentStepIds: signal(new Set<string>()),
      continueAgentFeedback: signal(null),
    }
    TestBed.configureTestingModule({
      imports: [SessionPageComponent],
      providers: [
        provideRouter([]),
        { provide: FactoryStore, useValue: store },
        {
          provide: ActivatedRoute,
          useValue: { paramMap: of(new Map([['runId', 'wf-1']])), queryParamMap: of(new Map()) },
        },
      ],
    })
    const fixture = TestBed.createComponent(SessionPageComponent)
    fixture.detectChanges()
    const host = fixture.nativeElement as HTMLElement
    const routing = host.querySelector('section[aria-label="Conditional routing state"]')!
    const correction = host.querySelector('section[aria-label="Correction cycle"]')!
    for (const panel of [routing, correction]) {
      expect(panel.classList.contains('ds-surface')).toBe(true)
      expect(panel.classList.contains('flow-panel')).toBe(true)
    }
    expect(routing.querySelector('p')?.classList.contains('sf-muted')).toBe(true)
    expect(routing.querySelectorAll('sf-workflow-definition-diagram [data-step-node]')).toHaveLength(2)
  })

  it('words a correction triggered by a human gate as a send-back with its round, and keeps the legacy wording otherwise', () => {
    function renderCorrection(triggeringKind: 'human' | 'agent'): HTMLElement {
      TestBed.resetTestingModule()
      const session = sessionBase()
      session.routingSteps = [
        { id: 'plan', name: 'Plan', responsibility: { kind: 'agent', name: 'Architect' } },
        {
          id: 'review',
          name: 'Review',
          dependsOn: ['plan'],
          responsibility: { kind: triggeringKind, name: 'Owner' },
          outcomeTransitions: { fail: { action: 'return', target: 'plan' } },
        },
      ]
      session.correction = {
        cycleId: 'c',
        cycleNumber: 1,
        maxCycles: 2,
        status: 'active',
        triggeringStepId: 'review',
        returnTargetStepId: 'plan',
      }
      const store = {
        ...makeStore([runWithNs('ns-1')], session),
        parentRunFor: jest.fn().mockReturnValue(undefined),
        renameFeedback: signal(null),
        renamingRunId: signal(null),
        stopFeedback: signal(null),
        resumingResearchStepId: signal(null),
        researchResumptionFeedback: signal(null),
        retryingStepId: signal(null),
        retryFeedback: signal(null),
        decidingCorrectionInteractionId: signal(null),
        correctionDecisionFeedback: signal(null),
        continuingAgentStepIds: signal(new Set<string>()),
        continueAgentFeedback: signal(null),
      }
      TestBed.configureTestingModule({
        imports: [SessionPageComponent],
        providers: [
          provideRouter([]),
          { provide: FactoryStore, useValue: store },
          {
            provide: ActivatedRoute,
            useValue: { paramMap: of(new Map([['runId', 'wf-1']])), queryParamMap: of(new Map()) },
          },
        ],
      })
      const fixture = TestBed.createComponent(SessionPageComponent)
      fixture.detectChanges()
      return (fixture.nativeElement as HTMLElement).querySelector('section[aria-label="Correction cycle"]')!
        .parentElement as HTMLElement
    }

    const human = renderCorrection('human').querySelector('section[aria-label="Correction cycle"]')!
    expect(human.querySelector('h2')?.textContent).toContain('Sent back to plan (round 1/2)')
    expect(human.textContent).toContain('Reject from')

    const agent = renderCorrection('agent').querySelector('section[aria-label="Correction cycle"]')!
    expect(agent.querySelector('h2')?.textContent).toContain('Correction cycle 1 of 2')
    expect(agent.textContent).toContain('FAIL/NEEDS_RESEARCH from')
  })

  it('returns run.namespaceId when the run is loaded — primary source', () => {
    const run = runWithNs('ns-uuid-abc')
    const component = makeComponent('wf-1', [run], sessionBase())

    expect(component['currentNamespaceId']()).toBe('ns-uuid-abc')
  })

  it('returns empty string when neither run nor session provides a namespace', () => {
    const component = makeComponent('wf-1', [], undefined)

    expect(component['currentNamespaceId']()).toBe('')
  })

  it('falls back to agentQuestions[].case.namespaceId when run has no namespace', () => {
    const session = sessionBase()
    const question: AgentQuestion = {
      questionEventId: 'q-1',
      caseId: 'case-1',
      attemptId: 'a-1',
      stepId: 'build',
      question: 'Choose',
      questionType: 'SINGLE_CHOICE',
      options: ['A'],
      answered: false,
      case: { id: 'case-1', namespaceId: 'ns-from-question', workflowId: 'wf-1', stepId: 'build' },
    }
    session.agentQuestions = [question]
    // Run without namespaceId (orphan run)
    const runWithoutNs = { ...runWithNs(''), namespaceId: undefined } as FactoryRun
    const component = makeComponent('wf-1', [runWithoutNs], session)

    expect(component['currentNamespaceId']()).toBe('ns-from-question')
  })

  it('falls back to agentQuestionsError.namespaceId when run has no namespace and no questions', () => {
    const session = sessionBase()
    session.agentQuestionsError = {
      code: 'AGENT_QUESTIONS_UNAVAILABLE',
      message: 'unavailable',
      namespaceId: 'ns-from-error',
    }
    const runWithoutNs = { ...runWithNs(''), namespaceId: undefined } as FactoryRun
    const component = makeComponent('wf-1', [runWithoutNs], session)

    expect(component['currentNamespaceId']()).toBe('ns-from-error')
  })

  it('prefers run.namespaceId over agentQuestions namespace when both are present', () => {
    const run = runWithNs('ns-from-run')
    const session = sessionBase()
    const question: AgentQuestion = {
      questionEventId: 'q-1',
      caseId: 'case-1',
      attemptId: 'a-1',
      stepId: 'build',
      question: 'Choose',
      questionType: 'FREE_TEXT',
      answered: false,
      case: { id: 'case-1', namespaceId: 'ns-from-question', workflowId: 'wf-1', stepId: 'build' },
    }
    session.agentQuestions = [question]
    const component = makeComponent('wf-1', [run], session)

    // run.namespaceId must win — it is the canonical source
    expect(component['currentNamespaceId']()).toBe('ns-from-run')
  })

  it('builds a caseLink with the correct namespace from run.namespaceId', () => {
    const run = runWithNs('ns-real-uuid')
    const component = makeComponent('wf-1', [run], sessionBase())

    const link = component['caseLink']('case-xyz')
    expect(link).toBe('/agentos/home?ns=ns-real-uuid&case=case-xyz')
  })

  it('builds a caseLink without ns param when namespace is unknown', () => {
    const runWithoutNs = { ...runWithNs(''), namespaceId: undefined } as FactoryRun
    const component = makeComponent('wf-1', [runWithoutNs], sessionBase())

    const link = component['caseLink']('case-xyz')
    expect(link).toBe('/agentos/home?case=case-xyz')
  })

  it('keeps a deep link scoped with real router input binding', async () => {
    const store = { ...makeStore([runWithNs('ns-b')]), selectedNamespaceId: signal(null) }
    TestBed.configureTestingModule({
      providers: [provideRouter(routes, withComponentInputBinding()), { provide: FactoryStore, useValue: store }],
    })
    const harness = await RouterTestingHarness.create()
    await harness.navigateByUrl('/sessions/wf-1?namespaceId=ns-b', SessionPageComponent)
    expect(store.selectSession.mock.calls).toEqual([['wf-1', 'ns-b']])
    expect(store.clearSessionSelection).not.toHaveBeenCalled()
    expect(TestBed.inject(ShellState).crumbs()[1]).toMatchObject({
      link: '/workstreams',
      queryParams: { namespaceId: 'ns-b' },
    })
  })

  it('switches scoped store selection from route A to B and clears on destroy', () => {
    const routeIds = new BehaviorSubject(new Map([['runId', 'wf-a']]))
    const routeQuery = new BehaviorSubject(new Map([['namespaceId', 'ns-a']]))
    const store = makeStore([], undefined)
    TestBed.configureTestingModule({
      providers: [
        provideRouter([]),
        { provide: FactoryStore, useValue: store },
        {
          provide: ActivatedRoute,
          useValue: { paramMap: routeIds.asObservable(), queryParamMap: routeQuery.asObservable() },
        },
        { provide: ShellState, useValue: { crumbs: signal([]) } },
      ],
    })
    const fixture = TestBed.createComponent(SessionPageComponent)
    fixture.componentRef.setInput('runId', '')
    fixture.detectChanges()
    expect(store.selectSession).toHaveBeenLastCalledWith('wf-a', 'ns-a')

    routeIds.next(new Map([['runId', 'wf-b']]))
    routeQuery.next(new Map([['namespaceId', 'ns-b']]))
    fixture.detectChanges()
    expect(store.selectSession).toHaveBeenLastCalledWith('wf-b', 'ns-b')

    fixture.destroy()
    expect(store.clearSessionSelection).toHaveBeenCalledWith('wf-b')
  })
})

describe('SessionPageComponent — rename', () => {
  function makeRenameComponent(namespaceId = 'ns-1'): {
    component: SessionPageComponent
    store: {
      renameRun: jest.Mock
      renamingRunId: ReturnType<typeof signal<string | null>>
      renameFeedback: ReturnType<typeof signal<{ workflowId: string; message: string } | null>>
    }
  } {
    const run = { id: 'wf-1', namespaceId, title: 'Old name', status: 'working' } as FactoryRun
    const store = {
      session: jest.fn().mockReturnValue(undefined),
      runs: signal([run]),
      namespaces: signal(new Map()),
      answeringQuestionId: signal(null),
      questionFeedback: signal(null),
      replyingInteractionId: signal(null),
      replyFeedback: signal(null),
      selectSession: jest.fn(),
      clearSessionSelection: jest.fn(),
      renameRun: jest.fn(),
      renamingRunId: signal<string | null>(null),
      renameFeedback: signal<{ workflowId: string; message: string } | null>(null),
    }
    TestBed.configureTestingModule({
      providers: [
        provideRouter([]),
        SessionPageState,
        { provide: FactoryStore, useValue: store },
        {
          provide: ActivatedRoute,
          useValue: { paramMap: of(new Map([['runId', 'wf-1']])), queryParamMap: of(new Map<string, string>()) },
        },
        { provide: ShellState, useValue: { crumbs: signal([]) } },
      ],
    })
    return { component: TestBed.runInInjectionContext(() => new SessionPageComponent()), store }
  }

  afterEach(() => TestBed.resetTestingModule())

  it('opens the edit mode on the current title and cancels without saving', () => {
    const { component, store } = makeRenameComponent()
    component['startRename']('Old name')
    expect(component['renaming']()).toBe(true)
    expect(component['renameDraft']()).toBe('Old name')

    component['cancelRename']()
    expect(component['renaming']()).toBe(false)
    expect(store.renameRun).not.toHaveBeenCalled()
  })

  it('saves the trimmed name for the run and its namespace', () => {
    const { component, store } = makeRenameComponent('ns-9')
    component['startRename']('Old name')
    component['renameDraft'].set('  New name  ')
    component['saveRename']('Old name')
    expect(store.renameRun).toHaveBeenCalledWith('wf-1', 'New name', 'ns-9')
  })

  it('sends nothing for a blank or unchanged name, or while a rename is in flight', () => {
    const { component, store } = makeRenameComponent()
    component['startRename']('Old name')
    component['saveRename']('Old name')
    component['renameDraft'].set('   ')
    component['saveRename']('Old name')
    component['renameDraft'].set('Other')
    store.renamingRunId.set('wf-1')
    component['saveRename']('Old name')
    expect(store.renameRun).not.toHaveBeenCalled()
  })

  it('shows only the failure of the run it displays', () => {
    const { component, store } = makeRenameComponent()
    store.renameFeedback.set({ workflowId: 'other', message: 'not mine' })
    expect(component['renameError']()).toBeNull()
    store.renameFeedback.set({ workflowId: 'wf-1', message: 'The run was removed.' })
    expect(component['renameError']()).toBe('The run was removed.')
  })
})
