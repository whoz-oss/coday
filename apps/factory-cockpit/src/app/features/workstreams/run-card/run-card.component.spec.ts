import { provideRouter } from '@angular/router'
import { signal, WritableSignal } from '@angular/core'
import { Clipboard } from '@angular/cdk/clipboard'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { FactoryStore } from '../../../core/factory.store'
import { FactoryRun, SessionDetail, StopFeedback, SupervisorCaseResult } from '../../../core/models'
import { RunCardComponent } from './run-card.component'
import { of } from 'rxjs'

const run: FactoryRun = {
  governed: true,
  id: 'wf-1',
  title: 'wf-1',
  project: 'ns-1',
  namespaceId: 'ns-uuid-1',
  ticket: 'ABC-1',
  branch: 'ABC-1',
  workflowType: 'adw_simple_sdlc',
  status: 'working',
  costUsd: 1.5,
  durationSec: 90,
  tokens: 1000,
  phases: [],
  run: {
    id: 'wf-1',
    workflow: 'adw_simple_sdlc',
    status: 'running',
    cardState: 'running',
    goal: 'Do the real thing',
    costUsd: 1.5,
    unknownCostCount: 0,
    durationSec: 90,
    tokens: 1000,
    phases: [],
  },
}

/** The run as a failed one: Relaunch becomes its contextual action. */
const failedRun: FactoryRun = { ...run, status: 'failed', run: { ...run.run!, cardState: 'failed' } }

const supervisorResult: SupervisorCaseResult = {
  caseId: 'heimdall-case-1',
  namespaceId: 'ns-uuid-1',
  agentOsUrl: '/agentos/home?ns=ns-uuid-1&case=heimdall-case-1',
}

interface StoreStub {
  session: jest.Mock<SessionDetail | undefined, [string]>
  openSupervisorCase: jest.Mock
  restoreSupervisorCase: jest.Mock
  stopFeedback: WritableSignal<StopFeedback | null>
}

interface ClipboardStub {
  copy: jest.Mock
}

function createStore(
  activeAttemptId?: string,
  supervisorResult$?: ReturnType<typeof of>,
  restoredCase?: SupervisorCaseResult,
  blockers: SessionDetail['blockers'] = [],
  sessionExtras?: Partial<SessionDetail>
): StoreStub {
  const session: SessionDetail | undefined =
    activeAttemptId || sessionExtras
      ? ({ id: 'wf-1', activeAttemptId, blockers, ...sessionExtras } as SessionDetail)
      : undefined
  return {
    session: jest.fn().mockReturnValue(session),
    openSupervisorCase: jest.fn().mockReturnValue(supervisorResult$ ?? of(supervisorResult)),
    restoreSupervisorCase: jest.fn().mockReturnValue(restoredCase ?? undefined),
    stopFeedback: signal<StopFeedback | null>(null),
  }
}

