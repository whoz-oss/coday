import { provideHttpClient } from '@angular/common/http'
import { provideHttpClientTesting } from '@angular/common/http/testing'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { provideRouter } from '@angular/router'
import { AgentQuestion, AllowedAction, HumanInteraction, WorkflowBlocker } from '../../../core/models'
import {
  ActionBarComponent,
  CancelIntent,
  ContinueAgentIntent,
  ReplyIntent,
  ResearchResumptionIntent,
  RetryIntent,
} from './action-bar.component'

const interaction: HumanInteraction = {
  interactionId: 'i-1',
  stepId: 'build',
  interactionType: 'approval',
  status: 'waiting',
  prompt: 'Approve the deploy?',
  actions: [
    { id: 'approve', label: 'Approve' },
    { id: 'reject', label: 'Reject' },
  ],
}

describe('ActionBarComponent', () => {
  let fixture: ComponentFixture<ActionBarComponent>

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [ActionBarComponent],
      providers: [provideHttpClient(), provideHttpClientTesting(), provideRouter([])],
    }).compileComponents()
    fixture = TestBed.createComponent(ActionBarComponent)
  })

  function render(
    allowedActions: AllowedAction[] = [],
    blockers: WorkflowBlocker[] = [],
    interactions: HumanInteraction[] = []
  ): HTMLElement {
    fixture.componentRef.setInput('allowedActions', allowedActions)
    fixture.componentRef.setInput('blockers', blockers)
    fixture.componentRef.setInput('interactions', interactions)
    fixture.detectChanges()
    return fixture.nativeElement as HTMLElement
  }

  function buttons(host: HTMLElement): HTMLButtonElement[] {
    return Array.from(host.querySelectorAll('.action-row button'))
  }

  it('renders no action button when nothing is authorized', () => {
    const host = render([])
    expect(host.querySelector('.actions')).toBeNull()
    expect(host.querySelector('.blockers')).toBeNull()
    expect(buttons(host)).toHaveLength(0)
  })

  describe('correction decision', () => {
    const actions: AllowedAction[] = [
      {
        type: 'continue_correction',
        interactionId: 'i',
        stepId: 'review',
        expectedRevision: 7,
        label: 'Continue (+1 cycle)',
      },
      { type: 'stop_correction', interactionId: 'i', stepId: 'review', expectedRevision: 7, label: 'Stop run' },
    ]

    function typeGuidance(host: HTMLElement, value: string): void {
      const textarea = host.querySelector('.correction-decision textarea') as HTMLTextAreaElement
      textarea.value = value
      textarea.dispatchEvent(new Event('input'))
      fixture.detectChanges()
    }

    it('renders only authorized buttons and sends guidance only on continue', () => {
      const emitted: unknown[] = []
      fixture.componentInstance.correctionDecisionRequested.subscribe((value) => emitted.push(value))
      const host = render(actions)
      typeGuidance(host, '  focus on X  ')
      const choices = host.querySelectorAll<HTMLButtonElement>('.correction-decision button')
      expect(choices).toHaveLength(2)
      choices[0]!.click()
      choices[1]!.click()
      expect(emitted).toEqual([
        {
          interactionId: 'i',
          stepId: 'review',
          expectedRevision: 7,
          decision: 'continue_correction',
          guidance: 'focus on X',
        },
        { interactionId: 'i', stepId: 'review', expectedRevision: 7, decision: 'stop_correction' },
      ])
    })

    it('reads the guidance through the typed handler and shows its character counter', () => {
      const host = render(actions)
      expect(host.querySelector('.correction-decision .context-help')?.textContent).toContain('0 / 4000 characters')
      typeGuidance(host, 'abcde')
      expect(host.querySelector('.correction-decision .context-help')?.textContent).toContain('5 / 4000 characters')
      const textarea = host.querySelector('.correction-decision textarea') as HTMLTextAreaElement
      expect(textarea.maxLength).toBe(4000)
      expect(host.querySelector('.correction-decision .context-label')?.textContent).toContain(
        'Guidance for the next cycle'
      )
    })

    it('shows the decision feedback of the triggering step only', () => {
      fixture.componentRef.setInput('correctionDecisionFeedback', {
        stepId: 'review',
        kind: 'error',
        message: 'Guidance must not exceed 4000 characters.',
      })
      const host = render(actions)
      expect(host.querySelector('.correction-decision [role="alert"]')?.textContent).toContain(
        'Guidance must not exceed 4000 characters.'
      )
      fixture.componentRef.setInput('correctionDecisionFeedback', { stepId: 'other', kind: 'error', message: 'nope' })
      fixture.detectChanges()
      expect(host.querySelector('.correction-decision [role="alert"]')).toBeNull()
    })

    it('renders Continue, Recheck CI and Stop run in order and emits recheck_ci without guidance', () => {
      const emitted: unknown[] = []
      fixture.componentInstance.correctionDecisionRequested.subscribe((value) => emitted.push(value))
      const withRecheck: AllowedAction[] = [
        ...actions,
        { type: 'recheck_ci', interactionId: 'i', stepId: 'ci', expectedRevision: 7, label: 'Recheck CI' },
      ]
      const host = render(withRecheck)
      typeGuidance(host, 'ignored on recheck')
      const choices = Array.from(host.querySelectorAll<HTMLButtonElement>('.correction-decision button'))
      expect(choices.map((button) => button.textContent?.trim())).toEqual([
        'Continue (+1 cycle)',
        'Recheck CI',
        'Stop run',
      ])
      expect(choices[1]?.classList.contains('ds-button--secondary')).toBe(true)
      choices[1]!.click()
      expect(emitted).toEqual([{ interactionId: 'i', stepId: 'ci', expectedRevision: 7, decision: 'recheck_ci' }])
    })

    it('never creates a card from a blocker alone and disables actions while in flight', () => {
      expect(
        render(
          [],
          [
            {
              code: 'WAITING_HUMAN_INTERACTION',
              stepId: 'review',
              label: 'Budget exhausted',
              details: 'CORRECTION_EXHAUSTED',
            },
          ]
        ).querySelector('.correction-decision')
      ).toBeNull()
      fixture.componentRef.setInput('decidingCorrectionInteractionId', 'i')
      const host = render(actions)
      expect(
        Array.from(host.querySelectorAll<HTMLButtonElement>('.correction-decision button')).every(
          (button) => button.disabled
        )
      ).toBe(true)
    })
  })

  describe('agent continuation', () => {
    const limitBlocker: WorkflowBlocker = {
      code: 'WAITING_HUMAN_INTERACTION',
      stepId: 'build',
      label: "Agent 'Builder' reached its tool-call limit (50 iterations) on step 'build'. Continue execution.",
      details: 'MAX_ITERATIONS_REACHED',
    }
    const continueAction: AllowedAction = {
      type: 'continue_agent',
      stepId: 'build',
      attemptId: 'a-1',
      caseId: 'case-1',
      pauseEventId: 'pause-1',
      expectedRevision: 7,
      label: "Continue agent 'Builder'",
    }

    function card(host: HTMLElement): HTMLElement | null {
      return host.querySelector('.continue-agent')
    }

    it('renders the continue card only when the continue_agent action is present', () => {
      const host = render([continueAction], [limitBlocker])

      expect(card(host)).not.toBeNull()
      expect(card(host)?.textContent).toContain("Continue agent 'Builder'")
      expect(buttons(host)[0]?.textContent?.trim()).toBe('Continue')
    })

    it('renders nothing from a blocker alone, whatever its kind', () => {
      const confirmation: WorkflowBlocker = {
        code: 'WAITING_HUMAN_INTERACTION',
        stepId: 'build',
        label: "Agent 'Builder' is waiting for confirmation to run tool 'rm' on step 'build'.",
        details: 'TOOL_CONFIRMATION_PENDING',
      }
      const host = render([], [confirmation, limitBlocker])

      expect(card(host)).toBeNull()
      expect(host.querySelector('.actions')).toBeNull()
      expect(buttons(host)).toHaveLength(0)
      // The blockers stay descriptive: the operator still sees why the agent paused.
      expect(host.querySelector('.blockers')?.textContent).toContain('waiting for confirmation')
    })

    it('takes the explanation from the MAX_ITERATIONS_REACHED blocker of the same step', () => {
      const otherStep: WorkflowBlocker = { ...limitBlocker, stepId: 'deploy', label: 'Deploy agent hit its limit.' }
      const confirmation: WorkflowBlocker = {
        ...limitBlocker,
        label: 'A confirmation is pending.',
        details: 'TOOL_CONFIRMATION_PENDING',
      }
      const host = render([continueAction], [otherStep, confirmation, limitBlocker])

      const prompt = card(host)?.querySelector('.action-prompt')?.textContent ?? ''
      expect(prompt).toContain('reached its tool-call limit (50 iterations)')
      expect(prompt).not.toContain('Deploy agent')
      expect(prompt).not.toContain('confirmation is pending')
    })

    it('falls back to a generic explanation when the backend sent no matching blocker', () => {
      const host = render([continueAction], [{ ...limitBlocker, stepId: 'another-step' }])

      expect(card(host)?.querySelector('.action-prompt')?.textContent).toContain('The agent is paused.')
      expect(card(host)?.textContent).not.toContain('tool-call limit')
    })

    it('links to the case of the paused attempt', () => {
      fixture.componentRef.setInput('namespaceId', 'ns-1')
      const host = render([continueAction], [limitBlocker])

      const link = card(host)?.querySelector('a')
      expect(link?.textContent).toContain('Open Case')
      expect(link?.getAttribute('href')).toBe('/agentos/home?ns=ns-1&case=case-1')
    })

    it('omits the Open Case link when the action carries no case', () => {
      const host = render([{ ...continueAction, caseId: undefined }], [limitBlocker])

      expect(card(host)?.querySelector('a')).toBeNull()
    })

    it('emits an intent carrying the pauseEventId and the expected revision', () => {
      const emitted: ContinueAgentIntent[] = []
      fixture.componentInstance.continueAgentRequested.subscribe((intent) => emitted.push(intent))
      const host = render([continueAction], [limitBlocker])

      buttons(host)[0]?.click()

      expect(emitted).toEqual([{ stepId: 'build', pauseEventId: 'pause-1', expectedRevision: 7 }])
    })

    it('never reads the queryUser questionEventId as the pause to continue', () => {
      const emitted: ContinueAgentIntent[] = []
      fixture.componentInstance.continueAgentRequested.subscribe((intent) => emitted.push(intent))
      const host = render(
        [{ ...continueAction, pauseEventId: undefined, questionEventId: 'question-1' }],
        [limitBlocker]
      )

      buttons(host)[0]?.click()

      expect(emitted).toEqual([])
    })

    it.each<[string, Partial<AllowedAction>]>([
      ['stepId', { stepId: undefined }],
      ['pauseEventId', { pauseEventId: undefined }],
      ['expectedRevision', { expectedRevision: undefined }],
    ])('emits nothing when the action has no %s', (_field, missing) => {
      const emitted: ContinueAgentIntent[] = []
      fixture.componentInstance.continueAgentRequested.subscribe((intent) => emitted.push(intent))
      const host = render([{ ...continueAction, ...missing }], [limitBlocker])

      buttons(host)[0]?.click()

      expect(emitted).toEqual([])
    })

    it('disables Continue while that step is in flight, and only that step', () => {
      const emitted: ContinueAgentIntent[] = []
      fixture.componentInstance.continueAgentRequested.subscribe((intent) => emitted.push(intent))
      fixture.componentRef.setInput('continuingAgentStepIds', new Set(['build']))
      const host = render(
        [continueAction, { ...continueAction, stepId: 'deploy', pauseEventId: 'pause-d' }],
        [limitBlocker]
      )

      const [build, deploy] = buttons(host)
      expect(build?.disabled).toBe(true)
      expect(build?.textContent).toContain('Continuing')
      expect(deploy?.disabled).toBe(false)
      expect(deploy?.textContent?.trim()).toBe('Continue')

      build?.click()
      expect(emitted).toEqual([])
      deploy?.click()
      expect(emitted).toEqual([{ stepId: 'deploy', pauseEventId: 'pause-d', expectedRevision: 7 }])
    })

    it('shows the continuation feedback only on the matching step', () => {
      fixture.componentRef.setInput('continueAgentFeedback', {
        stepId: 'build',
        kind: 'conflict',
        message: 'The workflow has changed.',
      })
      const host = render(
        [continueAction, { ...continueAction, stepId: 'deploy', pauseEventId: 'pause-d' }],
        [limitBlocker]
      )

      const cards = Array.from(host.querySelectorAll('.continue-agent'))
      expect(cards).toHaveLength(2)
      expect(cards[0]?.textContent).toContain('The workflow has changed.')
      expect(cards[1]?.textContent).not.toContain('The workflow has changed.')
    })
  })

  it('renders ONLY the actions present in allowedActions', () => {
    const host = render([{ type: 'retry', stepId: 'build', expectedRevision: 7 }], [], [interaction])

    expect(host.querySelector('.actions')).not.toBeNull()
    // A reply would require the corresponding allowed action: it is absent.
    expect(buttons(host)).toHaveLength(1)
    expect(buttons(host)[0]?.textContent).toContain('Retry step')
  })

  it('renders the reply choices and prompt from the interaction', () => {
    const host = render(
      [{ type: 'reply', interactionId: 'i-1', expectedRevision: 3, label: 'Approve?' }],
      [],
      [interaction]
    )

    const choices = buttons(host)
    expect(choices).toHaveLength(2)
    expect(choices.map((button) => button.textContent?.trim())).toEqual(['Approve', 'Reject'])
    expect(host.textContent).toContain('Approve the deploy?')
  })

  it('emits a ReplyIntent with the action identity and revision (never fabricated)', () => {
    const emitted: ReplyIntent[] = []
    fixture.componentInstance.reply.subscribe((intent) => emitted.push(intent))
    const host = render([{ type: 'reply', interactionId: 'i-1', expectedRevision: 3 }], [], [interaction])

    buttons(host)[0]?.click()

    expect(emitted).toEqual([{ interactionId: 'i-1', actionId: 'approve', expectedRevision: 3 }])
  })

  describe('human gate reply (#2116)', () => {
    const replyAction: AllowedAction = { type: 'reply', interactionId: 'g-1', stepId: 'review', expectedRevision: 2 }
    const gate = (actions: HumanInteraction['actions'], extra: Partial<HumanInteraction> = {}): HumanInteraction => ({
      interactionId: 'g-1',
      stepId: 'review',
      interactionType: 'checkpoint',
      status: 'waiting',
      actions,
      ...extra,
    })
    const typeComment = (host: HTMLElement, value: string): void => {
      const box = host.querySelector('.reply-text') as HTMLInputElement
      box.value = value
      box.dispatchEvent(new Event('input'))
      fixture.detectChanges()
    }

    it('disables both buttons and the comment box while sending, and labels only the clicked one', () => {
      fixture.componentRef.setInput('replyingInteraction', { interactionId: 'g-1', actionId: 'reject' })
      const host = render(
        [replyAction],
        [],
        [
          gate([
            { id: 'approve', label: 'Approve' },
            { id: 'reject', label: 'Reject' },
          ]),
        ]
      )

      const choices = buttons(host)
      expect(choices.map((button) => button.disabled)).toEqual([true, true])
      expect(choices.map((button) => button.textContent?.trim())).toEqual(['Approve', 'Sending...'])
      expect((host.querySelector('.reply-text') as HTMLInputElement).disabled).toBe(true)
    })

    it('emits nothing while a reply is in flight', () => {
      const emitted: ReplyIntent[] = []
      fixture.componentInstance.reply.subscribe((intent) => emitted.push(intent))
      fixture.componentRef.setInput('replyingInteraction', { interactionId: 'g-1', actionId: 'approve' })
      const host = render([replyAction], [], [gate([{ id: 'approve', label: 'Approve' }])])

      buttons(host)[0]?.click()

      expect(emitted).toEqual([])
    })

    it('shows the 409 and the server error inline, on the gate they belong to only', () => {
      fixture.componentRef.setInput('replyFeedback', {
        interactionId: 'g-1',
        kind: 'conflict',
        message: 'This decision was already recorded. Refreshing...',
      })
      let host = render([replyAction], [], [gate([{ id: 'approve', label: 'Approve' }])])
      expect(host.querySelector('.action-feedback--conflict')?.textContent).toContain('already recorded')

      fixture.componentRef.setInput('replyFeedback', {
        interactionId: 'g-1',
        kind: 'error',
        message: 'A comment is required.',
      })
      fixture.detectChanges()
      host = fixture.nativeElement as HTMLElement
      expect(host.querySelector('.action-feedback--error')?.textContent).toContain('A comment is required.')

      fixture.componentRef.setInput('replyFeedback', { interactionId: 'other', kind: 'error', message: 'Elsewhere' })
      fixture.detectChanges()
      expect(host.querySelector('.action-feedback')).toBeNull()
    })

    it('asks for the comment its rules say, and hides the box when no button takes one', () => {
      let host = render(
        [replyAction],
        [],
        [
          gate([
            { id: 'approve', label: 'Approve', comment: 'optional' },
            { id: 'reject', label: 'Request changes', comment: 'required' },
          ]),
        ]
      )
      expect((host.querySelector('.reply-text') as HTMLInputElement).placeholder).toBe(
        'Comment (required to Request changes)'
      )

      host = render(
        [replyAction],
        [],
        [
          gate([
            { id: 'approve', label: 'Approve', comment: 'none' },
            { id: 'reject', label: 'Reject', comment: 'required' },
          ]),
        ]
      )
      expect((host.querySelector('.reply-text') as HTMLInputElement).placeholder).toBe('Comment (required)')

      host = render(
        [replyAction],
        [],
        [
          gate([
            { id: 'approve', label: 'Approve', comment: 'none' },
            { id: 'reject', label: 'Reject', comment: 'none' },
          ]),
        ]
      )
      expect(host.querySelector('.reply-text')).toBeNull()
    })

    it('keeps a button disabled until its required comment is filled, and sends no comment for a none button', () => {
      const emitted: ReplyIntent[] = []
      fixture.componentInstance.reply.subscribe((intent) => emitted.push(intent))
      const host = render(
        [replyAction],
        [],
        [
          gate([
            { id: 'approve', label: 'Approve', comment: 'none' },
            { id: 'reject', label: 'Request changes', comment: 'required' },
          ]),
        ]
      )
      expect(buttons(host).map((button) => button.disabled)).toEqual([false, true])

      typeComment(host, '  fix the tests  ')
      expect(buttons(host).map((button) => button.disabled)).toEqual([false, false])

      // Approve takes no comment: the typed text is not sent with it.
      buttons(host)[0]?.click()
      buttons(host)[1]?.click()
      expect(emitted).toEqual([
        { interactionId: 'g-1', actionId: 'approve', expectedRevision: 2 },
        { interactionId: 'g-1', actionId: 'reject', text: 'fix the tests', expectedRevision: 2 },
      ])
    })

    it('treats a gate opened before the rules existed as an optional comment', () => {
      const emitted: ReplyIntent[] = []
      fixture.componentInstance.reply.subscribe((intent) => emitted.push(intent))
      const host = render(
        [replyAction],
        [],
        [
          gate([
            { id: 'approve', label: 'Approve' },
            { id: 'reject', label: 'Reject' },
          ]),
        ]
      )
      expect((host.querySelector('.reply-text') as HTMLInputElement).placeholder).toBe('Comment (optional)')
      expect(buttons(host).map((button) => button.disabled)).toEqual([false, false])

      buttons(host)[1]?.click()

      expect(emitted).toEqual([{ interactionId: 'g-1', actionId: 'reject', expectedRevision: 2 }])
    })

    it('shows the submitted work above the buttons, with safe clickable links', () => {
      const host = render(
        [replyAction],
        [],
        [
          gate([{ id: 'approve', label: 'Approve' }], {
            submission: {
              instructions: 'Check the plan covers the error cases.',
              items: [
                {
                  stepId: 'plan',
                  summary: 'Plan ready: https://example.com/pull/7 <b>bold</b>',
                  artifacts: [
                    { kind: 'notes', content: 'See [the doc](javascript:alert(1)) and [ok](https://example.com/doc)' },
                  ],
                },
              ],
            },
          }),
        ]
      )

      const panel = host.querySelector('.submission') as HTMLElement
      expect(panel.textContent).toContain('Check the plan covers the error cases.')
      expect(panel.textContent).toContain('Plan ready:')
      // Markup is shown as text, never interpreted.
      expect(panel.querySelector('b')).toBeNull()
      expect(panel.textContent).toContain('<b>bold</b>')
      const links = Array.from(panel.querySelectorAll('a')).map((anchor) => anchor.getAttribute('href'))
      expect(links).toEqual(['https://example.com/pull/7', 'https://example.com/doc'])
      expect(Array.from(panel.querySelectorAll('a')).every((anchor) => anchor.rel.includes('noopener'))).toBe(true)
    })

    it('links each submitted item to the agent case when the case is known', () => {
      const host = render(
        [replyAction],
        [],
        [
          gate([{ id: 'approve', label: 'Approve' }], {
            submission: {
              items: [
                { stepId: 'plan', caseId: 'case-plan-1', summary: 'Plan ready', artifacts: [] },
                { stepId: 'other', summary: 'No case', artifacts: [] },
              ],
            },
          }),
        ]
      )

      const links = Array.from(host.querySelectorAll('.submission-case')) as HTMLAnchorElement[]
      expect(links.length).toBe(1)
      expect(links[0]?.textContent).toContain('Open Case')
      expect(links[0]?.getAttribute('href')).toContain('case-plan-1')
    })

    it('renders the decision being applied as a read-only line after a reload, with no reply card', () => {
      const host = render(
        [],
        [
          {
            code: 'PROCESSING_HUMAN_DECISION',
            label: 'Decision recorded.',
            stepId: 'review',
            decision: { actionId: 'reject', actorId: 'alice', decidedAt: '2026-01-01T14:32:00Z', targetStepId: 'plan' },
          },
        ],
        []
      )

      const line = host.querySelector('.blocker--processing') as HTMLElement
      expect(line.textContent).toContain('Changes requested by alice')
      expect(line.textContent).toContain('Sending back to plan...')
      expect(buttons(host)).toHaveLength(0)
    })

    it('words an approval and a final rejection differently', () => {
      const render1 = (decision: NonNullable<WorkflowBlocker['decision']>) =>
        render([], [{ code: 'PROCESSING_HUMAN_DECISION', label: 'x', stepId: 'review', decision }], []).querySelector(
          '.blocker--processing'
        )?.textContent
      expect(render1({ actionId: 'approve', actorId: 'bob' })).toContain('Approved by bob. Starting next step...')
      expect(render1({ actionId: 'reject', actorId: 'bob' })).toContain('Rejected by bob. Stopping the run...')
    })
  })

  it('answers only the selected open agent question with matching reply revision', () => {
    const emitted: unknown[] = []
    fixture.componentInstance.agentQuestionAnswered.subscribe((intent) => emitted.push(intent))
    fixture.componentRef.setInput('selectedStepId', 'another-step')
    fixture.componentRef.setInput('namespaceId', 'ns-1')
    const question: AgentQuestion = {
      questionEventId: 'q-1',
      caseId: 'case-1',
      attemptId: 'a-1',
      stepId: 'build',
      question: 'Choose',
      questionType: 'SINGLE_CHOICE',
      options: ['A', 'B'],
      answered: false,
    }
    fixture.componentRef.setInput('agentQuestionsInput', [question])
    const host = render([], [], [])

    buttons(host)[0]?.click()

    expect(emitted).toEqual([{ question, answer: 'A' }])
    expect(host.querySelector('a')?.getAttribute('href')).toBe('/agentos/home?ns=ns-1&case=case-1')
    expect(emitted[0]).not.toHaveProperty('namespaceId')
    expect(emitted[0]).not.toHaveProperty('attemptId')
    expect(emitted[0]).not.toHaveProperty('caseId')
    expect(emitted[0]).not.toHaveProperty('actorId')
  })

  it('shows every open question independently from the selected timeline step', () => {
    fixture.componentRef.setInput('selectedStepId', 'build')
    fixture.componentRef.setInput('agentQuestionsInput', [
      {
        questionEventId: 'q-design',
        caseId: 'case-design',
        attemptId: 'a-1',
        stepId: 'technical-design',
        question: 'Architecture?',
        questionType: 'FREE_TEXT',
        answered: false,
      },
    ])

    const host = render([], [], [])

    expect(host.textContent).toContain('Architecture?')
    expect(host.querySelector('input[placeholder="Your answer"]')).not.toBeNull()
  })

  it('renders a Case fallback when question projection is unavailable', () => {
    fixture.componentRef.setInput('agentQuestionsError', {
      code: 'AGENT_QUESTIONS_UNAVAILABLE',
      message: 'Question projection unavailable',
      caseId: 'case-9',
      namespaceId: 'ns-9',
    })

    const host = render([], [], [])

    expect(host.textContent).toContain('Question projection unavailable')
    expect(host.querySelector('a')?.getAttribute('href')).toBe('/agentos/home?ns=ns-9&case=case-9')
  })

  it('fails closed for unsupported questions and mismatched revisions', () => {
    fixture.componentRef.setInput('selectedStepId', 'build')
    const unsupported: AgentQuestion = {
      questionEventId: 'q-1',
      caseId: 'case-1',
      attemptId: 'a-1',
      stepId: 'build',
      question: 'Unsupported',
      questionType: 'MULTI_CHOICE',
      options: ['A'],
      answered: false,
    }
    fixture.componentRef.setInput('agentQuestionsInput', [unsupported])
    const host = render([], [], [])
    expect(host.textContent).toContain('Unsupported question type')
    expect(buttons(host)).toHaveLength(0)
  })

  it('emits a RetryIntent with an empty context when the optional text is left blank', () => {
    const emitted: RetryIntent[] = []
    fixture.componentInstance.retryRequested.subscribe((intent) => emitted.push(intent))
    const host = render([{ type: 'retry', stepId: 'build', expectedRevision: 7 }])
    const submit = host.querySelector('.failed-step-retry button[type="submit"]') as HTMLButtonElement

    // No `required`: retrying without any information is valid.
    expect(submit.disabled).toBe(false)
    submit.click()

    expect(emitted).toEqual([{ stepId: 'build', expectedRevision: 7, additionalContext: '' }])
  })

  it('shows the code failure and retries with no prompt field or extra context', () => {
    const emitted: RetryIntent[] = []
    fixture.componentInstance.retryRequested.subscribe((intent) => emitted.push(intent))
    const host = render(
      [{ type: 'retry', stepId: 'ci', stepKind: 'code', expectedRevision: 9 }],
      [{ code: 'ATTEMPT_FAILED', stepId: 'ci', label: 'Polling timed out', details: 'POLL_TIMEOUT_EXCEEDED' }]
    )
    const card = host.querySelector('.code-step-retry')
    expect(card?.querySelector('.sf-mono')?.textContent).toContain('POLL_TIMEOUT_EXCEEDED')
    expect(host.querySelector('textarea')).toBeNull()
    card?.querySelector('button')?.click()
    expect(emitted).toEqual([{ stepId: 'ci', expectedRevision: 9, additionalContext: '' }])
  })

  it.each(['agent', undefined] as const)('keeps the agent retry form for stepKind %s', (stepKind) => {
    const host = render([{ type: 'retry', stepId: 'design', stepKind, expectedRevision: 9 }])
    expect(host.querySelector('.failed-step-retry textarea')).not.toBeNull()
    expect(host.querySelector('.code-step-retry')).toBeNull()
  })

  it('emits a RetryIntent carrying the trimmed operator text and the expected revision', () => {
    const emitted: RetryIntent[] = []
    fixture.componentInstance.retryRequested.subscribe((intent) => emitted.push(intent))
    const host = render([{ type: 'retry', stepId: 'build', expectedRevision: 7 }])
    const textarea = host.querySelector('.failed-step-retry textarea') as HTMLTextAreaElement

    expect(textarea.maxLength).toBe(4000)
    expect(textarea.required).toBe(false)
    textarea.value = '  Use the staging database  '
    textarea.dispatchEvent(new Event('input'))
    fixture.detectChanges()
    ;(host.querySelector('.failed-step-retry button[type="submit"]') as HTMLButtonElement).click()

    expect(emitted).toEqual([{ stepId: 'build', expectedRevision: 7, additionalContext: 'Use the staging database' }])
  })

  it('shows the retry form in English with a character counter', () => {
    const host = render([{ type: 'retry', stepId: 'build', expectedRevision: 7, label: "Retry failed step 'build'" }])
    const text = host.textContent ?? ''

    expect(text).toContain("Retry failed step 'build'")
    expect(text).toContain('Starts a new attempt of the same step in the same case.')
    expect(text).toContain('0 / 4000 characters')
    expect(text).not.toMatch(/Relancer|caractères|facultatif/)
  })

  it('disables the retry form while a retry is in flight and relabels the button', () => {
    fixture.componentRef.setInput('retryingStepId', 'build')
    const host = render([{ type: 'retry', stepId: 'build', expectedRevision: 7 }])
    const emitted: RetryIntent[] = []
    fixture.componentInstance.retryRequested.subscribe((intent) => emitted.push(intent))
    const submit = host.querySelector('.failed-step-retry button[type="submit"]') as HTMLButtonElement

    expect((host.querySelector('.failed-step-retry textarea') as HTMLTextAreaElement).disabled).toBe(true)
    expect(submit.disabled).toBe(true)
    expect(submit.textContent).toContain('Retrying')
    host.querySelector('.failed-step-retry')?.dispatchEvent(new Event('submit'))
    expect(emitted).toEqual([])
  })

  it('shows the retry feedback only on the matching step', () => {
    fixture.componentRef.setInput('retryFeedback', {
      stepId: 'build',
      kind: 'conflict',
      message: 'The workflow has changed.',
    })
    const host = render([
      { type: 'retry', stepId: 'build', expectedRevision: 7 },
      { type: 'retry', stepId: 'deploy', expectedRevision: 7 },
    ])

    const forms = Array.from(host.querySelectorAll('.failed-step-retry'))
    expect(forms).toHaveLength(2)
    expect(forms[0]?.textContent).toContain('The workflow has changed.')
    expect(forms[1]?.textContent).not.toContain('The workflow has changed.')
  })

  it('renders no retry form without the allowed action, even for a failed-step blocker', () => {
    const host = render([], [{ code: 'ATTEMPT_FAILED', stepId: 'build', label: 'Step failed' }])

    expect(host.querySelector('.failed-step-retry')).toBeNull()
    expect(host.querySelector('button[type="submit"]')).toBeNull()
  })

  it('shows and submits sub-case retry independently of the in-place retry', () => {
    const emitted: RetryIntent[] = []
    fixture.componentInstance.subCaseRetryRequested.subscribe((intent) => emitted.push(intent))
    const retry: AllowedAction = { type: 'retry', stepId: 'build', expectedRevision: 7 }
    const subCase: AllowedAction = {
      type: 'retry_in_sub_case',
      stepId: 'review',
      expectedRevision: 7,
      caseId: 'failed-case',
    }
    expect(render([retry]).querySelector('.sub-case-retry')).toBeNull()
    expect(render([subCase]).querySelector('.failed-step-retry')).toBeNull()
    const host = render([retry, subCase])
    expect(host.querySelector('.failed-step-retry')).not.toBeNull()
    const textarea = host.querySelector('.sub-case-retry textarea') as HTMLTextAreaElement
    textarea.value = '  Use staging  '
    textarea.dispatchEvent(new Event('input'))
    fixture.detectChanges()
    const submit = host.querySelector('.sub-case-retry button[type="submit"]') as HTMLButtonElement
    expect(submit.textContent?.trim()).toBe('Relaunch in new sub-case')
    const link = host.querySelector('a[href*="failed-case"]')
    expect(link?.textContent?.trim()).toBe('Open Case')
    submit.click()
    expect(emitted).toEqual([{ stepId: 'review', expectedRevision: 7, additionalContext: 'Use staging' }])
  })

  it('shows and submits research resumption only for the server allowed action', () => {
    const emitted: ResearchResumptionIntent[] = []
    fixture.componentInstance.researchResumptionRequested.subscribe((intent) => emitted.push(intent))
    const host = render([{ type: 'resume_research', stepId: 'research', expectedRevision: 12 }])
    const textarea = host.querySelector('textarea') as HTMLTextAreaElement
    const submit = host.querySelector('button[type="submit"]') as HTMLButtonElement

    expect(textarea).not.toBeNull()
    expect(textarea.maxLength).toBe(4000)
    expect(submit.disabled).toBe(true)
    textarea.value = '  Repository access granted  '
    textarea.dispatchEvent(new Event('input'))
    fixture.detectChanges()
    expect(submit.disabled).toBe(false)
    submit.click()

    expect(emitted).toEqual([
      { stepId: 'research', expectedRevision: 12, additionalContext: 'Repository access granted' },
    ])
  })

  it('shows the research resumption form in English', () => {
    const host = render([{ type: 'resume_research', stepId: 'research', expectedRevision: 12 }])
    const text = host.textContent ?? ''

    expect(text).toContain('Additional context')
    expect(text).toContain('0 / 4000 characters')
    expect(text).not.toMatch(/Contexte|caractères|Décrivez|Saisissez/)
  })

  it('disables research resumption while a submission is in flight', () => {
    fixture.componentRef.setInput('resumingResearchStepId', 'research')
    const host = render([{ type: 'resume_research', stepId: 'research', expectedRevision: 12 }])

    expect((host.querySelector('textarea') as HTMLTextAreaElement).disabled).toBe(true)
    expect((host.querySelector('button[type="submit"]') as HTMLButtonElement).disabled).toBe(true)
  })

  it('does not show a research form from the blocker alone', () => {
    const host = render([], [{ code: 'NEEDS_RESEARCH', stepId: 'research', label: 'Need input' }])
    expect(host.querySelector('textarea')).toBeNull()
    expect(host.querySelector('button[type="submit"]')).toBeNull()
  })

  it('emits a CancelIntent carrying the attempt and the expected revision', () => {
    const emitted: CancelIntent[] = []
    fixture.componentInstance.cancelAttempt.subscribe((intent) => emitted.push(intent))
    const host = render([{ type: 'cancel_attempt', attemptId: 'a-1', expectedRevision: 4 }])

    buttons(host)[0]?.click()

    expect(emitted).toEqual([{ attemptId: 'a-1', expectedRevision: 4 }])
  })

  it('shows "Retry stop" for the cancel action the backend offers when the kill is unconfirmed', () => {
    const emitted: CancelIntent[] = []
    fixture.componentInstance.cancelAttempt.subscribe((intent) => emitted.push(intent))
    const host = render([{ type: 'cancel_attempt', attemptId: 'a-1', expectedRevision: 5, label: 'Retry stop' }])

    expect(buttons(host)[0]?.textContent?.trim()).toBe('Retry stop')
    buttons(host)[0]?.click()
    expect(emitted).toEqual([{ attemptId: 'a-1', expectedRevision: 5 }])
  })

  it('renders the feedback of a refused Stop next to the cancel action', () => {
    fixture.componentRef.setInput('stopFeedback', {
      workflowId: 'wf-1',
      kind: 'not_authorized',
      message: 'You are not allowed to stop this run.',
    })
    const host = render([{ type: 'cancel_attempt', attemptId: 'a-1', expectedRevision: 4 }])

    expect(host.textContent).toContain('You are not allowed to stop this run.')
  })

  it('renders cost continue/stop actions and emits their intents', () => {
    const continued: unknown[] = []
    let stops = 0
    fixture.componentInstance.continueCost.subscribe((intent) => continued.push(intent))
    fixture.componentInstance.stopCost.subscribe(() => (stops += 1))
    const host = render([
      { type: 'continue_cost', expectedRevision: 1 },
      { type: 'stop_cost', expectedRevision: 1 },
    ])

    const actions = buttons(host)
    expect(actions).toHaveLength(2)
    actions[0]?.click()
    actions[1]?.click()

    expect(continued).toEqual([{}])
    expect(stops).toBe(1)
  })

  it('renders a workspace pre-check refusal in the root failures with its machine detail', () => {
    const host = render([], [
      {
        code: 'WORKSPACE_PRECHECK_FAILED',
        label: 'Required agent(s) reviewer are not available.',
        details: 'REQUIRED_AGENTS_MISSING',
      },
    ] as WorkflowBlocker[])

    const failure = host.querySelector('.blocker--failure')
    expect(failure?.textContent).toContain('Required agent(s) reviewer are not available.')
    expect(failure?.querySelector('.blocker-details')?.textContent).toContain('REQUIRED_AGENTS_MISSING')
  })

  it('renders blockers with a visual class per blocker nature', () => {
    // Classification itself is covered by core/blocker-classification.spec.ts: this test only proves the
    // template renders every bucket with its visual class and group header.
    const blockers = [
      { code: 'ATTEMPT_FAILED', stepId: 'build', label: 'Attempt failed' },
      { code: 'VERIFICATION_FAILED', stepId: 'test', label: 'Verification failed' },
      { code: 'STEP_BLOCKED', stepId: 'deploy', label: 'Blocked' },
      { code: 'NEEDS_RESEARCH', stepId: 'research', label: 'Agent needs research' },
      { code: 'WAITING_HUMAN_INTERACTION', stepId: 'build', label: 'Waiting' },
      { code: 'REAL_COST_PAUSED', label: 'Paused' },
      { code: 'UNKNOWN_RUNTIME', label: 'Unknown runtime state' },
      { code: 'SOMETHING_ELSE', label: 'Weird' },
    ] as WorkflowBlocker[]
    const host = render([], blockers)

    expect(host.querySelectorAll('.blocker')).toHaveLength(8)
    expect(host.querySelectorAll('.blocker--failure')).toHaveLength(2)
    for (const kind of ['consequence', 'research', 'waiting', 'cost', 'indeterminate', 'unknown']) {
      expect(host.querySelectorAll(`.blocker--${kind}`)).toHaveLength(1)
    }
    expect(host.querySelector('.blocker-group-title--failure')?.textContent).toContain('Root failures')
    expect(host.querySelector('.blocker-group-title--consequence')?.textContent).toContain(
      'Blocked steps (consequence)'
    )
    expect(host.querySelector('.blocker--research')?.textContent).toContain('Information or access needed')
  })
})
