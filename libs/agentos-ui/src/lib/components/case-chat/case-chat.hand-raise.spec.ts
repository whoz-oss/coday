import { JsonPipe, NgTemplateOutlet } from '@angular/common'
import { HttpClient, HttpErrorResponse } from '@angular/common/http'
import { NO_ERRORS_SCHEMA, signal, WritableSignal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute } from '@angular/router'
import {
  ActorRoleEnum,
  Case,
  Configuration,
  MemberItem,
  MessageEvent as CaseMessageEvent,
  RunCostControllerService,
  UsageConfigurationControllerService,
  UsageRecordControllerService,
  User,
  VoiceMessageControllerService,
} from '@whoz-oss/agentos-api-client'
import { of, Subject, throwError } from 'rxjs'
import { CostPipe } from '../../pipes/cost.pipe'
import { TokenCountPipe } from '../../pipes/token-count.pipe'
import { AiModelStateService } from '../../services/ai-model-state.service'
import { CaseHandRaise, CaseInvitedAgent } from '../../services/case-agent-room.models'
import { CaseGitChangesStateService } from '../../services/case-git-changes-state.service'
import { CaseMemberStateService } from '../../services/case-member-state.service'
import { CaseStateService } from '../../services/case-state.service'
import { DefaultAgentStateService } from '../../services/default-agent-state.service'
import { ExchangeStateService } from '../../services/exchange-state.service'
import { PromptStateService } from '../../services/prompt-state.service'
import { USER_PREFERENCES_PORT } from '../../services/user-preferences.service'
import { UserStateService } from '../../services/user-state.service'
import { CaseChatComponent } from './case-chat.component'
import { ComposerStatusComponent } from '../composer-status/composer-status.component'

const CASE_ID = 'c-1'
const ME = 'u-0'

const totals = {
  recordCount: 1,
  inputTokens: 100,
  outputTokens: 50,
  cacheReadTokens: 0,
  cacheWriteTokens: 0,
  totalTokens: 150,
  cost: 12,
  unknownCostCount: 0,
}

const architect: CaseInvitedAgent = { name: 'Architect', description: 'Reviews the design' }
const qaArchitect: CaseInvitedAgent = { name: 'QA-Architect', description: 'Looks for test gaps' }

const hand = (agentName = 'QA-Architect', reason = 'The retry path is untested'): CaseHandRaise => ({
  agentName,
  reason,
  raisedAt: '2026-01-01T10:00:00Z',
})

const member = (id: string, guest = false): MemberItem =>
  ({ id, email: `${id}@example.com`, role: guest ? 'MEMBER' : 'ADMIN', guest }) as MemberItem

/**
 * The room of a case: the agents invited as silent observers, the hands they raise, and the floor a person gives them.
 *
 * Like case-chat.cost-pause.spec.ts, this spec renders the REAL chat template, with the REAL room service on a mocked
 * HttpClient, so that it sees which endpoints are hit. Only the heavy children that need their own providers (drawer,
 * exchange shell, autocompletes, recorder...) are dropped, as unknown elements that keep their projected content.
 */