describe('RunCardComponent', () => {
  let fixture: ComponentFixture<RunCardComponent>
  let store: StoreStub
  let clipboard: ClipboardStub

  async function setup(
    activeAttemptId?: string,
    supervisorResult$?: ReturnType<typeof of>,
    restoredCase?: SupervisorCaseResult,
    blockers: SessionDetail['blockers'] = [],
    sessionExtras?: Partial<SessionDetail>
  ): Promise<void> {
    store = createStore(activeAttemptId, supervisorResult$, restoredCase, blockers, sessionExtras)
    clipboard = { copy: jest.fn().mockReturnValue(true) }
    await TestBed.configureTestingModule({
      imports: [RunCardComponent],
      providers: [
        provideRouter([]),
        { provide: FactoryStore, useValue: store },
        { provide: Clipboard, useValue: clipboard },
      ],
    }).compileComponents()
    fixture = TestBed.createComponent(RunCardComponent)
  }

  function render(value: FactoryRun = run): HTMLElement {
    fixture.componentRef.setInput('run', value)
    fixture.detectChanges()
    return fixture.nativeElement as HTMLElement
  }

  function buttonByText(host: HTMLElement, text: string): HTMLButtonElement | undefined {
    return (Array.from(host.querySelectorAll('.actions button')) as HTMLButtonElement[]).find(
      (button) => button.textContent?.trim() === text
    )
  }

  /** The menu panel renders in the CDK overlay (outside the card), only once its trigger is opened. */
  async function openMenu(host: HTMLElement): Promise<void> {
    host.querySelector<HTMLButtonElement>('[data-run-menu]')?.click()
    fixture.detectChanges()
    await fixture.whenStable()
    fixture.detectChanges()
  }

  function menuItems(): HTMLElement[] {
    return Array.from(document.querySelectorAll<HTMLElement>('.mat-mdc-menu-item'))
  }

  /** The item whose text ends with `text` (the leading icon ligature is part of its textContent). */
  function menuItem(text: string): HTMLElement | undefined {
    return menuItems().find((item) => (item.textContent ?? '').trim().endsWith(text))
  }

  it('renders the real run identity and its real cost', async () => {
    await setup()
    const host = render()

    expect(host.querySelector('.name')?.textContent).toContain('wf-1')
    const meta = host.querySelector('.meta')?.textContent ?? ''
    expect(meta).toContain('ABC-1')
    expect(meta).not.toContain('ABC-1 › ABC-1')
    expect(meta).toContain('adw_simple_sdlc')
    expect(meta).toContain('$1.50')
    const title = host.querySelector('.meta')?.getAttribute('title') ?? ''
    expect(title).toContain('Tokens')
    expect(title).not.toContain('ns-1')
    expect(title).not.toContain('ns-uuid-1')
  })

  it('lays the card out in a fixed order: state, title, progress, meta, actions', async () => {
    await setup()
    const host = render()
    const order = ['.state', '.name', 'sf-run-progress', '.meta', '.actions'].map((selector) =>
      host.querySelector(selector)
    )

    expect(order.every((element) => element !== null)).toBe(true)
    for (let i = 1; i < order.length; i++) {
      expect(order[i - 1]!.compareDocumentPosition(order[i]!) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
    }
  })

  it('shows the state once, with the tone of the run state', async () => {
    await setup()
    const host = render()

    expect(host.querySelector('.state-label')?.textContent?.trim()).toBe('Running')
    expect(host.querySelector('.card')?.classList.contains('card--accent')).toBe(true)
    expect(host.querySelector('sf-status-chip')).toBeNull()
    expect(host.querySelectorAll('.state-label')).toHaveLength(1)
  })

  it('shows the exhausted budget as a decision the user owes, in place of the reply notice', async () => {
    await setup()
    const host = render({
      ...run,
      run: {
        ...run.run!,
        cardState: 'waiting_human',
        waitingHuman: true,
        correctionExhausted: { cycleNumber: 2, maxCycles: 2, triggeringStepId: 'review' },
      },
    })
    expect(host.querySelector('.reason')?.textContent).toContain('Correction budget exhausted (2/2)')
    expect(host.querySelector('.state-label')?.textContent?.trim()).toBe('Needs you')
    expect(host.textContent).not.toContain('Waiting for reply')
  })

  it('renders the failure reason of a pre-check refused run only when one is set', async () => {
    await setup()
    const refused = render({
      ...run,
      run: { ...run.run!, cardState: 'failed', failureReason: 'Required agent(s) reviewer are not available.' },
    })
    expect(refused.querySelector('.reason')?.textContent).toContain('Required agent(s) reviewer')

    const plain = render()
    expect(plain.querySelector('.reason')).toBeNull()
  })

  it('preserves the namespace in session navigation links', async () => {
    await setup()
    const host = render()
    const links = Array.from(host.querySelectorAll<HTMLAnchorElement>('a[href^="/sessions/wf-1"]'))

    // Only the title is a link while the menu (which holds the Factory trace link) is closed.
    expect(links).toHaveLength(1)
    expect(links.every((link) => link.getAttribute('href') === '/sessions/wf-1?namespaceId=ns-uuid-1')).toBe(true)
  })

  it('exposes an aria-label on the run card', async () => {
    await setup()
    const host = render()
    const card = host.querySelector('.card')
    expect(card?.getAttribute('role')).toBe('region')
    expect(card?.getAttribute('aria-label')).toContain('Run wf-1')
  })

  it('shows the neutral waiting state for an idle run', async () => {
    await setup()
    const host = render({ ...run, status: 'idle', run: { ...run.run!, cardState: 'pending' } })
    expect(host.querySelector('.state-label')?.textContent?.trim()).toBe('Waiting')
    expect(host.querySelector('.card')?.classList.contains('card--neutral')).toBe(true)
  })

  it('names the current step on the state line and draws one segment per step', async () => {
    await setup()
    const host = render({
      ...run,
      run: {
        ...run.run!,
        phases: [
          { key: 'plan', ratio: 0.5, tone: 'violet', status: 'done' },
          { key: 'build', ratio: 0.5, tone: 'cyan', status: 'running' },
        ],
      },
    })

    expect(host.querySelector('.state-step')?.textContent).toContain('2/2 build')
    expect(host.querySelectorAll('sf-run-progress li')).toHaveLength(2)
  })

  it('renders the creation date as an age with an absolute tooltip', async () => {
    await setup()
    const host = render({ ...run, createdAt: new Date(Date.now() - 5 * 60_000).toISOString() })

    expect(host.querySelector('time.age')?.textContent?.trim()).toBe('5 min')
  })

  describe('Ask supervisor removal', () => {
    it.each([
      ['a known namespace', run],
      ['no namespace', { ...run, namespaceId: undefined }],
    ])('renders no supervisor action for a run with %s', async (_label, value) => {
      await setup()
      const host = render(value)
      const actions = host.querySelector('.actions')

      expect(actions).not.toBeNull()
      expect(actions?.textContent).not.toContain('Ask supervisor')
      expect(actions?.textContent).not.toContain('View supervisor case')
      expect(host.querySelector('.supervisor-error')).toBeNull()
    })
  })

  describe('Conversation link', () => {
    it('opens the main case in a new tab with the exact label "Conversation"', async () => {
      await setup()
      const host = render({ ...run, namespaceId: 'ns-1', mainCaseId: 'case-main' })
      const link = host.querySelector<HTMLAnchorElement>('.actions a[href*="agentos"]')
      expect(link).not.toBeNull()
      expect(link?.getAttribute('href')).toBe('/agentos/home?ns=ns-1&case=case-main')
      expect(link?.getAttribute('target')).toBe('_blank')
      expect(link?.querySelector('.label')?.textContent?.trim()).toBe('Conversation')
      expect(link?.querySelector('mat-icon')?.textContent?.trim()).toBe('forum')
      expect(link?.classList.contains('conversation')).toBe(true)
    })

    it('is enabled from the main case alone, without any controller case', async () => {
      await setup()
      const host = render({ ...run, namespaceId: 'ns-1', mainCaseId: 'case-main', controllerCaseId: undefined })
      expect(host.querySelector('.actions a[href*="case-main"]')).not.toBeNull()
      expect(host.querySelector('.actions button[disabled] .label')).toBeNull()
    })

    it('prefers the main case over the controller case', async () => {
      await setup()
      const host = render({ ...run, namespaceId: 'ns-1', mainCaseId: 'case-main', controllerCaseId: 'case-controller' })
      const link = host.querySelector<HTMLAnchorElement>('.actions a[href*="agentos"]')
      expect(link?.getAttribute('href')).toBe('/agentos/home?ns=ns-1&case=case-main')
    })

    it('falls back to the controller case when no main case is known', async () => {
      await setup()
      const host = render({ ...run, namespaceId: 'ns-1', controllerCaseId: 'case-42' })
      const link = host.querySelector<HTMLAnchorElement>('.actions a[href*="agentos"]')
      expect(link?.getAttribute('href')).toBe('/agentos/home?ns=ns-1&case=case-42')
    })

    it('renders a disabled button labelled "Conversation" while no main case exists', async () => {
      await setup()
      const host = render({ ...run, mainCaseId: undefined, controllerCaseId: undefined })
      const disabledBtn = Array.from(host.querySelectorAll<HTMLButtonElement>('.actions button[disabled]')).find(
        (button) => button.querySelector('.label')?.textContent?.trim() === 'Conversation'
      )
      expect(disabledBtn).not.toBeUndefined()
      expect(disabledBtn?.querySelector('mat-icon')?.textContent?.trim()).toBe('forum')
      expect(disabledBtn?.classList.contains('conversation')).toBe(true)
      expect(disabledBtn?.getAttribute('title')).toContain('Main AgentOS case not created yet')
      expect(disabledBtn?.parentElement?.getAttribute('title')).toContain('Main AgentOS case not created yet')
      expect(host.querySelector('.actions a[href*="agentos"]')).toBeNull()
    })

    it('renders the decorative forum icon before the label in both states', async () => {
      await setup()
      const expectForumIconBeforeLabel = (control: Element | null | undefined): void => {
        expect(control).toBeTruthy()
        const icon = control?.querySelector('mat-icon')
        const label = control?.querySelector('.label')
        expect(icon?.textContent?.trim()).toBe('forum')
        expect(icon?.getAttribute('aria-hidden')).toBe('true')
        expect(label?.textContent?.trim()).toBe('Conversation')
        expect(icon!.compareDocumentPosition(label!) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
      }

      const enabled = render({ ...run, namespaceId: 'ns-1', mainCaseId: 'case-main' })
      expectForumIconBeforeLabel(enabled.querySelector('.actions a[href*="case-main"]'))

      const disabled = render({ ...run, mainCaseId: undefined, controllerCaseId: undefined })
      expectForumIconBeforeLabel(disabled.querySelector('.actions button[disabled]'))
    })

    it('omits the ns param when no namespace is known', async () => {
      await setup()
      const host = render({ ...run, namespaceId: undefined, mainCaseId: 'case-7' })
      const link = host.querySelector<HTMLAnchorElement>('a[href*="agentos"][href*="case-7"]')
      expect(link?.getAttribute('href')).toBe('/agentos/home?case=case-7')
    })

    it.each([
      ['enabled', { ...run, namespaceId: 'ns-1', mainCaseId: 'case-main' }],
      ['disabled', { ...run, mainCaseId: undefined, controllerCaseId: undefined }],
    ])('is the first action of the card when %s', async (_label, value) => {
      await setup('attempt-1')
      const host = render(value)
      const first = host.querySelector('.actions')?.firstElementChild
      const conversation = host.querySelector('.actions .conversation')

      expect(conversation).not.toBeNull()
      expect(first === conversation || first?.contains(conversation)).toBe(true)
    })
  })

  describe('contextual attention action', () => {
    const waitingRun: FactoryRun = { ...run, status: 'waiting_human', run: { ...run.run!, cardState: 'waiting_human' } }

    it('offers Reply, linking to the run page, when the backend exposes an unanswered agent question', async () => {
      await setup('attempt-1', undefined, undefined, [], {
        agentQuestions: [
          {
            questionEventId: 'q-1',
            caseId: 'case-1',
            attemptId: 'a-1',
            stepId: 'build',
            question: 'Which database?',
            questionType: 'FREE_TEXT',
            answered: false,
          },
        ],
      })
      const host = render(waitingRun)

      const cta = host.querySelector<HTMLAnchorElement>('[data-run-attention]')
      expect(cta?.textContent?.trim()).toBe('Reply')
      expect(cta?.getAttribute('href')).toBe('/sessions/wf-1?namespaceId=ns-uuid-1')
      expect(host.querySelector('.reason')?.textContent).toContain('Which database?')
      // The attention action replaces Stop: at most one contextual action.
      expect(buttonByText(host, 'Stop')).toBeUndefined()
    })

    it('offers Decide for an allowed decision action', async () => {
      await setup(undefined, undefined, undefined, [], { allowedActions: [{ type: 'continue_correction' }] })
      const host = render(waitingRun)

      expect(host.querySelector('[data-run-attention]')?.textContent?.trim()).toBe('Decide')
    })

    it('offers nothing without a backend signal', async () => {
      await setup()
      const host = render(waitingRun)

      expect(host.querySelector('[data-run-attention]')).toBeNull()
    })
  })

  describe('Relaunch', () => {
    it('is the contextual action of a failed governed run, and emits relaunch', async () => {
      await setup()
      const actions: string[] = []
      fixture.componentInstance.action.subscribe((action) => actions.push(action))
      const host = render(failedRun)

      const relaunch = host.querySelector<HTMLButtonElement>('.actions [data-run-relaunch]')
      expect(relaunch?.textContent?.trim()).toBe('Relaunch')
      relaunch?.click()
      expect(actions).toEqual(['relaunch'])

      // Not duplicated in the menu.
      await openMenu(host)
      expect(menuItem('Relaunch')).toBeUndefined()
    })

    it('lives in the menu of a running governed run, and emits relaunch', async () => {
      await setup()
      const actions: string[] = []
      fixture.componentInstance.action.subscribe((action) => actions.push(action))
      const host = render()

      expect(host.querySelector('.actions [data-run-relaunch]')).toBeNull()
      await openMenu(host)
      const item = document.querySelector<HTMLElement>('[data-run-relaunch]')
      expect(item).not.toBeNull()
      item?.click()
      expect(actions).toEqual(['relaunch'])
    })

    it.each([
      ['a non governed run', { ...run, governed: false }],
      ['a run launched by a parent run', { ...run, parentRunId: 'parent' }],
    ])('is not offered for %s', async (_label, value) => {
      await setup()
      const host = render(value)
      await openMenu(host)

      expect(document.querySelector('[data-run-relaunch]')).toBeNull()
      expect(menuItem('Remove')).not.toBeUndefined()
    })

    it('is not offered for a removed run', async () => {
      await setup()
      const host = render({ ...run, status: 'destroyed' })

      expect(host.querySelector('[data-run-relaunch]')).toBeNull()
      expect(host.querySelector('[data-run-menu]')).toBeNull()
    })
  })

  describe('menu', () => {
    it('holds the Factory trace, Relaunch, Copy run id and Remove, in that order, with Remove marked dangerous', async () => {
      await setup()
      const host = render()
      await openMenu(host)

      expect(menuItems().map((item) => item.querySelector('.mat-mdc-menu-item-text')?.textContent?.trim())).toEqual([
        'Factory trace',
        'Relaunch',
        'Copy run id',
        'Remove',
      ])
      expect(menuItem('Remove')?.classList.contains('sf-menu-danger')).toBe(true)
      expect(menuItem('Factory trace')?.getAttribute('href')).toBe('/sessions/wf-1?namespaceId=ns-uuid-1')
    })

    it('copies the run id', async () => {
      await setup()
      const host = render()
      await openMenu(host)

      menuItem('Copy run id')?.click()

      expect(clipboard.copy).toHaveBeenCalledWith('wf-1')
    })

    it('emits remove from the menu', async () => {
      await setup()
      const actions: string[] = []
      fixture.componentInstance.action.subscribe((action) => actions.push(action))
      const host = render()
      await openMenu(host)

      menuItem('Remove')?.click()

      expect(actions).toEqual(['remove'])
    })

    it('is an icon button with an accessible name', async () => {
      await setup()
      const host = render()

      expect(host.querySelector('[data-run-menu]')?.getAttribute('aria-label')).toBe('More actions')
    })
  })

  describe('lifecycle actions', () => {
    it('renders "Stop" and emits stop when a running run has a resolvable active attempt', async () => {
      await setup('attempt-1')
      const actions: string[] = []
      fixture.componentInstance.action.subscribe((action) => actions.push(action))
      const host = render()

      expect(store.session).toHaveBeenCalledWith('wf-1')
      const stop = buttonByText(host, 'Stop')
      expect(stop).not.toBeUndefined()
      stop?.click()
      expect(actions).toEqual(['stop'])
    })

    it('hides "Stop" when no active attempt is resolvable', async () => {
      await setup()
      const host = render()

      expect(buttonByText(host, 'Stop')).toBeUndefined()
    })

    it('hides "Stop" for a removed run even with a resolvable attempt', async () => {
      await setup('attempt-1')
      const host = render({ ...run, status: 'destroyed' })

      expect(buttonByText(host, 'Stop')).toBeUndefined()
    })

    it('offers "Retry stop" on a cancelled run whose kill the backend reports as unconfirmed', async () => {
      await setup('attempt-1', undefined, undefined, [
        { code: 'AGENT_KILL_UNCONFIRMED', label: 'Stop not confirmed', stepId: 'build' },
      ])
      const actions: string[] = []
      fixture.componentInstance.action.subscribe((action) => actions.push(action))
      // The run left `working`: it is sealed cancelled, yet Stop must stay reachable to re-send the kill.
      const host = render({ ...run, status: 'idle', run: { ...run.run!, cardState: 'pending' } })

      expect(buttonByText(host, 'Stop')).toBeUndefined()
      const retry = buttonByText(host, 'Retry stop')
      expect(retry).not.toBeUndefined()
      retry?.click()
      expect(actions).toEqual(['stop'])
    })

    it('renders the feedback of a refused Stop for this run only', async () => {
      await setup('attempt-1')
      store.stopFeedback.set({
        workflowId: 'wf-1',
        kind: 'not_authorized',
        message: 'You are not allowed to stop this run.',
      })
      const host = render()

      const feedback = host.querySelector('[data-stop-feedback]')
      expect(feedback?.textContent).toContain('You are not allowed to stop this run.')
      expect(feedback?.getAttribute('role')).toBe('alert')
    })

    it('does not render the Stop feedback of another run', async () => {
      await setup('attempt-1')
      store.stopFeedback.set({ workflowId: 'wf-other', kind: 'error', message: 'AgentOS is unreachable.' })
      const host = render()

      expect(host.querySelector('[data-stop-feedback]')).toBeNull()
    })

    it('offers "Retry stop" and says so when the last Stop was not confirmed', async () => {
      await setup('attempt-1')
      store.stopFeedback.set({
        workflowId: 'wf-1',
        kind: 'unconfirmed',
        message: 'Stop requested but the agents are not confirmed stopped. Retry stop.',
      })
      const host = render()

      expect(buttonByText(host, 'Retry stop')).not.toBeUndefined()
      expect(host.querySelector('[data-stop-feedback]')?.textContent).toContain('not confirmed stopped')
    })

    it('no longer renders a visible "Remove" button: Remove is in the menu', async () => {
      await setup()
      const host = render()

      expect(buttonByText(host, 'Remove')).toBeUndefined()
    })

    it('renders "Restore" and emits restore on a destroyed run only, with no Conversation nor menu', async () => {
      await setup()
      const actions: string[] = []
      fixture.componentInstance.action.subscribe((action) => actions.push(action))
      const host = render({ ...run, status: 'destroyed' })

      expect(buttonByText(host, 'Remove')).toBeUndefined()
      expect(buttonByText(host, 'Stop')).toBeUndefined()
      expect(host.querySelector('[data-run-menu]')).toBeNull()
      expect(host.querySelector('.conversation')).toBeNull()
      expect(host.querySelector('.state-label')?.textContent?.trim()).toBe('Destroyed')
      const restore = buttonByText(host, 'Restore')
      expect(restore).not.toBeUndefined()
      restore?.click()
      expect(actions).toEqual(['restore'])
    })
  })
})