describe('CaseChatComponent — agent room and raised hands (rendered)', () => {
  let fixture: ComponentFixture<CaseChatComponent>
  let http: { get: jest.Mock; post: jest.Mock; put: jest.Mock; delete: jest.Mock }
  let invitedAgents: CaseInvitedAgent[]
  let members: MemberItem[]
  let currentUser: ReturnType<typeof signal<User | null>>
  /** The default agent of the namespace the stand-in service answers with. */
  let defaultAgent: string | null
  /** Whether the user holds Case WRITE: what the chat reads as `canAttach`. A plain member does not. */
  let canWriteCase: WritableSignal<boolean>
  /** One fake stream per EventSource the chat opened, in order: a change of mode reopens it. */
  let sources: Array<EventTarget & { close: jest.Mock; onerror: unknown; readyState: number }>
  let originalEventSource: typeof EventSource
  let consoleError: jest.SpyInstance

  beforeEach(() => {
    // A reply draft stored by another test would fill the composer (#1812).
    localStorage.clear()
    invitedAgents = [architect, qaArchitect]
    members = [member(ME)]
    currentUser = signal<User | null>({ id: ME } as User)
    canWriteCase = signal(true)
    defaultAgent = null
    sources = []
    consoleError = jest.spyOn(console, 'error').mockImplementation(() => undefined)
    http = {
      get: jest.fn((url: string) => of(url.endsWith('/agents') ? invitedAgents : {})),
      post: jest.fn().mockReturnValue(of(undefined)),
      put: jest.fn(),
      delete: jest.fn().mockReturnValue(of(undefined)),
    }

    originalEventSource = globalThis.EventSource
    globalThis.EventSource = jest.fn(() => {
      const source = Object.assign(new EventTarget(), { close: jest.fn(), onerror: null, readyState: 0 })
      sources.push(source)
      return source
    }) as unknown as typeof EventSource

    TestBed.configureTestingModule({
      providers: [
        { provide: HttpClient, useValue: http },
        { provide: Configuration, useValue: { basePath: '' } },
        {
          provide: ActivatedRoute,
          useValue: { snapshot: { queryParams: { case: CASE_ID, ns: 'ns-1' } }, queryParams: of({}) },
        },
        {
          provide: ExchangeStateService,
          useValue: {
            uploadFile: jest.fn(),
            canWriteCase,
            canWriteNamespace: signal(false),
            fileCount: signal(0),
            refreshManifest: jest.fn(),
            refreshCase: jest.fn(),
            refreshNamespace: jest.fn(),
          },
        },
        {
          provide: CaseStateService,
          useValue: {
            cases: signal<Case[]>([]),
            addCase: jest.fn(),
            updateCaseTitle: jest.fn(),
            updateCaseStatus: jest.fn(),
            notifyAgentMessageEvent: jest.fn(),
            setReasoningEffort: jest.fn().mockReturnValue(of({})),
            agentMessageEvent$: new Subject<CaseMessageEvent>().asObservable(),
            refreshCaseThreshold: jest.fn(),
          },
        },
        { provide: PromptStateService, useValue: { listEffective: jest.fn().mockReturnValue(of([])) } },
        { provide: DefaultAgentStateService, useValue: { resolve: jest.fn(() => of(defaultAgent)) } },
        {
          provide: AiModelStateService,
          useValue: {
            listAvailable: jest.fn().mockReturnValue(of([])),
            listProvidersOf: jest.fn().mockReturnValue(of([])),
          },
        },
        { provide: CaseMemberStateService, useValue: { listMembers: jest.fn(() => of(members)) } },
        { provide: UserStateService, useValue: { currentUser } },
        {
          provide: USER_PREFERENCES_PORT,
          useValue: {
            shouldSend: jest.fn().mockReturnValue(false),
            composerHint: () => 'hint',
            showTechnical: signal(false),
            showUsage: signal(true),
            setShowUsage: jest.fn(),
            enterKeyBehavior: signal('send'),
          },
        },
        {
          provide: VoiceMessageControllerService,
          useValue: { capabilityVoiceMessage: jest.fn().mockReturnValue(of({ available: false })) },
        },
        {
          provide: UsageConfigurationControllerService,
          useValue: { getUsageConfiguration: jest.fn().mockReturnValue(of({ enabled: false })) },
        },
        { provide: RunCostControllerService, useValue: { getRunCost: jest.fn(() => of()) } },
        {
          provide: UsageRecordControllerService,
          useValue: { aggregateByCaseTreeUsageRecord: jest.fn().mockReturnValue(of(totals)) },
        },
      ],
    })
    // The Files button counts the changes of the Git workspace: not what this spec is about, and no real request.
    TestBed.overrideComponent(CaseChatComponent, {
      remove: { providers: [CaseGitChangesStateService] },
      add: {
        providers: [
          { provide: CaseGitChangesStateService, useValue: { count: signal<number | null>(null), bind: jest.fn() } },
        ],
      },
    })
    TestBed.overrideComponent(CaseChatComponent, {
      set: {
        imports: [NgTemplateOutlet, JsonPipe, CostPipe, TokenCountPipe, ComposerStatusComponent],
        schemas: [NO_ERRORS_SCHEMA],
      },
    })
  })

  afterEach(() => {
    consoleError.mockRestore()
    TestBed.resetTestingModule()
    globalThis.EventSource = originalEventSource
  })

  /** Lets the effects, the renders and the after-render hooks of the chat run. */
  async function settle(): Promise<void> {
    for (let pass = 0; pass < 3; pass++) {
      fixture.detectChanges()
      await fixture.whenStable()
    }
  }

  async function openChat(): Promise<void> {
    fixture = TestBed.createComponent(CaseChatComponent)
    await settle()
  }

  /** The server pushes the whole list of the hands up on the stream the chat has open now. */
  async function pushHands(hands: CaseHandRaise[]): Promise<void> {
    sources[sources.length - 1]!.dispatchEvent(
      new MessageEvent('case-hand-raises', { data: JSON.stringify({ handRaises: hands }) })
    )
    await settle()
  }

  const root = () => fixture.nativeElement as HTMLElement
  const component = () => fixture.componentInstance
  const text = (el: Element | null | undefined): string => (el?.textContent ?? '').replace(/\s+/g, ' ').trim()
  const banner = () => root().querySelector<HTMLElement>('.case-chat__hands')
  const hands = () => Array.from(root().querySelectorAll<HTMLElement>('.case-chat__hand'))
  const giveFloorButton = () =>
    Array.from(root().querySelectorAll<HTMLButtonElement>('.case-chat__hand-action')).find((button) =>
      text(button).includes('Give the floor')
    )
  const dismissButton = () => root().querySelector<HTMLButtonElement>('.case-chat__hand-dismiss')
  const lastStreamUrl = () => (globalThis.EventSource as unknown as jest.Mock).mock.calls.at(-1)?.[0] as string

  describe('the stream of a room', () => {
    it('is the collaborative one for a person alone with invited agents, which a solo case never gets', async () => {
      await openChat()

      expect(component()['teamChat']()).toBe(false)
      expect(component()['roomChat']()).toBe(true)
      expect(lastStreamUrl()).toBe('/api/cases/c-1/events?includePreviousEvents=true&collaborative=true')
      // The previous stream was closed when the agents were read: nothing stays open twice.
      expect(sources[0]!.close).toHaveBeenCalledTimes(1)
    })

    it('stays the plain stream, and the legacy solo mode, when nobody else and no agent is on the case', async () => {
      invitedAgents = []

      await openChat()

      expect(component()['roomChat']()).toBe(false)
      expect(lastStreamUrl()).toBe('/api/cases/c-1/events')
      expect(sources).toHaveLength(1)
    })

    it('is the collaborative one for a shared case, with or without agents', async () => {
      members = [member(ME), member('u-1')]
      invitedAgents = []

      await openChat()

      expect(lastStreamUrl()).toBe('/api/cases/c-1/events?includePreviousEvents=true&collaborative=true')
      expect(component()['teamChat']()).toBe(true)
    })

    it('reopens when the first agent is invited from the Participants panel, and back when the last one leaves', async () => {
      invitedAgents = []
      await openChat()
      expect(lastStreamUrl()).toBe('/api/cases/c-1/events')

      invitedAgents = [architect]
      component()['onMembersPanelClosed']()
      await settle()
      expect(lastStreamUrl()).toBe('/api/cases/c-1/events?includePreviousEvents=true&collaborative=true')

      invitedAgents = []
      component()['onMembersPanelClosed']()
      await settle()
      expect(lastStreamUrl()).toBe('/api/cases/c-1/events')
    })

    it('forgets the hands of a case that is no longer a room', async () => {
      await openChat()
      await pushHands([hand()])
      expect(hands()).toHaveLength(1)

      invitedAgents = []
      component()['onMembersPanelClosed']()
      await settle()

      expect(hands()).toHaveLength(0)
    })
  })

  describe('messages of a room', () => {
    it('sends a plain message to the room (HUMAN), so that the invited agents listen instead of answering', async () => {
      await openChat()
      component()['inputValue'].set('The retry is idempotent, right?')

      await component()['submit']()

      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
        content: 'The retry is idempotent, right?',
        userId: 'default-user',
        mode: 'HUMAN',
      })
      expect(component()['isRunning']()).toBe(false)
    })

    it('sends a plain message to the agent of the namespace by default once one is known', async () => {
      defaultAgent = 'Coday'
      await openChat()
      component()['inputValue'].set('The retry is idempotent, right?')

      await component()['submit']()

      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
        content: 'The retry is idempotent, right?',
        userId: 'default-user',
        mode: 'AGENT',
        agentName: 'Coday',
      })
      expect(component()['isRunning']()).toBe(true)
    })

    it('calls an invited agent typed by hand, without picking it in the suggestions', async () => {
      await openChat()
      component()['inputValue'].set('@Architect what do you think?')

      expect(component()['recipient']()).toEqual({ kind: 'agent', agentName: 'Architect', source: 'mention' })
      await component()['submit']()

      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
        content: '@Architect what do you think?',
        userId: 'default-user',
        mode: 'AGENT',
        agentName: 'Architect',
      })
      expect(component()['isRunning']()).toBe(true)
    })

    it('does not take an agent that is not invited, nor a mention in the middle of the text, for an address', async () => {
      await openChat()

      component()['inputValue'].set('@Stranger hello')
      expect(component()['recipient']()).toEqual({ kind: 'team', reason: 'unknown-mention' })
      component()['inputValue'].set('hello @Architect')
      expect(component()['recipient']()).toEqual({ kind: 'team', reason: 'no-agent' })
    })

    it('keeps the legacy solo send, with no mode at all, when the case has no room', async () => {
      invitedAgents = []
      await openChat()
      component()['inputValue'].set('hello')

      await component()['submit']()

      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', { content: 'hello', userId: 'default-user' })
    })

    it('says in the header the agents invited into the case, opening the Participants panel', async () => {
      await openChat()

      expect(component()['roomChat']()).toBe(true)
      const chip = root().querySelector<HTMLButtonElement>('.case-chat__header-agents')!
      expect(chip.title).toBe('Invited agents: Architect, QA-Architect')
      expect(text(chip)).toContain('smart_toy')
      expect(text(chip)).toContain('2')
      // The conversation mode is no longer a chip of the header.
      expect(root().querySelector('.case-chat__header-mode')).toBeNull()

      chip.click()

      expect(component()['drawerPanel']()).toBe('members')
      expect(component()['exchangeOpen']()).toBe(true)
    })

    it('shows no agents chip without invited agents, and never a mode chip', async () => {
      invitedAgents = []

      await openChat()

      expect(root().querySelector('.case-chat__header-agents')).toBeNull()
      expect(root().querySelector('.case-chat__header-mode')).toBeNull()
    })

    it('gives a guest the chip as information only: it opens nothing', async () => {
      members = [member(ME, true), member('u-1')]

      await openChat()

      const chip = root().querySelector<HTMLButtonElement>('.case-chat__header-agents')!
      expect(chip.disabled).toBe(true)
    })
  })

  describe('the hands raised', () => {
    it('shows nothing until an agent raises its hand', async () => {
      await openChat()

      expect(banner()).toBeNull()

      await pushHands([])
      expect(banner()).toBeNull()
    })

    it('shows each hand in a bar above the composer, with the agent and its reason', async () => {
      await openChat()

      await pushHands([
        hand('QA-Architect', 'The retry path is untested'),
        hand('Architect', 'This breaks the contract'),
      ])

      const bar = banner()!
      expect(hands()).toHaveLength(2)
      expect(text(hands()[0])).toContain('pan_tool')
      expect(text(hands()[0])).toContain('QA-Architect — The retry path is untested')
      expect(text(hands()[1])).toContain('Architect — This breaks the contract')
      // Above the composer, not in the timeline.
      const composer = root().querySelector('.case-chat__composer')!
      expect(bar.compareDocumentPosition(composer) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
      expect(root().querySelector('.case-chat__messages')!.contains(bar)).toBe(false)
    })

    it('takes each frame for the whole list: a hand lowered on the server leaves the bar', async () => {
      await openChat()
      await pushHands([hand('QA-Architect'), hand('Architect')])

      await pushHands([hand('Architect')])
      expect(hands().map((h) => text(h.querySelector('.case-chat__hand-agent')))).toEqual(['Architect'])

      await pushHands([])
      expect(banner()).toBeNull()
    })

    it('ignores a frame it cannot read, and keeps the hands it had', async () => {
      const warn = jest.spyOn(console, 'warn').mockImplementation(() => undefined)
      await openChat()
      await pushHands([hand()])

      sources[sources.length - 1]!.dispatchEvent(new MessageEvent('case-hand-raises', { data: 'not json' }))
      await settle()

      expect(hands()).toHaveLength(1)
      expect(warn).toHaveBeenCalled()
      warn.mockRestore()
    })

    it('forgets the hands when the stream drops, the next one starts with a snapshot', async () => {
      await openChat()
      await pushHands([hand()])
      ;(sources[sources.length - 1]!.onerror as () => void)()
      await settle()

      expect(banner()).toBeNull()
    })

    it('forgets the hands on a case switch', async () => {
      await openChat()
      await pushHands([hand()])

      component()['reinitialise']()
      await settle()

      expect(banner()).toBeNull()
    })
  })

  describe('giving the floor', () => {
    it('posts to the yield-floor of the agent, and shows the case running, the hand staying until the next frame', async () => {
      await openChat()
      await pushHands([hand('QA-Architect')])

      giveFloorButton()!.click()
      await settle()

      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/hand-raises/QA-Architect/yield-floor', {})
      expect(component()['isRunning']()).toBe(true)
      expect(component()['streamingText']()).toBe('')
      expect(component()['yieldingFloorAgent']()).toBeNull()
      expect(hands()).toHaveLength(1)

      // The server lowers the hand once the turn is admitted.
      await pushHands([])
      expect(banner()).toBeNull()
    })

    it('is disabled while a turn runs, says to wait, and posts nothing', async () => {
      await openChat()
      await pushHands([hand()])
      component()['isRunning'].set(true)
      await settle()

      const button = giveFloorButton()!
      expect(button.disabled).toBe(true)
      expect(button.title).toBe('Wait for the current turn to finish')
      button.click()
      component()['yieldFloor'](hand())

      expect(http.post).not.toHaveBeenCalled()
    })

    it('is disabled once the case has ended', async () => {
      await openChat()
      await pushHands([hand()])
      component()['_sseStatus'].set('KILLED')
      await settle()

      expect(giveFloorButton()!.disabled).toBe(true)
    })

    it('gives the floor once while the request is in flight: every button waits for it', async () => {
      await openChat()
      await pushHands([hand('QA-Architect'), hand('Architect')])
      const pending = new Subject<void>()
      http.post.mockReturnValueOnce(pending)

      giveFloorButton()!.click()
      // Nobody is running yet according to the stream, but the floor is being given.
      component()['isRunning'].set(false)
      await settle()

      expect(component()['yieldingFloorAgent']()).toBe('QA-Architect')
      expect(
        Array.from(root().querySelectorAll<HTMLButtonElement>('.case-chat__hand-action')).map((b) => b.disabled)
      ).toEqual([true, true])
      component()['yieldFloor'](hand('Architect'))
      expect(http.post).toHaveBeenCalledTimes(1)

      pending.complete()
      await settle()
      expect(component()['yieldingFloorAgent']()).toBeNull()
    })

    it('says why on a 409, gives the composer back, and leaves the hand up', async () => {
      await openChat()
      await pushHands([hand()])
      // What the server answers when a turn is already active.
      http.post.mockReturnValueOnce(throwError(() => new HttpErrorResponse({ status: 409 })))

      giveFloorButton()!.click()
      await settle()

      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/hand-raises/QA-Architect/yield-floor', {})
      expect(component()['isRunning']()).toBe(false)
      expect(component()['yieldingFloorAgent']()).toBeNull()
      expect(component()['sendError']()).toContain('already running')
      expect(root().querySelector('agentos-composer-status [role="alert"]')?.textContent).toContain('already running')
      // A refusal of the floor is not a failed send: there is nothing to resubmit.
      expect(root().querySelector('agentos-composer-status button')).toBeNull()
      expect(hands()).toHaveLength(1)
      expect(giveFloorButton()!.disabled).toBe(false)
    })

    it('keeps the case running after a refusal when the log says that it runs', async () => {
      await openChat()
      await pushHands([hand()])
      component()['events'].set([
        { id: 'run', type: 'AgentRunningEvent', agentName: 'Dev', timestamp: '2026-01-01T00:00:00Z' } as never,
      ])
      http.post.mockReturnValueOnce(throwError(() => new HttpErrorResponse({ status: 409 })))

      component()['yieldFloor'](hand())

      expect(component()['isRunning']()).toBe(true)
    })
  })

  describe('dismissing a hand', () => {
    it('deletes the hand of the agent and removes it from the bar at once, before the server answers', async () => {
      await openChat()
      await pushHands([hand('QA-Architect'), hand('Architect')])
      const pending = new Subject<void>()
      http.delete.mockReturnValueOnce(pending)

      dismissButton()!.click()
      await settle()

      expect(http.delete).toHaveBeenCalledWith('/api/cases/c-1/hand-raises/QA-Architect')
      expect(hands().map((h) => text(h.querySelector('.case-chat__hand-agent')))).toEqual(['Architect'])
      expect(http.post).not.toHaveBeenCalled()
      expect(component()['isRunning']()).toBe(false)
    })

    it('puts the hand back, in its place, and says so when the server refuses', async () => {
      await openChat()
      await pushHands([hand('QA-Architect'), { ...hand('Architect'), raisedAt: '2026-01-01T10:05:00Z' }])
      const pending = new Subject<void>()
      http.delete.mockReturnValueOnce(pending)

      dismissButton()!.click()
      await settle()
      expect(hands()).toHaveLength(1)
      pending.error(new HttpErrorResponse({ status: 500 }))
      await settle()

      expect(hands().map((h) => text(h.querySelector('.case-chat__hand-agent')))).toEqual(['QA-Architect', 'Architect'])
      expect(component()['sendError']()).toContain('could not be dismissed')
    })

    it('stays available while a turn runs: dismissing starts nothing', async () => {
      await openChat()
      await pushHands([hand()])
      component()['isRunning'].set(true)
      await settle()

      expect(dismissButton()!.disabled).toBe(false)
    })
  })

  describe('as a member without Case WRITE', () => {
    beforeEach(() => {
      canWriteCase.set(false)
      members = [{ id: ME, email: `${ME}@example.com`, role: 'MEMBER', guest: false } as MemberItem, member('u-1')]
    })

    it('sees the hands but has neither Give the floor nor Dismiss: the server would answer 403', async () => {
      await openChat()

      await pushHands([hand()])

      expect(component()['isGuest']()).toBe(false)
      expect(component()['canManageRoom']()).toBe(false)
      expect(hands()).toHaveLength(1)
      expect(giveFloorButton()).toBeUndefined()
      expect(dismissButton()).toBeNull()
    })

    it('cannot give the floor nor dismiss through the handlers either', async () => {
      await openChat()
      await pushHands([hand()])

      component()['yieldFloor'](hand())
      component()['dismissHandRaise'](hand())

      expect(http.post).not.toHaveBeenCalled()
      expect(http.delete).not.toHaveBeenCalled()
      expect(hands()).toHaveLength(1)
    })

    it('can still talk to the room: posting a message is a Case READ right', async () => {
      await openChat()
      component()['inputValue'].set('The retry is idempotent, right?')

      await component()['submit']()

      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
        content: 'The retry is idempotent, right?',
        userId: 'default-user',
        mode: 'HUMAN',
      })
    })

    it('manages the room again once the case can be written', async () => {
      await openChat()
      await pushHands([hand()])
      expect(giveFloorButton()).toBeUndefined()

      canWriteCase.set(true)
      await settle()

      expect(component()['canManageRoom']()).toBe(true)
      expect(giveFloorButton()).toBeDefined()
      expect(dismissButton()).not.toBeNull()
    })
  })

  describe('as a guest', () => {
    beforeEach(() => {
      members = [member(ME, true), member('u-1')]
    })

    it('sees the hands but has neither Give the floor nor Dismiss', async () => {
      await openChat()

      await pushHands([hand()])

      expect(component()['isGuest']()).toBe(true)
      expect(hands()).toHaveLength(1)
      expect(text(hands()[0])).toContain('QA-Architect — The retry path is untested')
      expect(giveFloorButton()).toBeUndefined()
      expect(dismissButton()).toBeNull()
    })

    it('cannot give the floor nor dismiss through the handlers either', async () => {
      await openChat()
      await pushHands([hand()])

      component()['yieldFloor'](hand())
      component()['dismissHandRaise'](hand())

      expect(http.post).not.toHaveBeenCalled()
      expect(http.delete).not.toHaveBeenCalled()
      expect(hands()).toHaveLength(1)
    })

    it('never addresses an agent, an invited one typed by hand included', async () => {
      await openChat()
      component()['inputValue'].set('@Architect hello')

      expect(component()['recipient']()).toEqual({ kind: 'team', reason: 'locked' })
    })
  })

  describe('the message that gave the floor, in the timeline', () => {
    const floorMessage = (actorId: string, invitedBy?: string): CaseMessageEvent =>
      ({
        id: 'm-floor',
        type: 'MessageEvent',
        caseId: CASE_ID,
        namespaceId: 'ns-1',
        timestamp: '2026-01-01T10:00:00Z',
        metadata: { id: '', created: '', modified: '', removed: false },
        startsAgentTurn: true,
        actor: { id: actorId, role: ActorRoleEnum.USER, displayName: 'Benjamin' },
        content: [{ type: 'Text', content: '@QA-Architect Raise-hand point: The retry path is untested' }],
        sessionContext: {
          handRaise: {
            agentName: 'QA-Architect',
            reason: 'The retry path is untested',
            ...(invitedBy ? { invitedBy } : {}),
            instructions: 'You raised your hand...',
          },
        },
      }) as unknown as CaseMessageEvent

    const ordinaryMessage = (): CaseMessageEvent =>
      ({
        ...floorMessage(ME),
        id: 'm-plain',
        content: [{ type: 'Text', content: 'a plain question' }],
        sessionContext: undefined,
      }) as unknown as CaseMessageEvent

    const marker = () => root().querySelector<HTMLElement>('.case-chat__handoff')

    it('is a compact marker of the room, not a user bubble with its own buttons', async () => {
      await openChat()

      component()['events'].set([floorMessage(ME, 'Benjamin')])
      await settle()

      expect(text(marker())).toContain('pan_tool')
      expect(text(marker())).toContain('You gave the floor to QA-Architect — The retry path is untested')
      expect(root().querySelector('.case-chat__bubble')).toBeNull()
      expect(root().querySelector('agentos-message-actions')).toBeNull()
      expect(root().textContent).not.toContain('Raise-hand point')
    })

    it('names the person who gave the floor when it is not the reader', async () => {
      await openChat()

      component()['events'].set([floorMessage('u-1', 'Benjamin')])
      await settle()

      expect(text(marker())).toContain('Benjamin gave the floor to QA-Architect')
    })

    it('names the person who wrote the message, as the event itself says, not what the context claims', async () => {
      await openChat()
      const forged = floorMessage('u-1', 'Somebody else')

      component()['events'].set([forged])
      await settle()

      expect(text(marker())).toContain('Benjamin gave the floor to QA-Architect')
      expect(text(marker())).not.toContain('Somebody else')
    })

    it('shows a passive message to the room that carries the same context as the plain message it is', async () => {
      await openChat()
      const passive = { ...floorMessage(ME, 'Benjamin'), startsAgentTurn: false } as CaseMessageEvent

      component()['events'].set([passive])
      await settle()

      expect(marker()).toBeNull()
      expect(root().querySelectorAll('.case-chat__bubble')).toHaveLength(1)
      expect(component()['isHandoffMessage'](passive)).toBe(false)
    })

    it('offers neither the pencil, nor the reload, nor the rewind on it, whoever looks', async () => {
      await openChat()
      const floor = floorMessage(ME, 'Benjamin')

      expect(component()['isHandoffMessage'](floor)).toBe(true)
      expect(component()['hasMessageActions'](floor)).toBe(false)
      expect(component()['canEditMessage'](floor)).toBe(false)
      expect(component()['canRewindMessage'](floor)).toBe(false)
      // And still on an ordinary message of the same author.
      expect(component()['isHandoffMessage'](ordinaryMessage())).toBe(false)
      expect(component()['hasMessageActions'](ordinaryMessage())).toBe(true)
      expect(component()['canEditMessage'](ordinaryMessage())).toBe(true)
    })

    it('leaves the messages around it as bubbles, each speaker starting its own group', async () => {
      await openChat()

      component()['events'].set([
        ordinaryMessage(),
        floorMessage(ME, 'Benjamin'),
        { ...ordinaryMessage(), id: 'm-after' },
      ])
      await settle()

      expect(root().querySelectorAll('.case-chat__bubble')).toHaveLength(2)
      expect(root().querySelectorAll('.case-chat__handoff')).toHaveLength(1)
      const kinds = component()
        ['timeline']()
        .map((item) => item.kind)
      expect(kinds).toEqual(['message', 'handoff', 'message'])
      // The message after the marker opens a group of its own: its author is named again.
      const after = component()['timeline']()[2]
      expect(after?.kind === 'message' && after.isFirstInGroup).toBe(true)
    })

    it('does not make a marker of a message whose handRaise has no agent or no reason', async () => {
      await openChat()
      const broken = {
        ...floorMessage(ME),
        sessionContext: { handRaise: { reason: 'no agent' } },
      } as unknown as CaseMessageEvent

      component()['events'].set([broken])
      await settle()

      expect(marker()).toBeNull()
      expect(root().querySelectorAll('.case-chat__bubble')).toHaveLength(1)
    })
  })
})
