import { HttpClient, HttpErrorResponse } from '@angular/common/http'
import { BreakpointObserver } from '@angular/cdk/layout'
import {
  ApplicationRef,
  Component,
  ComponentRef,
  createComponent,
  EnvironmentInjector,
  input,
  model,
  output,
  Signal,
  signal,
  WritableSignal,
} from '@angular/core'
import { fakeAsync, TestBed, tick } from '@angular/core/testing'
import { ActivatedRoute, Router } from '@angular/router'
import {
  ActorRoleEnum,
  AgentConfig,
  AgentFinishedEvent,
  AgentRunningEvent,
  AnswerEvent,
  Case,
  CaseDebugExportService,
  CaseStatusEnum,
  Configuration,
  ExchangeFileEntryScopeEnum,
  MemberItem,
  MessageEvent as CaseMessageEvent,
  NamespaceEffectiveSettingsControllerService,
  QuestionEvent,
  QuestionEventQuestionTypeEnum,
  ReasoningEffort,
  ToolRequestEvent,
  ToolResponseEvent,
  ThinkingEvent,
  UsageConfigurationControllerService,
  User,
  VoiceMessageControllerService,
  WarnEvent,
} from '@whoz-oss/agentos-api-client'
import { BehaviorSubject, of, Observable, Subject, throwError } from 'rxjs'
import { CaseStateService } from '../../services/case-state.service'
import { ProjectStateService } from '../../services/project-state.service'
import { CaseTitle, CaseTitleStateService } from '../../services/case-title-state.service'
import { CaseMemberStateService } from '../../services/case-member-state.service'
import { CaseRunCostStateService } from '../../services/case-run-cost-state.service'
import { CaseGitChangesStateService } from '../../services/case-git-changes-state.service'
import { AiModelStateService } from '../../services/ai-model-state.service'
import {
  EFFECTIVE_SETTINGS_DEBOUNCE_MS,
  EffectiveSettingsQuery,
  EffectiveSettingsStateService,
} from '../../services/effective-settings-state.service'
import { VoiceCapabilityStateService } from '../../services/voice-capability-state.service'
import { VOICE_MEDIA_PORT } from '../voice-recorder/voice-media.port'
import { VoiceRecorderService } from '../voice-recorder/voice-recorder.service'
import { VOICE_ERRORS } from '../voice-recorder/voice-recorder.utils'
import { ExchangeFileRef, ExchangeStateService } from '../../services/exchange-state.service'
import { ExchangeSelectionRequestService } from '../../services/exchange-selection-request.service'
import { proposalInstructions } from '../exchange-content-viewer/exchange-selection-message'
import { PromptStateService } from '../../services/prompt-state.service'
import { USER_PREFERENCES_PORT } from '../../services/user-preferences.service'
import { UserStateService } from '../../services/user-state.service'
import { ComposerAttachmentsService } from '../composer-attachments/composer-attachments.service'
import { ComposerAutocompleteService } from '../composer-autocomplete/composer-autocomplete.service'
import { filterMemberMentions } from '../composer-autocomplete/member-mention'
import { EFFORT_OPTIONS } from '../composer-autocomplete/effort-command'
import { AGENT_MODEL_CHOICE } from '../composer-autocomplete/model-command'
import { SideQuestionApiService } from '../../services/side-question-api.service'
import { UnsentDraftService } from '../../services/unsent-draft.service'
import { COMPOSER_DRAFT_KEY_PREFIX } from '../../services/composer-draft.service'
import { COMPOSER_SETTINGS_KEY_PREFIX } from '../../services/composer-settings.service'
import { ConfirmDialogComponent, DrawerComponent, KebabMenuComponent } from '@whoz-oss/design-system'
import { ExchangeShellComponent } from '../exchange-shell/exchange-shell.component'
import { CaseUsageComponent } from '../case-usage/case-usage.component'
import { CaseMembersComponent } from '../case-members/case-members.component'
import { ComposerAttachmentsComponent } from '../composer-attachments/composer-attachments.component'
import { VoiceRecorderComponent } from '../voice-recorder/voice-recorder.component'
import { REWIND_TOOLTIP } from '../message-actions/message-actions.component'
import { hueOf } from './case-presence'
import { CaseChatComponent } from './case-chat.component'

/* eslint-disable @angular-eslint/component-selector -- the stubs keep the selector of the element they stand in for */

/*
 * Stand-ins for the parts of the chat around the timeline, used by the few tests that render the template: the
 * drawer (Material sidenav and breakpoints), the panels that call their own APIs (files, usage), and the composer
 * pieces. They declare the inputs and outputs the chat binds, nothing else. The timeline and the actions bar under
 * each bubble stay real: they are what those tests are about.
 */
// The stubs below replace design-system components, so they keep the `ds-` selector the chat template uses.
@Component({
  // eslint-disable-next-line @angular-eslint/component-selector
  selector: 'ds-drawer',
  template: '<ng-content select="[dsDrawerSide]" /><ng-content select="[dsDrawerContent]" />',
})
class StubDrawerComponent {
  readonly open = model(false)
  readonly position = input('start')
  readonly drawerWidth = input('')
  readonly mobileFullWidth = input(false)
  readonly resizable = input(false)
  readonly widthChange = output<number>()
}

@Component({ selector: 'agentos-exchange-shell', template: '' })
class StubExchangeShellComponent {
  readonly active = input(false)
  readonly selectable = input(false)
  readonly referenced = input<unknown[]>([])
  readonly openRequest = input<unknown>(null)
  readonly referenceToggled = output<unknown>()
  readonly closeRequested = output<void>()
}

@Component({ selector: 'agentos-case-usage', template: '' })
class StubCaseUsageComponent {
  readonly caseId = input('')
  readonly canWrite = input(false)
  readonly running = input(false)
  readonly context = input<unknown>(null)
}

// eslint-disable-next-line @angular-eslint/component-selector
@Component({ selector: 'ds-kebab-menu', template: '' })
class StubKebabMenuComponent {
  readonly items = input<unknown[]>([])
  readonly itemSelected = output<string>()
}

// eslint-disable-next-line @angular-eslint/component-selector
@Component({ selector: 'ds-confirm-dialog', template: '' })
class StubConfirmDialogComponent {
  /** The dialogs created since a test cleared the list, so that a test can drive the one it is about. */
  static readonly instances: StubConfirmDialogComponent[] = []
  readonly open = input(false)
  readonly title = input('')
  readonly message = input('')
  readonly confirmLabel = input('')
  readonly cancelLabel = input('')
  readonly destructive = input(false)
  readonly confirmed = output<void>()
  readonly cancelled = output<void>()

  constructor() {
    StubConfirmDialogComponent.instances.push(this)
  }
}

@Component({ selector: 'agentos-composer-attachments', template: '' })
class StubComposerAttachmentsComponent {
  readonly attachments = input<unknown[]>([])
  readonly references = input<unknown[]>([])
  readonly namespaceBadge = input(false)
  readonly limitError = input<string | null>(null)
  readonly disabled = input(false)
  readonly referencesOpenable = input(false)
  readonly removed = output<string>()
  readonly referenceRemoved = output<unknown>()
  readonly referenceOpened = output<unknown>()
  readonly filesSelected = output<File[]>()
  openPicker(): void {
    // Nothing to open in a test.
  }
}

@Component({ selector: 'agentos-voice-recorder', template: '' })
class StubVoiceRecorderComponent {
  readonly state = input<unknown>(null)
  readonly elapsedMs = input(0)
  readonly error = input<string | null>(null)
  readonly sendKey = input('')
  readonly keyPressed = output<KeyboardEvent>()
}

/** The share panel, which has its own spec: here it only has to be shown, or not. */
@Component({ selector: 'agentos-case-members', template: '' })
class StubCaseMembersComponent {
  readonly caseId = input('')
  readonly namespaceId = input('')
  readonly closeRequested = output<void>()
}

/* eslint-enable @angular-eslint/component-selector */

/**
 * The component is created WITHOUT rendering (no attachView / detectChanges): ngOnInit never
 * runs, so no SSE connection is opened and the template tree (drawer, exchange shell) stays
 * out of the picture. The submit orchestration is exercised directly on the instance; the
 * component-provided ComposerAttachmentsService is the real one, backed by the mocked
 * ExchangeStateService.
 */
describe('CaseChatComponent — submit with attachments', () => {
  let http: { post: jest.Mock; get: jest.Mock; delete: jest.Mock }
  let exchangeState: {
    uploadFile: jest.Mock
    canWriteCase: ReturnType<typeof signal<boolean>>
    canWriteNamespace: ReturnType<typeof signal<boolean>>
    fileCount: ReturnType<typeof signal<number>>
    refreshManifest: jest.Mock
    refreshCase: jest.Mock
    refreshNamespace: jest.Mock
    deleteFile: jest.Mock
  }
  let calls: string[]
  /** Stand-in of the changed-files count of the Files button: the real one reads the Git workspace of the case. */
  let gitChanges: { count: WritableSignal<number | null>; bind: jest.Mock }
  let showTechnical: ReturnType<typeof signal<boolean>>
  /** The usage strip preference the chat reads, and the setter the menu calls. */
  let showUsage: WritableSignal<boolean>
  let setShowUsage: jest.Mock
  let aiModels: { listAvailable: jest.Mock; listProvidersOf: jest.Mock }
  /** The query the chat asked the effective settings to follow: the stand-in keeps it for the tests to read. */
  let effectiveQuery: Signal<EffectiveSettingsQuery | null>
  /** Who the case is shared with: a case only its owner is on is a plain conversation, not a team chat. */
  let memberState: { listMembers: jest.Mock }
  /** Every chat created by [makeComponent], destroyed after each test. */
  const created: ComponentRef<CaseChatComponent>[] = []

  /** The case is shared with [people] persons in all (the owner included), as the members endpoint would say. */
  function shareCase(ref: ComponentRef<CaseChatComponent>, people = 2): void {
    ref.instance['applyMemberCount'](people)
  }

  function makeComponent(): ComponentRef<CaseChatComponent> {
    const environmentInjector = TestBed.inject(EnvironmentInjector)
    const ref = createComponent(CaseChatComponent, { environmentInjector })
    created.push(ref)
    return ref
  }

  function attachments(ref: ComponentRef<CaseChatComponent>): ComposerAttachmentsService {
    return ref.injector.get(ComposerAttachmentsService)
  }

  beforeEach(() => {
    // The reply drafts live in localStorage, which outlives a test: one test's draft must not fill the next composer.
    localStorage.clear()
    calls = []
    gitChanges = { count: signal<number | null>(null), bind: jest.fn() }
    showTechnical = signal(true)
    showUsage = signal(true)
    setShowUsage = jest.fn()
    aiModels = {
      listProvidersOf: jest.fn().mockReturnValue(of([])),
      listAvailable: jest.fn().mockReturnValue(
        of([
          { aiProviderId: 'p', apiModelName: 'claude-opus', alias: 'BIG', priority: 0 },
          { aiProviderId: 'p', apiModelName: 'claude-haiku', alias: 'SMALL', priority: 0 },
          { aiProviderId: 'p', apiModelName: 'whisper-1', alias: 'WHISPER', priority: 0 },
        ])
      ),
    }
    memberState = { listMembers: jest.fn().mockReturnValue(of([])) }
    http = {
      post: jest.fn().mockImplementation(() => {
        calls.push('post')
        return of({})
      }),
      // The case is probed when the stream dies; by default it is still there.
      get: jest.fn().mockImplementation(() => of({})),
      delete: jest.fn().mockImplementation(() => of(null)),
    }
    exchangeState = {
      uploadFile: jest.fn().mockImplementation(async () => {
        calls.push('upload')
        return { success: true }
      }),
      canWriteCase: signal(true),
      canWriteNamespace: signal(false),
      fileCount: signal(0),
      refreshManifest: jest.fn(),
      refreshCase: jest.fn(),
      refreshNamespace: jest.fn(),
      deleteFile: jest.fn().mockResolvedValue({ success: true }),
    }
    TestBed.configureTestingModule({
      providers: [
        { provide: HttpClient, useValue: http },
        { provide: Configuration, useValue: { basePath: '' } },
        {
          provide: ActivatedRoute,
          useValue: { snapshot: { queryParams: { case: 'c-1', ns: 'ns-1' } }, queryParams: of({}) },
        },
        { provide: ExchangeStateService, useValue: exchangeState },
        // The chat owns the run cost state, which reads the usage setting when it is created.
        {
          provide: UsageConfigurationControllerService,
          useValue: { getUsageConfiguration: jest.fn().mockReturnValue(of({ enabled: false })) },
        },
        {
          provide: CaseStateService,
          useValue: {
            cases: signal<import('@whoz-oss/agentos-api-client').Case[]>([]),
            addCase: jest.fn(),
            updateCaseTitle: jest.fn(),
            updateCaseStatus: jest.fn(),
            notifyAgentMessageEvent: jest.fn(),
          },
        },
        { provide: ProjectStateService, useValue: { projects: signal<Array<{ id: string; name: string }>>([]) } },
        { provide: AiModelStateService, useValue: aiModels },
        {
          provide: EffectiveSettingsStateService,
          useValue: {
            follow: jest.fn().mockImplementation((query: Signal<EffectiveSettingsQuery | null>) => {
              effectiveQuery = query
              return signal(null)
            }),
          },
        },
        { provide: CaseMemberStateService, useValue: memberState },
        {
          provide: VoiceMessageControllerService,
          useValue: { capabilityVoiceMessage: jest.fn().mockReturnValue(of({ available: false })) },
        },
        { provide: PromptStateService, useValue: { listEffective: jest.fn().mockReturnValue(of([])) } },
        { provide: UserStateService, useValue: { currentUser: signal<User | null>(null) } },
        {
          provide: USER_PREFERENCES_PORT,
          useValue: {
            shouldSend: jest.fn().mockReturnValue(false),
            composerHint: () => 'hint',
            showTechnical,
            showUsage,
            setShowUsage,
            enterKeyBehavior: signal('send'),
          },
        },
      ],
    })
    // The state is component-level: it is replaced on the component, not on the root injector.
    TestBed.overrideComponent(CaseChatComponent, {
      remove: { providers: [CaseGitChangesStateService] },
      add: { providers: [{ provide: CaseGitChangesStateService, useValue: gitChanges }] },
    })
  })

  afterEach(() => {
    // The `document:paste` host listener is registered when a component is created, rendered or not: a component left
    // alive by a test would keep receiving the pastes of the next ones.
    created.splice(0).forEach((ref) => ref.destroy())
    TestBed.resetTestingModule()
  })

  it('opts into live inactive-case SSE only for team discussion', () => {
    const original = globalThis.EventSource
    globalThis.EventSource = jest.fn(() =>
      Object.assign(new EventTarget(), { close: jest.fn() })
    ) as unknown as typeof EventSource
    const ref = makeComponent()
    try {
      ref.instance['connectSse']()
      expect(globalThis.EventSource).toHaveBeenLastCalledWith('/api/cases/c-1/events')
      shareCase(ref)
      ref.instance['connectSse']()
      expect(globalThis.EventSource).toHaveBeenLastCalledWith(
        '/api/cases/c-1/events?includePreviousEvents=true&collaborative=true'
      )
    } finally {
      ref.destroy()
      globalThis.EventSource = original
    }
  })

  describe('team chat follows who the case is shared with', () => {
    const people = (count: number): MemberItem[] =>
      Array.from({ length: count }, (_, i) => ({ id: `u-${i}` }) as MemberItem)

    /** Opens the chat on a case shared with [count] persons, the way the case shell does. */
    function openChat(count: number): { ref: ComponentRef<CaseChatComponent>; restore: () => void } {
      memberState.listMembers.mockReturnValue(of(people(count)))
      const original = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
      const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
      const ref = makeComponent()
      ref.instance.ngOnInit()
      return {
        ref,
        restore: () => {
          ref.destroy()
          globalThis.EventSource = original
          log.mockRestore()
        },
      }
    }

    it('is a plain conversation until the case is shared with someone else', () => {
      const { ref, restore } = openChat(1)
      try {
        expect(memberState.listMembers).toHaveBeenCalledWith('c-1')
        expect(ref.instance['teamChat']()).toBe(false)
        expect(globalThis.EventSource).toHaveBeenLastCalledWith('/api/cases/c-1/events')
      } finally {
        restore()
      }
    })

    it('is on, with no switch, as soon as one other person is on the case', () => {
      const { ref, restore } = openChat(2)
      try {
        expect(ref.instance['teamChat']()).toBe(true)
        // The collaborative stream, so that the messages of the others arrive live while the case is idle.
        expect(globalThis.EventSource).toHaveBeenLastCalledWith(
          '/api/cases/c-1/events?includePreviousEvents=true&collaborative=true'
        )
        // There is nothing left to toggle: the case menu keeps its destructive actions only.
        ref.instance['onCaseMenuAction']('team-chat')
        expect(ref.instance['teamChat']()).toBe(true)
      } finally {
        restore()
      }
    })

    it('reads the members again when the sharing panel closes, and follows the change', () => {
      const { ref, restore } = openChat(1)
      try {
        expect(ref.instance['teamChat']()).toBe(false)
        ref.instance['exchangeOpen'].set(true)
        memberState.listMembers.mockReturnValue(of(people(2)))

        ref.instance['onMembersPanelClosed']()

        expect(ref.instance['exchangeOpen']()).toBe(false)
        expect(ref.instance['teamChat']()).toBe(true)

        memberState.listMembers.mockReturnValue(of(people(1)))
        ref.instance['onMembersPanelClosed']()

        expect(ref.instance['teamChat']()).toBe(false)
        expect(globalThis.EventSource).toHaveBeenLastCalledWith('/api/cases/c-1/events')
      } finally {
        restore()
      }
    })

    it('ignores an answer about the case the chat has left', () => {
      const members = new Subject<MemberItem[]>()
      memberState.listMembers.mockReturnValue(members)
      const ref = makeComponent()
      try {
        ref.instance['loadMembers']()
        ref.instance['caseId'] = 'c-2'

        members.next(people(3))

        expect(ref.instance['teamChat']()).toBe(false)
      } finally {
        ref.destroy()
      }
    })

    it('names a sender the service could only name by their id with the email of the member', () => {
      const ref = makeComponent()
      ref.instance['memberDirectory'].set([{ id: 'U-2', email: 'bob@example.com' } as MemberItem])

      expect(ref.instance['actorLabel']({ id: 'u-2', role: ActorRoleEnum.USER, displayName: 'u-2' })).toBe(
        'bob@example.com'
      )
    })

    it('offers the other people of a shared case for mention, and nobody in a plain conversation', () => {
      const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
      userState.currentUser.set({ id: 'u-0' } as User)
      const ref = makeComponent()
      ref.instance['memberDirectory'].set(people(3))

      shareCase(ref, 3)
      expect(ref.instance['mentionableMembers']().map((member) => member.id)).toEqual(['u-1', 'u-2'])

      shareCase(ref, 1)
      expect(ref.instance['mentionableMembers']()).toEqual([])
    })

    it('offers @all to the other people of a shared case, from two of them, and to nobody otherwise', () => {
      const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
      userState.currentUser.set({ id: 'u-0' } as User)
      const ref = makeComponent()
      ref.instance['memberDirectory'].set(people(3))

      shareCase(ref, 3)
      expect(ref.instance['everyone']()?.people.map((person) => person.id)).toEqual(['u-1', 'u-2'])

      ref.instance['memberDirectory'].set(people(2))
      expect(ref.instance['everyone']()).toBeNull()

      ref.instance['memberDirectory'].set(people(3))
      shareCase(ref, 1)
      expect(ref.instance['everyone']()).toBeNull()
    })

    it('keeps a member whose handle is `all` among the @all recipients, without a row of their own', () => {
      const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
      userState.currentUser.set({ id: 'u-0' } as User)
      const ref = makeComponent()
      ref.instance['memberDirectory'].set([
        { id: 'u-0', email: 'me@example.com' } as MemberItem,
        { id: 'u-1', email: 'all@example.com' } as MemberItem,
        { id: 'u-2', email: 'bob@example.com' } as MemberItem,
      ])
      shareCase(ref, 3)

      expect(ref.instance['everyone']()?.people.map((person) => person.id)).toEqual(['u-1', 'u-2'])
      expect(filterMemberMentions(ref.instance['mentionableMembers'](), '').map((member) => member.id)).toEqual(['u-2'])
    })

    describe('an agent named all', () => {
      it('is not addressed by a leading @all in a shared case, typed or picked', () => {
        const ref = makeComponent()
        shareCase(ref)
        ref.instance['invitedAgents'].set([{ name: 'all', description: '' }])
        ref.instance['inputValue'].set('@all hi')
        expect(ref.instance['addressedAgent']()).toBeNull()

        ref.instance['selectedTeamAgent'].set('all')
        expect(ref.instance['addressedAgent']()).toBeNull()
      })

      it('is still addressed in a room without other people, and another agent still is in a shared case', () => {
        const room = makeComponent()
        room.instance['invitedAgents'].set([{ name: 'all', description: '' }])
        room.instance['inputValue'].set('@all hi')
        expect(room.instance['addressedAgent']()).toBe('all')

        const team = makeComponent()
        shareCase(team)
        team.instance['invitedAgents'].set([{ name: 'Architect', description: '' }])
        team.instance['inputValue'].set('@Architect hi')
        expect(team.instance['addressedAgent']()).toBe('Architect')
      })
    })

    it('closes the whole @ list when an agent is picked while @all is offered', () => {
      const ref = makeComponent()
      const autocomplete = ref.instance['autocomplete']
      autocomplete.atSuggestions.set([{ id: 'a-1', name: 'Alfred' } as AgentConfig])
      autocomplete.memberSuggestions.set([{ id: 'u-1', handle: 'alice', label: 'Alice', email: '' }])
      autocomplete.everyoneSuggestion.set({ people: [{ id: 'u-1', label: 'Alice', initials: 'AL', avatarUrl: null }] })
      ref.instance['inputValue'].set('@al')

      ref.instance['onAgentSelected']({ id: 'a-1', name: 'Alfred' } as AgentConfig)

      // The dropdown is rendered while one of these is not empty: all three must be.
      expect(autocomplete.atSuggestions()).toEqual([])
      expect(autocomplete.memberSuggestions()).toEqual([])
      expect(autocomplete.everyoneSuggestion()).toBeNull()
    })

    it('mentions a person without calling an agent: the message stays a message to the team', async () => {
      const ref = makeComponent()
      shareCase(ref)
      ref.instance['inputValue'].set('hello @bo')

      ref.instance['onMemberMentioned']({ id: 'u-2', handle: 'bob', label: 'Bob', email: 'bob@example.com' })
      await ref.instance['submit']()

      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
        content: 'hello @bob',
        userId: 'default-user',
        mode: 'HUMAN',
      })
      expect(ref.instance['isRunning']()).toBe(false)
    })

    it('shows who else has a shared case open, from the presence frames of the stream, never the current user', () => {
      const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
      userState.currentUser.set({ id: 'u-0' } as User)
      const original = globalThis.EventSource
      const source = Object.assign(new EventTarget(), { close: jest.fn(), onerror: null as (() => void) | null })
      globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
      const ref = makeComponent()
      try {
        ref.instance['memberDirectory'].set([
          { id: 'u-1', email: 'alice@example.com', firstname: 'Alice', lastname: 'Smith' } as MemberItem,
          { id: 'u-0', email: 'me@example.com' } as MemberItem,
          { id: 'u-2', email: 'bob@example.com' } as MemberItem,
        ])
        shareCase(ref, 3)
        ref.instance['connectSse']()

        // Nobody is said to be here until the server says so.
        expect(ref.instance['presentPeople']()).toEqual([])

        source.dispatchEvent(new MessageEvent('case-presence', { data: JSON.stringify({ userIds: ['u-1', 'u-0'] }) }))
        expect(ref.instance['presentPeople']().map((person) => person.id)).toEqual(['u-1'])

        // Each frame is the whole list: Alice left, only the current user remains, and nobody is shown.
        source.dispatchEvent(new MessageEvent('case-presence', { data: JSON.stringify({ userIds: ['u-0'] }) }))
        expect(ref.instance['presentPeople']()).toEqual([])

        // A stream that dropped says nothing about who is there any more.
        source.onerror?.()
        expect(ref.instance['presentPeople']()).toEqual([])
      } finally {
        ref.destroy()
        globalThis.EventSource = original
      }
    })

    it('shows nobody in a case that is not shared, whatever the stream said', () => {
      const ref = makeComponent()
      ref.instance['memberDirectory'].set([{ id: 'u-1', email: 'alice@example.com' } as MemberItem])
      ref.instance['presentUserIds'].set(['u-1'])

      expect(ref.instance['presentPeople']()).toEqual([])
    })

    it('ignores a presence frame it cannot read', () => {
      const original = globalThis.EventSource
      const source = Object.assign(new EventTarget(), { close: jest.fn() })
      globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
      const warn = jest.spyOn(console, 'warn').mockImplementation(() => undefined)
      const ref = makeComponent()
      try {
        ref.instance['connectSse']()

        source.dispatchEvent(new MessageEvent('case-presence', { data: 'not json' }))

        expect(ref.instance['presentUserIds']()).toEqual([])
        expect(warn).toHaveBeenCalled()
      } finally {
        ref.destroy()
        globalThis.EventSource = original
        warn.mockRestore()
      }
    })

    it('says on the Participants button how many people are on the case, once it is shared', () => {
      const ref = makeComponent()
      // Unknown (0) and alone (1): the case is not shared, the button says nothing more.
      expect(ref.instance['shareTitle']()).toBe('Participants')

      shareCase(ref, 1)
      expect(ref.instance['shareTitle']()).toBe('Participants')

      shareCase(ref, 3)
      expect(ref.instance['shareTitle']()).toBe('Participants · 3')
    })

    it('stays a plain conversation when the members cannot be loaded', () => {
      memberState.listMembers.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 500 })))
      const warn = jest.spyOn(console, 'warn').mockImplementation(() => undefined)
      const ref = makeComponent()
      try {
        ref.instance['loadMembers']()

        expect(ref.instance['teamChat']()).toBe(false)
        expect(warn).toHaveBeenCalled()
      } finally {
        ref.destroy()
        warn.mockRestore()
      }
    })

    /** A guest of the case: no role on its namespace, so they chat with the people of the case but address no agent. */
    describe('as a guest of the case', () => {
      const members = (guest: boolean): MemberItem[] => [
        { id: 'u-0', externalId: 'me', email: 'me@example.com', role: 'MEMBER', guest } as MemberItem,
        { id: 'u-1', externalId: 'alice', email: 'alice@example.com', role: 'ADMIN', guest: false } as MemberItem,
      ]

      /** The chat of the current user (u-0), on a case shared with [members]. */
      function guestChat(guest: boolean): ComponentRef<CaseChatComponent> {
        const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
        userState.currentUser.set({ id: 'u-0' } as User)
        const ref = makeComponent()
        ref.instance['memberDirectory'].set(members(guest))
        shareCase(ref, 2)
        return ref
      }

      it('knows it is a guest from the member list, and nobody is taken for one before the members are known', () => {
        expect(guestChat(true).instance['isGuest']()).toBe(true)
        expect(guestChat(false).instance['isGuest']()).toBe(false)

        const ref = makeComponent()
        expect(ref.instance['isGuest']()).toBe(false)
      })

      it('posts an @agent text as a plain team message: HUMAN mode, and no agentName', async () => {
        const ref = guestChat(true)
        // Even if an agent had been picked in the composer before, a guest never calls it.
        ref.instance['onAgentSelected']({ name: 'helper' } as import('@whoz-oss/agentos-api-client').AgentConfig)
        ref.instance['inputValue'].set('@helper hi')

        await ref.instance['submit']()

        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
          content: '@helper hi',
          userId: 'default-user',
          mode: 'HUMAN',
        })
        expect(ref.instance['addressedAgent']()).toBeNull()
        expect(ref.instance['isRunning']()).toBe(false)
      })

      it('sends a team message even when the case is not shared with anyone else', async () => {
        const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
        userState.currentUser.set({ id: 'u-0' } as User)
        const ref = makeComponent()
        ref.instance['memberDirectory'].set(members(true))
        ref.instance['inputValue'].set('hello')

        await ref.instance['submit']()

        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
          content: 'hello',
          userId: 'default-user',
          mode: 'HUMAN',
        })
      })

      it('does not post a /btw question: it says why and keeps the text', async () => {
        const ref = guestChat(true)
        ref.instance['inputValue'].set('/btw x')

        await ref.instance['submit']()

        expect(http.post).not.toHaveBeenCalled()
        expect(ref.instance['sendError']()).toBe('Side questions are not available to guests.')
        expect(ref.instance['sideQuestions'].visible()).toBe(false)
        expect(ref.instance['inputValue']()).toBe('/btw x')
      })

      it('can neither edit, rewind, continue nor record: those run an agent', async () => {
        const ref = guestChat(true)
        const mine = {
          id: 'm-1',
          type: 'MessageEvent',
          actor: { id: 'u-0', role: ActorRoleEnum.USER, displayName: 'me' },
          content: [],
        } as unknown as CaseMessageEvent

        expect(ref.instance['canEditMessage'](mine)).toBe(false)
        expect(ref.instance['canRewindMessage'](mine)).toBe(false)
        expect(ref.instance['canRecord']).toBe(false)
        ref.instance['continueAfterLimit']()
        expect(http.post).not.toHaveBeenCalled()
      })

      it('changes nothing for somebody who is not a guest', () => {
        const ref = guestChat(false)
        const mine = {
          id: 'm-1',
          type: 'MessageEvent',
          actor: { id: 'u-0', role: ActorRoleEnum.USER, displayName: 'me' },
          content: [],
        } as unknown as CaseMessageEvent

        expect(ref.instance['canEditMessage'](mine)).toBe(true)
        expect(ref.instance['canRecord']).toBe(true)
      })

      describe('as rendered', () => {
        let originalEventSource: typeof EventSource

        beforeEach(() => {
          originalEventSource = globalThis.EventSource
          globalThis.EventSource = jest.fn(() =>
            Object.assign(new EventTarget(), { close: jest.fn() })
          ) as unknown as typeof EventSource
        })

        afterEach(() => {
          globalThis.EventSource = originalEventSource
        })

        /** Renders the chat of [guest] with the stand-ins of the heavy children, the case running. */
        function render(guest: boolean): { ref: ComponentRef<CaseChatComponent>; host: HTMLElement } {
          TestBed.overrideComponent(CaseChatComponent, {
            remove: {
              imports: [
                DrawerComponent,
                ExchangeShellComponent,
                CaseUsageComponent,
                KebabMenuComponent,
                ConfirmDialogComponent,
                ComposerAttachmentsComponent,
                VoiceRecorderComponent,
              ],
            },
            add: {
              imports: [
                StubDrawerComponent,
                StubExchangeShellComponent,
                StubCaseUsageComponent,
                StubKebabMenuComponent,
                StubConfirmDialogComponent,
                StubComposerAttachmentsComponent,
                StubVoiceRecorderComponent,
              ],
            },
          })
          const ref = guestChat(guest)
          // ngOnInit reads the members again: the service must say the same.
          memberState.listMembers.mockReturnValue(of(members(guest)))
          ref.instance['isRunning'].set(true)
          TestBed.inject(ApplicationRef).attachView(ref.hostView)
          ref.changeDetectorRef.detectChanges()
          return { ref, host: ref.location.nativeElement as HTMLElement }
        }

        // The title of the icon buttons is bound: it is read on their native button.
        const control = (host: HTMLElement, title: string): Element | null =>
          host.querySelector(`ds-icon-button button[title="${title}"]`)
        // The title of the Share button is bound (it carries the member count): it is read on its native button.
        const shareButton = (host: HTMLElement): Element | null =>
          host.querySelector('ds-icon-button button[title^="Participants"]')

        it('hides the Share button and the Interrupt button from a guest, whose menu only holds the harmless items', () => {
          const { ref, host } = render(true)
          try {
            expect(shareButton(host)).toBeNull()
            expect(control(host, 'Interrupt')).toBeNull()
            // The menu is there, with usage only on a wide screen: no Continue, Stop nor Delete.
            expect(host.querySelector('ds-kebab-menu')).not.toBeNull()
            expect(ref.instance['caseMenuItems']().map((item: { key: string }) => item.key)).toEqual([
              'usage',
              'copyId',
              'debugExport',
            ])
          } finally {
            ref.destroy()
          }
        })

        it('keeps the composer placeholder short for a guest, and offers no /btw hint while the agent runs', () => {
          const { ref, host } = render(true)
          try {
            const placeholder = host.querySelector('textarea')?.getAttribute('placeholder')
            expect(placeholder).toBe('Message the people of this case…')
            // The case runs: the activity takes the state slot, and a guest has no side question.
            expect(host.querySelector('agentos-composer-status agentos-agent-activity')).not.toBeNull()
            expect(host.querySelector('agentos-composer-status')?.textContent).not.toContain('/btw')
          } finally {
            ref.destroy()
          }
        })

        it('keeps the activity out of the timeline, in the status line, and no folder button in the toolbar', () => {
          const { ref, host } = render(false)
          try {
            expect(host.querySelector('.case-chat__messages agentos-agent-activity')).toBeNull()
            expect(host.querySelectorAll('agentos-composer-status agentos-agent-activity')).toHaveLength(1)
            expect(host.querySelector('agentos-composer-toolbar ds-icon-button[icon="file_copy"]')).toBeNull()
            expect(host.querySelector('agentos-composer-toolbar button[title^="Files"]')).toBeNull()
            // The case header keeps the Files entry: it is the only one in the chat.
            expect(host.querySelector('.case-chat__header-exchange ds-icon-button[icon="file_copy"]')).not.toBeNull()
          } finally {
            ref.destroy()
          }
        })

        it('gives a guest a Send button in the place of Stop, so that a message to the people still goes', () => {
          const { ref, host } = render(true)
          try {
            expect(control(host, 'Interrupt')).toBeNull()
            expect(control(host, 'Send')).not.toBeNull()
          } finally {
            ref.destroy()
          }
        })

        it('still shows the Share and Interrupt buttons to somebody who is not a guest', () => {
          const { ref, host } = render(false)
          try {
            expect(shareButton(host)).not.toBeNull()
            expect(control(host, 'Interrupt')).not.toBeNull()
            expect(host.querySelector('ds-kebab-menu')).not.toBeNull()
          } finally {
            ref.destroy()
          }
        })
      })
    })
  })

  it('reconnects on team mode changes without losing drafts, history or a running response', () => {
    const original = globalThis.EventSource
    const sources: Array<EventTarget & { close: jest.Mock; onerror?: () => void }> = []
    globalThis.EventSource = jest.fn(() => {
      const source = Object.assign(new EventTarget(), { close: jest.fn() })
      sources.push(source)
      return source
    }) as unknown as typeof EventSource
    const ref = makeComponent()
    try {
      ref.instance['connectSse']()
      ref.instance['inputValue'].set('draft')
      ref.instance['isRunning'].set(true)
      ref.instance['streamingText'].set('working')
      shareCase(ref, 2)
      expect(sources[0]!.close).toHaveBeenCalledTimes(1)
      expect(globalThis.EventSource).toHaveBeenLastCalledWith(
        '/api/cases/c-1/events?includePreviousEvents=true&collaborative=true'
      )
      expect(ref.instance['inputValue']()).toBe('draft')
      expect(ref.instance['isRunning']()).toBe(true)
      expect(ref.instance['streamingText']()).toBe('working')
      shareCase(ref, 1)
      expect(sources[1]!.close).toHaveBeenCalledTimes(1)
      expect(globalThis.EventSource).toHaveBeenLastCalledWith('/api/cases/c-1/events')
    } finally {
      ref.destroy()
      globalThis.EventSource = original
    }
  })

  it('ignores queued callbacks from a stream replaced by the team mode toggle', () => {
    const original = globalThis.EventSource
    const handlers: Array<{ listener?: EventListener; onerror?: () => void; close: jest.Mock; readyState: number }> = []
    globalThis.EventSource = jest.fn(() => {
      const source = {
        close: jest.fn(),
        readyState: 2,
        addEventListener: jest.fn((name: string, listener: EventListener) => {
          if (name === 'case-event') source.listener = listener
        }),
        listener: undefined as EventListener | undefined,
        onerror: undefined as (() => void) | undefined,
      }
      handlers.push(source)
      return source
    }) as unknown as typeof EventSource
    const ref = makeComponent()
    try {
      ref.instance['connectSse']()
      shareCase(ref)
      ref.instance['isRunning'].set(true)
      handlers[0]!.onerror?.()
      handlers[0]!.listener?.(
        new MessageEvent('case-event', {
          data: JSON.stringify({ id: 'stale', type: 'CaseStatusEvent', caseId: 'c-1', status: 'IDLE' }),
        })
      )
      expect(ref.instance['isRunning']()).toBe(true)
      expect(ref.instance['events']()).toEqual([])
      expect(ref.instance['streamUnavailable']()).toBe(false)
    } finally {
      ref.destroy()
      globalThis.EventSource = original
    }
  })

  it('integrates two team readers with a local transport stub and retains a denied invocation draft', async () => {
    // The transport is a stub, not a live backend or an LLM. Both chat instances are real.
    const original = globalThis.EventSource
    const sources: Array<EventTarget & { close: jest.Mock }> = []
    globalThis.EventSource = jest.fn(() => {
      const source = Object.assign(new EventTarget(), { close: jest.fn() })
      sources.push(source)
      return source
    }) as unknown as typeof EventSource
    const first = makeComponent()
    const second = makeComponent()
    const log = jest.spyOn(console, 'error').mockImplementation(() => undefined)
    let messageNumber = 0
    http.post.mockImplementation((_url: string, body: { content: string; mode: string }) => {
      if (body.mode === 'AGENT') return throwError(() => new HttpErrorResponse({ status: 400 }))
      const event = {
        id: `passive-${++messageNumber}`,
        type: 'MessageEvent',
        caseId: 'c-1',
        namespaceId: 'ns-1',
        timestamp: '2026-01-01T00:00:00Z',
        startsAgentTurn: false,
        actor: {
          id: messageNumber === 1 ? 'alice' : 'bob',
          role: 'USER',
          displayName: messageNumber === 1 ? 'Alice' : 'Bob',
        },
        content: [{ type: 'Text', content: body.content }],
      }
      for (const source of sources) {
        source.dispatchEvent(new MessageEvent('case-event', { data: JSON.stringify(event) }))
      }
      return of({})
    })
    try {
      for (const ref of [first, second]) {
        shareCase(ref)
        ref.instance['connectSse']()
      }
      first.instance['inputValue'].set('Bonjour Bob')
      await first.instance['submit']()
      second.instance['inputValue'].set('Bonjour Alice')
      await second.instance['submit']()
      for (const ref of [first, second]) {
        expect(ref.instance['events']().map((event) => event.id)).toEqual(['passive-1', 'passive-2'])
        expect(ref.instance['isRunning']()).toBe(false)
        expect(
          ref.instance['timeline']()
            .filter((item) => item.kind === 'message')
            .map((item) => item.isFirstInGroup)
        ).toEqual([true, true])
      }
      first.instance['inputValue'].set('@missing')
      first.instance['onAgentSelected']({ name: 'missing' } as import('@whoz-oss/agentos-api-client').AgentConfig)
      await first.instance['submit']()
      expect(first.instance['inputValue']().trim()).toBe('@missing')
      expect(first.instance['sendError']()).not.toBe('')
      expect(first.instance['isRunning']()).toBe(false)
      expect(second.instance['events']()).toHaveLength(2)
      expect(globalThis.EventSource).toHaveBeenCalledTimes(2)
      expect(globalThis.EventSource).toHaveBeenLastCalledWith(
        '/api/cases/c-1/events?includePreviousEvents=true&collaborative=true'
      )
    } finally {
      first.destroy()
      second.destroy()
      globalThis.EventSource = original
      log.mockRestore()
    }
  })

  it('keeps collaborative SSE on retry and case switch and deduplicates replayed human messages', () => {
    const original = globalThis.EventSource
    const sources: Array<EventTarget & { close: jest.Mock }> = []
    globalThis.EventSource = jest.fn(() => {
      const source = Object.assign(new EventTarget(), { close: jest.fn() })
      sources.push(source)
      return source
    }) as unknown as typeof EventSource
    const ref = makeComponent()
    const passive = {
      id: 'passive-replay',
      type: 'MessageEvent',
      caseId: 'c-1',
      timestamp: '2026-01-01T00:00:00Z',
      actor: { id: 'alice', role: 'USER' },
      content: [{ type: 'Text', content: 'hello' }],
      startsAgentTurn: false,
    }
    try {
      shareCase(ref)
      ref.instance['connectSse']()
      sources[0]!.dispatchEvent(new MessageEvent('case-event', { data: JSON.stringify(passive) }))
      ref.instance['retryStream']()
      sources[1]!.dispatchEvent(new MessageEvent('case-event', { data: JSON.stringify(passive) }))
      expect(ref.instance['events']()).toHaveLength(1)
      expect(globalThis.EventSource).toHaveBeenLastCalledWith(
        '/api/cases/c-1/events?includePreviousEvents=true&collaborative=true'
      )
      ref.instance['caseId'] = 'c-2'
      ref.instance['reinitialise']()
      expect(sources[1]!.close).toHaveBeenCalledTimes(1)
      expect(ref.instance['events']()).toEqual([])
      expect(globalThis.EventSource).toHaveBeenLastCalledWith(
        '/api/cases/c-2/events?includePreviousEvents=true&collaborative=true'
      )
    } finally {
      ref.destroy()
      globalThis.EventSource = original
    }
  })

  it('posts a team message without starting or interrupting an agent', async () => {
    const ref = makeComponent()
    shareCase(ref)
    ref.instance['inputValue'].set('Bonjour équipe')
    await ref.instance['submit']()
    expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
      content: 'Bonjour équipe',
      userId: 'default-user',
      mode: 'HUMAN',
    })
    expect(ref.instance['isRunning']()).toBe(false)
  })

  it('invokes the explicitly selected agent in team mode', async () => {
    const ref = makeComponent()
    shareCase(ref)
    ref.instance['inputValue'].set('@code')
    ref.instance['onAgentSelected']({ name: 'code-review' } as import('@whoz-oss/agentos-api-client').AgentConfig)
    await ref.instance['submit']()
    expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
      content: '@code-review',
      userId: 'default-user',
      mode: 'AGENT',
      agentName: 'code-review',
    })
    expect(ref.instance['isRunning']()).toBe(true)
  })

  it('allows a human team post while an agent is busy without clearing its streamed response', async () => {
    const ref = makeComponent()
    shareCase(ref)
    ref.instance['isRunning'].set(true)
    ref.instance['streamingText'].set('réponse en cours')
    ref.instance['inputValue'].set('Je prépare les données')
    expect(ref.instance['canSend']).toBe(true)
    await ref.instance['submit']()
    expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
      content: 'Je prépare les données',
      userId: 'default-user',
      mode: 'HUMAN',
    })
    expect(ref.instance['isRunning']()).toBe(true)
    expect(ref.instance['streamingText']()).toBe('réponse en cours')
  })

  it('keeps different collaborators in separate author groups', () => {
    const ref = makeComponent()
    ref.instance['events'].set(
      ['alice', 'bob'].map((id) => ({
        id,
        type: 'MessageEvent',
        timestamp: '2026-01-01T00:00:00Z',
        actor: { id, role: 'USER', displayName: id },
        content: [{ type: 'Text', content: id }],
      })) as unknown as CaseMessageEvent[]
    )
    const messages = ref.instance['timeline']().filter((item) => item.kind === 'message')
    expect(messages.map((item) => item.isFirstInGroup)).toEqual([true, true])
    expect(messages.map((item) => item.isLastInGroup)).toEqual([true, true])
  })

  it('keeps a team draft on failure and prevents duplicate human posts', async () => {
    const ref = makeComponent()
    shareCase(ref)
    ref.instance['inputValue'].set('draft')
    const pending = new Subject<object>()
    http.post.mockReturnValue(pending)
    const log = jest.spyOn(console, 'error').mockImplementation(() => undefined)
    try {
      const first = ref.instance['submit']()
      ref.instance['inputValue'].set('draft')
      await ref.instance['submit']()
      expect(http.post).toHaveBeenCalledTimes(1)
      pending.error(new Error('offline'))
      await first
      expect(ref.instance['inputValue']()).toBe('draft')
    } finally {
      log.mockRestore()
    }
  })

  it('does not let a team message steal the active agent answer’s usage footer', () => {
    const ref = makeComponent()
    ref.instance['events'].set([
      { id: 'run', type: 'AgentRunningEvent', timestamp: '2026-01-01T00:00:00Z' },
      { id: 'answer', type: 'MessageEvent', actor: { id: 'agent', role: 'AGENT' }, content: [] },
      { id: 'team', type: 'MessageEvent', startsAgentTurn: false, actor: { id: 'alice', role: 'USER' }, content: [] },
      {
        id: 'done',
        type: 'AgentFinishedEvent',
        timestamp: '2026-01-01T00:00:01Z',
        llmUsage: {
          inputTokens: 1,
          outputTokens: 1,
          cacheReadTokens: 0,
          cacheWriteTokens: 0,
          totalTokens: 2,
        },
      },
    ] as unknown as import('@whoz-oss/agentos-api-client').CaseEvent[])
    const answer = ref.instance['timeline']().find((item) => item.kind === 'message' && item.event.id === 'answer')
    expect(answer?.kind === 'message' && answer.metrics?.totalTokens).toBe(2)
  })

  it('blocks a selected agent invocation while busy but allows an edited human draft', async () => {
    const ref = makeComponent()
    shareCase(ref)
    ref.instance['inputValue'].set('@code')
    ref.instance['onAgentSelected']({ name: 'code-review' } as import('@whoz-oss/agentos-api-client').AgentConfig)
    ref.instance['isRunning'].set(true)
    expect(ref.instance['canSend']).toBe(false)
    await ref.instance['submit']()
    expect(http.post).not.toHaveBeenCalled()
    ref.instance['inputValue'].set('@code-reviewer Bonjour')
    expect(ref.instance['canSend']).toBe(true)
    await ref.instance['submit']()
    expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
      content: '@code-reviewer Bonjour',
      userId: 'default-user',
      mode: 'HUMAN',
    })
  })

  it('continues an iteration-limited agent even when the composer is in team mode', () => {
    const ref = makeComponent()
    shareCase(ref)
    ref.instance['continueAfterLimit']()
    expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
      content: 'Continue',
      userId: 'default-user',
    })
    expect(ref.instance['isRunning']()).toBe(true)
  })

  it('does not refresh Files again when a reconnection replays tool and completion events', () => {
    const original = globalThis.EventSource
    const source = Object.assign(new EventTarget(), { close: jest.fn() })
    globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
    const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
    const ref = makeComponent()
    try {
      ref.instance['connectSse']()
      const emit = (type: string, id: string, fields: object = {}) =>
        source.dispatchEvent(new MessageEvent(type, { data: JSON.stringify({ type, id, ...fields }) }))

      emit('ToolResponseEvent', 'tool-1', { toolName: 'case-exchange__editFiles' })
      emit('AgentFinishedEvent', 'finished-1')
      expect(exchangeState.refreshCase).toHaveBeenCalledTimes(1)
      expect(exchangeState.refreshManifest).toHaveBeenCalledTimes(1)

      for (let reconnect = 0; reconnect < 3; reconnect++) {
        emit('ToolResponseEvent', 'tool-1', { toolName: 'case-exchange__editFiles' })
        emit('AgentFinishedEvent', 'finished-1')
      }
      expect(exchangeState.refreshCase).toHaveBeenCalledTimes(1)
      expect(exchangeState.refreshManifest).toHaveBeenCalledTimes(1)

      // Fresh activity still updates Files after the replay.
      emit('ToolResponseEvent', 'tool-2', { toolName: 'case-exchange__editFiles' })
      emit('AgentFinishedEvent', 'finished-2')
      expect(exchangeState.refreshCase).toHaveBeenCalledTimes(2)
      expect(exchangeState.refreshManifest).toHaveBeenCalledTimes(2)
    } finally {
      ref.destroy()
      globalThis.EventSource = original
      log.mockRestore()
    }
  })

  it('refreshes the manifest of both scopes when a cross-scope transfer succeeds', () => {
    const original = globalThis.EventSource
    const source = Object.assign(new EventTarget(), { close: jest.fn() })
    globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
    const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
    const ref = makeComponent()
    try {
      ref.instance['connectSse']()

      source.dispatchEvent(
        new MessageEvent('ToolResponseEvent', {
          data: JSON.stringify({ type: 'ToolResponseEvent', id: 'tool-transfer', toolName: 'exchange__transferFile' }),
        })
      )

      expect(exchangeState.refreshManifest).toHaveBeenCalledTimes(1)
      expect(exchangeState.refreshCase).not.toHaveBeenCalled()
      expect(exchangeState.refreshNamespace).not.toHaveBeenCalled()
    } finally {
      ref.destroy()
      globalThis.EventSource = original
      log.mockRestore()
    }
  })

  it('refreshes the Files of the case, once, when teammates post messages that carry uploaded files', () => {
    jest.useFakeTimers()
    const original = globalThis.EventSource
    const source = Object.assign(new EventTarget(), { close: jest.fn() })
    globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
    const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
    userState.currentUser.set({ id: 'u-1' } as User)
    const ref = makeComponent()
    try {
      ref.instance['connectSse']()
      const post = (id: string, actorId: string, text: string) =>
        source.dispatchEvent(
          new MessageEvent('MessageEvent', {
            data: JSON.stringify({
              type: 'MessageEvent',
              id,
              caseId: 'c-1',
              timestamp: '2026-01-01T00:00:00Z',
              actor: { id: actorId, role: 'USER', displayName: actorId },
              content: [{ type: 'Text', content: text }],
            }),
          })
        )
      post('m-1', 'u-2', 'look\n\n[Files attached to the case exchange: pasted.png]')
      post('m-2', 'u-2', 'and\n\n[Files attached to the case exchange: other.png]')
      // My own upload already refreshed my drawer, a reference adds no file, and a message without files adds none.
      post('m-3', 'u-1', 'mine\n\n[Files attached to the case exchange: mine.png]')
      post('m-4', 'u-2', 'see\n\n[Files referenced: namespace:docs/readme.md]')
      post('m-5', 'u-2', 'no files')
      expect(exchangeState.refreshCase).not.toHaveBeenCalled()

      jest.advanceTimersByTime(400)

      expect(exchangeState.refreshCase).toHaveBeenCalledTimes(1)
      expect(exchangeState.refreshNamespace).not.toHaveBeenCalled()
    } finally {
      ref.destroy()
      globalThis.EventSource = original
      jest.useRealTimers()
    }
  })

  it('keeps the composer closed while the launch gate holds the turn', () => {
    const original = globalThis.EventSource
    const source = Object.assign(new EventTarget(), { close: jest.fn() })
    globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
    const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
    const ref = makeComponent()
    try {
      ref.instance['connectSse']()
      const emit = (type: string, id: string, fields: object = {}) =>
        source.dispatchEvent(new MessageEvent(type, { data: JSON.stringify({ type, id, ...fields }) }))
      // Submitting locks the composer optimistically; on a gated case the first frame back is
      // PENDING, for as long as the workspace takes to prepare. It must not cancel that lock:
      // a second message would be folded into the queued turn and run as two consecutive user
      // messages.
      ref.instance['isRunning'].set(true)
      emit('CaseStatusEvent', 'pending-1', { status: 'PENDING' })

      expect(ref.instance['isRunning']()).toBe(true)
      ref.instance['inputValue'].set('a second message')
      expect(ref.instance['canSend']).toBe(false)

      emit('CaseStatusEvent', 'running-1', { status: 'RUNNING' })
      expect(ref.instance['isRunning']()).toBe(true)
      emit('CaseStatusEvent', 'idle-1', { status: 'IDLE' })
      expect(ref.instance['isRunning']()).toBe(false)
      expect(ref.instance['canSend']).toBe(true)
    } finally {
      ref.destroy()
      globalThis.EventSource = original
      log.mockRestore()
    }
  })

  it('keeps the case running, and the composer closed, in the gap between two agents', () => {
    const original = globalThis.EventSource
    const source = Object.assign(new EventTarget(), { close: jest.fn() })
    globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
    const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
    const ref = makeComponent()
    try {
      ref.instance['connectSse']()
      const emit = (type: string, id: string, fields: object = {}) =>
        source.dispatchEvent(new MessageEvent(type, { data: JSON.stringify({ type, id, ...fields }) }))
      emit('CaseStatusEvent', 'running-1', { status: 'RUNNING' })
      emit('AgentRunningEvent', 'assistant-running', { agentName: 'Assistant' })
      emit('AgentFinishedEvent', 'assistant-finished', { agentName: 'Assistant' })
      // The gap this test pins: the next agent is selected but has not started. The case stays
      // RUNNING on the backend, and nothing else need arrive for seconds while the agent is
      // resolved and its tools initialise.
      emit('AgentSelectedEvent', 'frontend-selected', { agentName: 'Frontend' })

      expect(ref.instance['isRunning']()).toBe(true)
      // The user-visible stake: a message posted here would be persisted mid-turn and dropped.
      ref.instance['inputValue'].set('a second message')
      expect(ref.instance['canSend']).toBe(false)

      // And the composer opens again once the turn really ends, so the check above is not vacuous.
      emit('AgentRunningEvent', 'frontend-running', { agentName: 'Frontend' })
      emit('AgentFinishedEvent', 'frontend-finished', { agentName: 'Frontend' })
      expect(ref.instance['isRunning']()).toBe(false)
      expect(ref.instance['canSend']).toBe(true)
    } finally {
      ref.destroy()
      globalThis.EventSource = original
      log.mockRestore()
    }
  })

  it('does not revive the running indicator while a killed case replays its history', () => {
    // caseStatus() falls back to the stored case status until a frame arrives, so seeding the shared
    // list is what makes isTerminal() true here. With the default empty list it is false in every
    // test and the terminal guard on the handoff rule would never be exercised.
    const caseState = TestBed.inject(CaseStateService) as unknown as { cases: WritableSignal<Case[]> }
    caseState.cases.set([
      { id: 'c-1', namespaceId: 'ns-1', favorite: false, removed: false, status: CaseStatusEnum.KILLED },
    ])
    const original = globalThis.EventSource
    const source = Object.assign(new EventTarget(), { close: jest.fn() })
    globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
    const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
    const ref = makeComponent()
    try {
      expect(ref.instance['isTerminal']()).toBe(true)
      ref.instance['connectSse']()
      const emit = (type: string, id: string, fields: object = {}) =>
        source.dispatchEvent(new MessageEvent(type, { data: JSON.stringify({ type, id, ...fields }) }))

      // Mid-history frames of the last turn: on a dead case they must not flash the indicator.
      emit('AgentSelectedEvent', 'assistant-selected', { agentName: 'Assistant' })
      emit('AgentRunningEvent', 'assistant-running', { agentName: 'Assistant' })

      expect(ref.instance['isRunning']()).toBe(false)
    } finally {
      ref.destroy()
      globalThis.EventSource = original
      log.mockRestore()
    }
  })

  it('keeps the case running when its run is handed to another agent, also after a reconnection', () => {
    const original = globalThis.EventSource
    const source = Object.assign(new EventTarget(), {
      close: jest.fn(),
      onerror: null as ((event: Event) => void) | null,
    })
    globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
    const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
    const warn = jest.spyOn(console, 'warn').mockImplementation(() => undefined)
    const ref = makeComponent()
    try {
      ref.instance['connectSse']()
      const emit = (type: string, id: string, fields: object = {}) =>
        source.dispatchEvent(new MessageEvent(type, { data: JSON.stringify({ type, id, ...fields }) }))
      emit('CaseStatusEvent', 'running-1', { status: 'RUNNING' })
      emit('AgentRunningEvent', 'assistant-running', { agentName: 'Assistant' })
      // The redirect: Assistant finishes, Frontend takes the same run over, the case status does not change.
      emit('AgentFinishedEvent', 'assistant-finished', { agentName: 'Assistant' })
      emit('AgentSelectedEvent', 'frontend-selected', { agentName: 'Frontend' })
      emit('AgentRunningEvent', 'frontend-running', { agentName: 'Frontend' })
      expect(ref.instance['isRunning']()).toBe(true)

      source.onerror!(new Event('error'))
      for (const [type, id] of [
        ['CaseStatusEvent', 'running-1'],
        ['AgentRunningEvent', 'assistant-running'],
        ['AgentFinishedEvent', 'assistant-finished'],
        ['AgentSelectedEvent', 'frontend-selected'],
        ['AgentRunningEvent', 'frontend-running'],
      ] as const) {
        emit(type, id, type === 'CaseStatusEvent' ? { status: 'RUNNING' } : {})
      }
      expect(ref.instance['isRunning']()).toBe(true)

      emit('AgentFinishedEvent', 'frontend-finished', { agentName: 'Frontend' })
      expect(ref.instance['isRunning']()).toBe(false)
    } finally {
      ref.destroy()
      globalThis.EventSource = original
      log.mockRestore()
      warn.mockRestore()
    }
  })

  it('drops the existence check of the previous case when the chat moves to another one', () => {
    const original = globalThis.EventSource
    const source = Object.assign(new EventTarget(), {
      close: jest.fn(),
      onerror: null as ((event: Event) => void) | null,
      readyState: 0,
    })
    globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
    const warn = jest.spyOn(console, 'warn').mockImplementation(() => undefined)
    const ref = makeComponent()
    try {
      const probe = new Subject<unknown>()
      http.get.mockReturnValueOnce(probe)
      ref.instance['connectSse']()
      source.readyState = 2
      source.onerror!(new Event('error'))
      expect(http.get).toHaveBeenCalledWith('/api/cases/c-1')

      // The user opens another case before the answer about the first one comes back.
      ref.instance['caseId'] = 'c-2'
      ref.instance['reinitialise']()
      probe.error(new HttpErrorResponse({ status: 404 }))

      expect(ref.instance['caseGone']()).toBe(false)
    } finally {
      ref.destroy()
      globalThis.EventSource = original
      warn.mockRestore()
    }
  })

  it('reports the stream as gone only once the browser gave up, never on a reconnect', () => {
    const original = globalThis.EventSource
    const source = Object.assign(new EventTarget(), {
      close: jest.fn(),
      onerror: null as ((event: Event) => void) | null,
      readyState: 0,
    })
    globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
    const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
    const warn = jest.spyOn(console, 'warn').mockImplementation(() => undefined)
    const ref = makeComponent()
    try {
      ref.instance['connectSse']()

      // CONNECTING: EventSource is retrying on its own, there is nothing to tell the user.
      source.onerror!(new Event('error'))
      expect(ref.instance['streamUnavailable']()).toBe(false)

      // CLOSED: the stream was refused — a deleted case answers 404 — and will not be retried.
      source.readyState = 2
      source.onerror!(new Event('error'))
      expect(ref.instance['streamUnavailable']()).toBe(true)

      // A dead stream alone may be a backend restarting: the case is probed, it answers, and the
      // composer stays usable.
      ref.instance['inputValue'].set('hello')
      expect(http.get).toHaveBeenCalledWith('/api/cases/c-1')
      expect(ref.instance['caseGone']()).toBe(false)
      expect(ref.instance['canSend']).toBe(true)

      // Deleting a case only marks it removed, and the case is still served: that flag is what
      // says it is gone, and the composer closes — every way of posting, not only Send.
      http.get.mockReturnValueOnce(of({ removed: true }))
      source.onerror!(new Event('error'))
      expect(ref.instance['caseGone']()).toBe(true)
      expect(ref.instance['canSend']).toBe(false)
      expect(ref.instance['canRecord']).toBe(false)
      expect(ref.instance['composerClosed']()).toBe(true)
      ref.instance['caseGone'].set(false)

      // A case that answers 404 is out of reach for good: the composer closes as well.
      http.get.mockReturnValueOnce(throwError(() => new HttpErrorResponse({ status: 404 })))
      source.onerror!(new Event('error'))
      expect(ref.instance['caseGone']()).toBe(true)
      expect(ref.instance['canSend']).toBe(false)
      ref.instance['caseGone'].set(false)

      // Retry reopens the stream, since EventSource will not do it after CLOSED.
      ref.instance['retryStream']()
      expect(ref.instance['streamUnavailable']()).toBe(false)
      expect(globalThis.EventSource).toHaveBeenCalledTimes(2)
      expect(ref.instance['canSend']).toBe(true)
    } finally {
      ref.destroy()
      globalThis.EventSource = original
      log.mockRestore()
      warn.mockRestore()
    }
  })

  it('restores RUNNING after a transport error without replaying chunks, files or older statuses', () => {
    const original = globalThis.EventSource
    const source = Object.assign(new EventTarget(), {
      close: jest.fn(),
      onerror: null as ((event: Event) => void) | null,
    })
    globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
    const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
    const warn = jest.spyOn(console, 'warn').mockImplementation(() => undefined)
    const ref = makeComponent()
    try {
      ref.instance['connectSse']()
      const emit = (type: string, id: string, fields: object = {}) =>
        source.dispatchEvent(new MessageEvent(type, { data: JSON.stringify({ type, id, ...fields }) }))
      emit('CaseStatusEvent', 'idle-1', { status: 'IDLE' })
      emit('CaseStatusEvent', 'running-1', { status: 'RUNNING' })
      emit('ToolResponseEvent', 'tool-1', { toolName: 'case-exchange__editFiles' })
      emit('TextChunkEvent', 'chunk-1', { chunk: 'Hello' })
      expect(ref.instance['isRunning']()).toBe(true)

      source.onerror!(new Event('error'))
      expect(ref.instance['isRunning']()).toBe(false)
      emit('CaseStatusEvent', 'idle-1', { status: 'IDLE' })
      expect(ref.instance['streamingText']()).toBe('Hello')
      emit('CaseStatusEvent', 'running-1', { status: 'RUNNING' })
      emit('ToolResponseEvent', 'tool-1', { toolName: 'case-exchange__editFiles' })
      emit('TextChunkEvent', 'chunk-1', { chunk: 'Hello' })
      expect(ref.instance['isRunning']()).toBe(true)
      expect(ref.instance['streamingText']()).toBe('Hello')
      expect(ref.instance['events']()).toHaveLength(4)
      expect(exchangeState.refreshCase).toHaveBeenCalledTimes(1)

      emit('AgentFinishedEvent', 'finished-1')
      emit('CaseStatusEvent', 'running-1', { status: 'RUNNING' })
      expect(ref.instance['isRunning']()).toBe(false)
      expect(exchangeState.refreshManifest).toHaveBeenCalledTimes(1)
    } finally {
      ref.destroy()
      globalThis.EventSource = original
      log.mockRestore()
      warn.mockRestore()
    }
  })

  it('uploads the attachments before sending, and appends the mention to the message', async () => {
    const ref = makeComponent()
    ref.instance['inputValue'].set('analyse this file')
    attachments(ref).addFiles([new File(['x'], 'report.pdf')])

    await ref.instance['submit']()

    expect(calls).toEqual(['upload', 'post'])
    expect(exchangeState.uploadFile).toHaveBeenCalledWith(ExchangeFileEntryScopeEnum.CASE, expect.any(File))
    expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
      content: 'analyse this file\n\n[Files attached to the case exchange: report.pdf]',
      userId: 'default-user',
    })
    expect(ref.instance['inputValue']()).toBe('')
    expect(attachments(ref).attachments()).toEqual([])
  })

  it('blocks the send when an upload fails, keeping the input and the failed chip', async () => {
    const ref = makeComponent()
    ref.instance['inputValue'].set('analyse this file')
    attachments(ref).addFiles([new File(['x'], 'dup.pdf')])
    exchangeState.uploadFile.mockResolvedValue({ success: false, error: 'A file with this name already exists.' })

    await ref.instance['submit']()

    expect(http.post).not.toHaveBeenCalled()
    expect(ref.instance['inputValue']()).toBe('analyse this file')
    expect(attachments(ref).attachments()[0]!.status).toBe('error')
  })

  it('routes the upload to the namespace when the message asks for it and the user can write it', async () => {
    const ref = makeComponent()
    exchangeState.canWriteNamespace.set(true)
    ref.instance['inputValue'].set('please store this in the namespace')
    attachments(ref).addFiles([new File(['x'], 'shared.md')])

    await ref.instance['submit']()

    expect(exchangeState.uploadFile).toHaveBeenCalledWith(ExchangeFileEntryScopeEnum.NAMESPACE, expect.any(File))
    const content = (http.post.mock.calls[0]![1] as { content: string }).content
    expect(content).toContain('[Files attached to the namespace exchange: shared.md]')
  })

  it('keeps the case target when the namespace is mentioned without write rights', async () => {
    const ref = makeComponent()
    exchangeState.canWriteNamespace.set(false)
    ref.instance['inputValue'].set('please store this in the namespace')
    attachments(ref).addFiles([new File(['x'], 'shared.md')])

    await ref.instance['submit']()

    expect(exchangeState.uploadFile).toHaveBeenCalledWith(ExchangeFileEntryScopeEnum.CASE, expect.any(File))
  })

  it('allows an attachment-only send: the content is the mention block', async () => {
    const ref = makeComponent()
    attachments(ref).addFiles([new File(['x'], 'alone.pdf')])

    await ref.instance['submit']()

    expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
      content: '[Files attached to the case exchange: alone.pdf]',
      userId: 'default-user',
    })
  })

  describe('files added from the drawer', () => {
    const ns = (path: string) => ({ scope: ExchangeFileEntryScopeEnum.NAMESPACE, path })
    const cs = (path: string) => ({ scope: ExchangeFileEntryScopeEnum.CASE, path })
    /** What the drawer reports when a checkbox is clicked. */
    const toggle = (ref: ComponentRef<CaseChatComponent>, file: ExchangeFileRef, referenced = true): void =>
      ref.instance['onReferenceToggled']({ ref: file, referenced })
    const add = (ref: ComponentRef<CaseChatComponent>, ...files: ExchangeFileRef[]): void =>
      files.forEach((file) => toggle(ref, file))

    it('adds a chip reference when a file is checked, once, and leaves the draft alone', () => {
      const ref = makeComponent()
      ref.instance['inputValue'].set('compare')

      add(ref, ns('docs/readme.md'), cs('notes/todo.md'))
      add(ref, ns('docs/readme.md'))

      expect(ref.instance['referencedFiles']()).toEqual([ns('docs/readme.md'), cs('notes/todo.md')])
      expect(ref.instance['inputValue']()).toBe('compare')
    })

    it('removes a reference when its chip is removed', () => {
      const ref = makeComponent()
      add(ref, ns('a.md'), cs('a.md'))

      ref.instance['removeReference'](ns('a.md'))

      expect(ref.instance['referencedFiles']()).toEqual([cs('a.md')])
    })

    it('removes the chip reference when the file is unchecked in the drawer', () => {
      const ref = makeComponent()
      add(ref, ns('a.md'), cs('a.md'))

      toggle(ref, cs('a.md'), false)

      expect(ref.instance['referencedFiles']()).toEqual([ns('a.md')])
    })

    it('adds nothing on a terminal case, but still lets a file be removed', () => {
      const ref = makeComponent()
      add(ref, ns('a.md'))
      ref.instance['_sseStatus'].set('KILLED')

      add(ref, ns('b.md'))
      expect(ref.instance['referencedFiles']()).toEqual([ns('a.md')])

      toggle(ref, ns('a.md'), false)
      expect(ref.instance['referencedFiles']()).toEqual([])
    })

    it('can send with references only, and only then', () => {
      const ref = makeComponent()
      expect(ref.instance['canSend']).toBe(false)

      add(ref, ns('a.md'))

      expect(ref.instance['canSend']).toBe(true)
    })

    it('sends a references line after the text, uploads nothing, then clears them', async () => {
      const ref = makeComponent()
      ref.instance['inputValue'].set('compare')
      add(ref, ns('docs/readme.md'), cs('notes/todo.md'))

      await ref.instance['submit']()

      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
        content: 'compare\n\n[Files referenced: namespace:docs/readme.md, case:notes/todo.md]',
        userId: 'default-user',
      })
      expect(exchangeState.uploadFile).not.toHaveBeenCalled()
      expect(ref.instance['referencedFiles']()).toEqual([])
      expect(ref.instance['inputValue']()).toBe('')
    })

    it('sends the references alone when there is no text', async () => {
      const ref = makeComponent()
      add(ref, cs('a.md'))

      await ref.instance['submit']()

      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
        content: '[Files referenced: case:a.md]',
        userId: 'default-user',
      })
    })

    it('combines the upload mention and the references line', async () => {
      const ref = makeComponent()
      ref.instance['inputValue'].set('compare')
      attachments(ref).addFiles([new File(['x'], 'report.pdf')])
      add(ref, ns('docs/readme.md'))

      await ref.instance['submit']()

      expect(calls).toEqual(['upload', 'post'])
      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
        content:
          'compare\n\n[Files attached to the case exchange: report.pdf]\n[Files referenced: namespace:docs/readme.md]',
        userId: 'default-user',
      })
    })

    it('keeps the references when the send fails, and sends them again on the retry', async () => {
      const ref = makeComponent()
      add(ref, ns('a.md'))
      http.post.mockImplementationOnce(() => throwError(() => new Error('network down')))

      await ref.instance['submit']()
      expect(ref.instance['referencedFiles']()).toEqual([ns('a.md')])

      await ref.instance['submit']()

      expect(http.post).toHaveBeenCalledTimes(2)
      expect(ref.instance['referencedFiles']()).toEqual([])
    })

    it('drops the references on a case switch, like the staged files', () => {
      const original = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
      const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
      const ref = makeComponent()
      try {
        add(ref, ns('a.md'))

        ref.instance['reinitialise']()

        expect(ref.instance['referencedFiles']()).toEqual([])
      } finally {
        ref.destroy()
        globalThis.EventSource = original
        log.mockRestore()
      }
    })
  })

  /**
   * The reply typed and not sent is the draft of its case (#1812). The chat is rendered here (with stand-ins for the
   * heavy children, like the rewind button tests), because the effect that stores the draft runs with the view.
   */
  describe('reply draft (#1812)', () => {
    const key = (caseId: string): string => COMPOSER_DRAFT_KEY_PREFIX + caseId
    const stored = (caseId: string): string | null => localStorage.getItem(key(caseId))
    let originalEventSource: typeof EventSource
    let params: Subject<Record<string, string>>
    let sideApi: { ask: jest.Mock }

    beforeEach(() => {
      originalEventSource = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
      jest.spyOn(console, 'log').mockImplementation(() => undefined)
      params = new Subject<Record<string, string>>()
      sideApi = { ask: jest.fn().mockReturnValue(new Subject()) }
      TestBed.overrideProvider(SideQuestionApiService, { useValue: sideApi })
      TestBed.overrideProvider(ActivatedRoute, {
        useValue: { snapshot: { queryParams: { case: 'c-1', ns: 'ns-1' } }, queryParams: params },
      })
      TestBed.overrideComponent(CaseChatComponent, {
        remove: {
          imports: [
            DrawerComponent,
            ExchangeShellComponent,
            CaseUsageComponent,
            KebabMenuComponent,
            ConfirmDialogComponent,
            ComposerAttachmentsComponent,
            VoiceRecorderComponent,
          ],
        },
        add: {
          imports: [
            StubDrawerComponent,
            StubExchangeShellComponent,
            StubCaseUsageComponent,
            StubKebabMenuComponent,
            StubConfirmDialogComponent,
            StubComposerAttachmentsComponent,
            StubVoiceRecorderComponent,
          ],
        },
      })
    })

    afterEach(() => {
      globalThis.EventSource = originalEventSource
      jest.restoreAllMocks()
    })

    /** Opens the chat the way the shell does: attached and rendered, so that ngOnInit and the effects run. */
    function open(): ComponentRef<CaseChatComponent> {
      const ref = makeComponent()
      TestBed.inject(ApplicationRef).attachView(ref.hostView)
      ref.changeDetectorRef.detectChanges()
      return ref
    }

    /** Lets the effects of the chat run, which is when the draft is stored. */
    const flush = (ref: ComponentRef<CaseChatComponent>): void => ref.changeDetectorRef.detectChanges()

    it('restores the stored draft of the case in the composer when the chat opens', () => {
      localStorage.setItem(key('c-1'), 'unfinished reply')

      const ref = makeComponent()

      expect(ref.instance['inputValue']()).toBe('unfinished reply')
      expect(ref.instance['canSend']).toBe(true)
      ref.destroy()
    })

    it('starts empty when the case has no draft, or only the draft of another case', () => {
      localStorage.setItem(key('c-2'), 'another case')

      const ref = makeComponent()

      expect(ref.instance['inputValue']()).toBe('')
      ref.destroy()
    })

    it('stores what is typed under the id of the case, and removes it when the composer is blanked', () => {
      const ref = open()
      try {
        ref.instance['inputValue'].set('hello')
        flush(ref)
        expect(stored('c-1')).toBe('hello')

        ref.instance['inputValue'].set('  ')
        flush(ref)
        expect(stored('c-1')).toBeNull()
      } finally {
        ref.destroy()
      }
    })

    it('keeps one draft per case across a case switch, and gives each back when its case is shown again', () => {
      localStorage.setItem(key('c-2'), 'draft B')
      const ref = open()
      try {
        ref.instance['inputValue'].set('draft A')

        // Switched before the effect had the time to store the last keystrokes.
        params.next({ case: 'c-2' })

        expect(stored('c-1')).toBe('draft A')
        expect(ref.instance['inputValue']()).toBe('draft B')
        flush(ref)
        expect(stored('c-2')).toBe('draft B')
        expect(stored('c-1')).toBe('draft A')

        params.next({ case: 'c-1' })

        expect(ref.instance['inputValue']()).toBe('draft A')
        flush(ref)
        expect(stored('c-2')).toBe('draft B')
      } finally {
        ref.destroy()
      }
    })

    it('shows an empty composer on a case that has no draft, and does not copy the draft of the previous case', () => {
      const ref = open()
      try {
        ref.instance['inputValue'].set('draft A')

        params.next({ case: 'c-2' })
        flush(ref)

        expect(ref.instance['inputValue']()).toBe('')
        expect(stored('c-2')).toBeNull()
        expect(stored('c-1')).toBe('draft A')
      } finally {
        ref.destroy()
      }
    })

    it('removes the draft once the message is sent', async () => {
      localStorage.setItem(key('c-1'), 'hello')
      const ref = open()
      try {
        await ref.instance['submit']()
        flush(ref)

        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', { content: 'hello', userId: 'default-user' })
        expect(ref.instance['inputValue']()).toBe('')
        expect(stored('c-1')).toBeNull()
      } finally {
        ref.destroy()
      }
    })

    it('keeps the draft when the send fails', async () => {
      const error = jest.spyOn(console, 'error').mockImplementation(() => undefined)
      localStorage.setItem(key('c-1'), 'hello')
      http.post.mockReturnValueOnce(throwError(() => new Error('offline')))
      const ref = open()
      try {
        await ref.instance['submit']()
        flush(ref)

        expect(ref.instance['inputValue']()).toBe('hello')
        expect(stored('c-1')).toBe('hello')
      } finally {
        ref.destroy()
        error.mockRestore()
      }
    })

    it('removes the draft of the case a message was sent from, even when the chat moved to another case meanwhile', async () => {
      localStorage.setItem(key('c-1'), 'hello')
      localStorage.setItem(key('c-2'), 'draft B')
      const ref = open()
      try {
        const post = new Subject<object>()
        http.post.mockReturnValueOnce(post)
        const sending = ref.instance['submit']()

        // The user opens case c-2 while the send of c-1 is in flight.
        params.next({ case: 'c-2' })
        expect(ref.instance['inputValue']()).toBe('draft B')
        post.next({})
        post.complete()
        await sending
        flush(ref)

        expect(stored('c-1')).toBeNull()
        expect(ref.instance['inputValue']()).toBe('draft B')
        expect(stored('c-2')).toBe('draft B')
      } finally {
        ref.destroy()
      }
    })

    it('removes the draft of a send with files, even when the chat moved to another case meanwhile', async () => {
      localStorage.setItem(key('c-1'), 'hello')
      const ref = open()
      try {
        attachments(ref).addFiles([new File(['x'], 'report.pdf')])
        const post = new Subject<object>()
        http.post.mockReturnValueOnce(post)
        const sending = ref.instance['submit']()
        // Let the upload finish and the message be posted.
        for (let i = 0; i < 10; i++) await Promise.resolve()

        params.next({ case: 'c-2' })
        post.next({})
        post.complete()
        await sending

        expect(stored('c-1')).toBeNull()
      } finally {
        ref.destroy()
      }
    })

    it('removes the draft consumed by a /btw side question', async () => {
      localStorage.setItem(key('c-1'), '/btw what is the plan?')
      const ref = open()
      try {
        await ref.instance['submit']()
        flush(ref)

        expect(sideApi.ask).toHaveBeenCalledWith('c-1', 'what is the plan?')
        expect(stored('c-1')).toBeNull()
      } finally {
        ref.destroy()
      }
    })

    it('keeps the text of a command that could not be applied', async () => {
      localStorage.setItem(key('c-1'), '/effort high')
      const ref = open()
      try {
        // The case is not in the loaded list: the effort cannot be changed, the text stays.
        await ref.instance['submit']()
        flush(ref)

        expect(stored('c-1')).toBe('/effort high')
      } finally {
        ref.destroy()
      }
    })

    it('keeps the draft on a reopen', () => {
      localStorage.setItem(key('c-1'), 'draft')
      const ref = open()
      try {
        ref.instance['_sseStatus'].set('KILLED')

        ref.instance['reopen']()
        flush(ref)

        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/reopen', {})
        expect(ref.instance['inputValue']()).toBe('draft')
        expect(stored('c-1')).toBe('draft')
      } finally {
        ref.destroy()
      }
    })

    it('does not register as an unsent prompt: leaving loses nothing, so nothing is asked (#1788)', () => {
      const ref = open()
      try {
        ref.instance['inputValue'].set('hello')
        flush(ref)

        expect(TestBed.inject(UnsentDraftService).hasUnsentDraft()).toBe(false)
      } finally {
        ref.destroy()
      }
    })

    it('stores the last keystrokes when the chat is destroyed before its effect ran', () => {
      const ref = makeComponent()
      ref.instance['inputValue'].set('typed just before leaving')

      ref.destroy()

      expect(stored('c-1')).toBe('typed just before leaving')
    })
  })

  it('sends a plain message untouched when nothing is attached', async () => {
    const ref = makeComponent()
    ref.instance['inputValue'].set('hello')

    await ref.instance['submit']()

    expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', { content: 'hello', userId: 'default-user' })
    expect(exchangeState.uploadFile).not.toHaveBeenCalled()
  })

  describe('/btw side question', () => {
    let sideApi: { ask: jest.Mock }
    let answer: Subject<{ answer: string }>

    beforeEach(() => {
      answer = new Subject<{ answer: string }>()
      sideApi = { ask: jest.fn().mockReturnValue(answer) }
      TestBed.overrideProvider(SideQuestionApiService, { useValue: sideApi })
    })

    it('asks aside, posts nothing to the case, clears the composer and does not set the case running', async () => {
      const ref = makeComponent()
      ref.instance['inputValue'].set('/btw what is the plan?')

      await ref.instance['submit']()

      expect(sideApi.ask).toHaveBeenCalledWith('c-1', 'what is the plan?')
      expect(http.post).not.toHaveBeenCalled()
      expect(ref.instance['isRunning']()).toBe(false)
      expect(ref.instance['inputValue']()).toBe('')
      expect(ref.instance['sideQuestions'].pending()).toBe(true)

      answer.next({ answer: 'The plan is X.' })
      expect(ref.instance['sideQuestions'].answer()).toBe('The plan is X.')
      expect(ref.instance['events']()).toEqual([])
    })

    it('works while the agent runs: the case stays running and nothing is posted or interrupted', async () => {
      const ref = makeComponent()
      ref.instance['isRunning'].set(true)
      ref.instance['inputValue'].set('/btw how long will it take?')

      await ref.instance['submit']()

      expect(sideApi.ask).toHaveBeenCalledWith('c-1', 'how long will it take?')
      expect(http.post).not.toHaveBeenCalled()
      expect(ref.instance['isRunning']()).toBe(true)
      expect(ref.instance['inputValue']()).toBe('')
    })

    it('while the agent runs, any other text is not sent and stays in the composer', async () => {
      const ref = makeComponent()
      ref.instance['isRunning'].set(true)
      ref.instance['inputValue'].set('please also fix the tests')

      await ref.instance['submit']()

      expect(http.post).not.toHaveBeenCalled()
      expect(sideApi.ask).not.toHaveBeenCalled()
      expect(ref.instance['inputValue']()).toBe('please also fix the tests')
    })

    it('while the agent runs, a typed /effort command is not applied and nothing is sent', async () => {
      TestBed.inject(CaseStateService).cases.set([{ id: 'c-1', namespaceId: 'ns-1', status: 'RUNNING' } as Case])
      const ref = makeComponent()
      ref.instance['isRunning'].set(true)
      ref.instance['inputValue'].set('/effort high')

      await ref.instance['submit']()

      expect(ref.instance['composerSettings']()).toBeNull()
      expect(localStorage.getItem(COMPOSER_SETTINGS_KEY_PREFIX + 'c-1')).toBeNull()
      expect(http.post).not.toHaveBeenCalled()
      expect(ref.instance['inputValue']()).toBe('/effort high')
    })

    it('while the agent runs, staged attachments and references are not sent either', async () => {
      const ref = makeComponent()
      ref.instance['isRunning'].set(true)
      attachments(ref).addFiles([new File(['x'], 'report.pdf')])
      ref.instance['inputValue'].set('with a file')

      await ref.instance['submit']()

      expect(exchangeState.uploadFile).not.toHaveBeenCalled()
      expect(http.post).not.toHaveBeenCalled()
      expect(ref.instance['inputValue']()).toBe('with a file')
    })

    it('while the agent runs, the mic and the Continue button stay out of reach', () => {
      const ref = makeComponent()
      ref.instance['isRunning'].set(true)

      expect(ref.instance['canRecord']).toBe(false)
      ref.instance['continueAfterLimit']()
      expect(http.post).not.toHaveBeenCalled()
    })

    it('a /btw without a question asks nothing and keeps the text to be completed', async () => {
      const ref = makeComponent()
      ref.instance['inputValue'].set('/btw')

      await ref.instance['submit']()

      expect(sideApi.ask).not.toHaveBeenCalled()
      expect(http.post).not.toHaveBeenCalled()
      expect(ref.instance['inputValue']()).toBe('/btw')
    })

    it('asks nothing on a case that has ended or is gone', async () => {
      const ref = makeComponent()
      ref.instance['caseGone'].set(true)
      ref.instance['inputValue'].set('/btw still there?')

      await ref.instance['submit']()

      expect(sideApi.ask).not.toHaveBeenCalled()
      expect(ref.instance['inputValue']()).toBe('/btw still there?')
    })

    it('a new /btw replaces the previous aside', async () => {
      const second = new Subject<{ answer: string }>()
      sideApi.ask.mockReturnValueOnce(answer).mockReturnValueOnce(second)
      const ref = makeComponent()
      ref.instance['inputValue'].set('/btw first?')
      await ref.instance['submit']()
      ref.instance['inputValue'].set('/btw second?')
      await ref.instance['submit']()

      answer.next({ answer: 'stale' })

      expect(ref.instance['sideQuestions'].question()).toBe('second?')
      expect(ref.instance['sideQuestions'].answer()).toBeNull()
    })

    it('Escape dismisses the aside, and leaves the composer text alone', () => {
      const ref = makeComponent()
      ref.instance['sideQuestions'].ask('c-1', 'q')
      ref.instance['inputValue'].set('typing')
      const escape = new KeyboardEvent('keydown', { key: 'Escape', cancelable: true })

      ref.instance['onKeydown'](escape)

      expect(ref.instance['sideQuestions'].visible()).toBe(false)
      expect(escape.defaultPrevented).toBe(true)
      expect(ref.instance['inputValue']()).toBe('typing')
    })

    it('Escape does nothing special without an aside', () => {
      const ref = makeComponent()
      const escape = new KeyboardEvent('keydown', { key: 'Escape', cancelable: true })

      ref.instance['onKeydown'](escape)

      expect(escape.defaultPrevented).toBe(false)
    })

    it('a case switch closes the aside', () => {
      const original = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
      const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
      const ref = makeComponent()
      try {
        ref.instance['sideQuestions'].ask('c-1', 'q')

        ref.instance['reinitialise']()

        expect(ref.instance['sideQuestions'].visible()).toBe(false)
      } finally {
        ref.destroy()
        globalThis.EventSource = original
        log.mockRestore()
      }
    })

    it('renders the answer with the markdown of the agent messages', () => {
      const ref = makeComponent()
      ref.instance['sideQuestions'].ask('c-1', 'q')
      answer.next({ answer: 'It is **bold**' })

      expect(String(ref.instance['sideAnswerHtml']())).toContain('bold')
    })

    it('is component-scoped: each chat gets its own aside', () => {
      const a = makeComponent()
      const b = makeComponent()
      a.instance['sideQuestions'].ask('c-1', 'q')

      expect(b.instance['sideQuestions'].visible()).toBe(false)
    })
  })

  /**
   * A paste is never cancelled because files cannot be staged (#1847). The composer is rendered, with the stand-ins of
   * the heavy children: the defect was in the bindings of the template and of the host, not in the attachment service.
   */
  describe('paste in the composer (#1847)', () => {
    let originalEventSource: typeof EventSource

    beforeEach(() => {
      originalEventSource = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
      jest.spyOn(console, 'log').mockImplementation(() => undefined)
      TestBed.overrideComponent(CaseChatComponent, {
        remove: {
          imports: [
            DrawerComponent,
            ExchangeShellComponent,
            CaseUsageComponent,
            KebabMenuComponent,
            ConfirmDialogComponent,
            ComposerAttachmentsComponent,
            VoiceRecorderComponent,
          ],
        },
        add: {
          imports: [
            StubDrawerComponent,
            StubExchangeShellComponent,
            StubCaseUsageComponent,
            StubKebabMenuComponent,
            StubConfirmDialogComponent,
            StubComposerAttachmentsComponent,
            StubVoiceRecorderComponent,
          ],
        },
      })
    })

    afterEach(() => {
      globalThis.EventSource = originalEventSource
      jest.restoreAllMocks()
    })

    /** Renders the chat, so that the (paste) binding of the textarea and the document:paste host listener are live. */
    function render(): { ref: ComponentRef<CaseChatComponent>; textarea: HTMLTextAreaElement } {
      const ref = makeComponent()
      TestBed.inject(ApplicationRef).attachView(ref.hostView)
      ref.changeDetectorRef.detectChanges()
      const textarea = (ref.location.nativeElement as HTMLElement).querySelector<HTMLTextAreaElement>(
        'textarea.case-chat__input'
      )!
      return { ref, textarea }
    }

    /** A paste event as the browser fires it: cancelable, bubbling, carrying [clipboard] when there is one. */
    function pasteEvent(clipboard?: object): Event {
      const event = new Event('paste', { bubbles: true, cancelable: true })
      if (clipboard) Object.defineProperty(event, 'clipboardData', { value: clipboard })
      return event
    }

    const textClipboard = { items: [], types: ['text/plain'], files: [] }
    const imageClipboard = (extraTypes: string[] = []) => ({
      items: [
        { kind: 'file', type: 'image/png', getAsFile: () => new File(['png'], 'image.png', { type: 'image/png' }) },
      ],
      types: ['Files', ...extraTypes],
      files: [],
    })

    it('does not cancel a text paste in the textarea while the agent runs, so a /btw question can be pasted', () => {
      const { ref, textarea } = render()
      try {
        ref.instance['isRunning'].set(true)
        expect(ref.instance['canStageFiles']()).toBe(false)
        const event = pasteEvent(textClipboard)

        textarea.dispatchEvent(event)

        expect(event.defaultPrevented).toBe(false)
        expect(attachments(ref).attachments()).toEqual([])
      } finally {
        ref.destroy()
      }
    })

    it('does not cancel a paste without clipboard data while the agent runs', () => {
      const { ref, textarea } = render()
      try {
        ref.instance['isRunning'].set(true)
        const event = pasteEvent()

        textarea.dispatchEvent(event)

        expect(event.defaultPrevented).toBe(false)
      } finally {
        ref.destroy()
      }
    })

    it('does not cancel a text paste during an upload batch', () => {
      const { ref, textarea } = render()
      try {
        attachments(ref).isUploading.set(true)
        expect(ref.instance['canStageFiles']()).toBe(false)
        const event = pasteEvent(textClipboard)

        textarea.dispatchEvent(event)

        expect(event.defaultPrevented).toBe(false)
      } finally {
        ref.destroy()
      }
    })

    it('does not cancel a text paste for a user who cannot write to the case exchange', () => {
      const { ref, textarea } = render()
      try {
        exchangeState.canWriteCase.set(false)
        expect(ref.instance['canStageFiles']()).toBe(false)
        const event = pasteEvent(textClipboard)

        textarea.dispatchEvent(event)

        expect(event.defaultPrevented).toBe(false)
      } finally {
        ref.destroy()
      }
    })

    it('does not cancel nor stage a paste anywhere else on the screen while the agent runs', () => {
      const { ref } = render()
      try {
        ref.instance['isRunning'].set(true)
        const text = pasteEvent(textClipboard)
        const image = pasteEvent(imageClipboard())

        document.body.dispatchEvent(text)
        document.body.dispatchEvent(image)

        expect(text.defaultPrevented).toBe(false)
        expect(image.defaultPrevented).toBe(false)
        expect(attachments(ref).attachments()).toEqual([])
      } finally {
        ref.destroy()
      }
    })

    it('still stages an image-only clipboard when files can be staged, and cancels the default paste', () => {
      const { ref, textarea } = render()
      try {
        expect(ref.instance['canStageFiles']()).toBe(true)
        const event = pasteEvent(imageClipboard())

        textarea.dispatchEvent(event)

        expect(event.defaultPrevented).toBe(true)
        expect(attachments(ref).attachments()).toHaveLength(1)
        expect(attachments(ref).attachments()[0]!.file.name).toMatch(/^pasted-image-/)
      } finally {
        ref.destroy()
      }
    })

    it('keeps the text of a clipboard that carries an image and text, and attaches nothing', () => {
      const { ref, textarea } = render()
      try {
        const event = pasteEvent(imageClipboard(['text/plain']))

        textarea.dispatchEvent(event)

        expect(event.defaultPrevented).toBe(false)
        expect(attachments(ref).attachments()).toEqual([])
      } finally {
        ref.destroy()
      }
    })

    it('still stages an image pasted with nothing focused when files can be staged', () => {
      const { ref } = render()
      try {
        const event = pasteEvent(imageClipboard())

        document.body.dispatchEvent(event)

        expect(event.defaultPrevented).toBe(true)
        expect(attachments(ref).attachments()).toHaveLength(1)
      } finally {
        ref.destroy()
      }
    })

    it('lets a pasted /btw question be asked while the agent runs', async () => {
      const sideApi = { ask: jest.fn().mockReturnValue(new Subject()) }
      TestBed.overrideProvider(SideQuestionApiService, { useValue: sideApi })
      const { ref } = render()
      try {
        ref.instance['isRunning'].set(true)
        // What the browser does with an uncancelled paste: the text lands in the composer.
        ref.instance['inputValue'].set('/btw pasted question')

        await ref.instance['submit']()

        expect(sideApi.ask).toHaveBeenCalledWith('c-1', 'pasted question')
        expect(http.post).not.toHaveBeenCalled()
      } finally {
        ref.destroy()
      }
    })
  })

  /**
   * The chat reads its namespace once; the shell builds a new chat when the namespace changes ("Continue in a new case…" can open a
   * case of another namespace). Until then an old instance must not act on a case of the other namespace (#1887).
   */
  describe('namespace of the chat', () => {
    let original: typeof EventSource
    let params: Subject<Record<string, string>>

    beforeEach(() => {
      original = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
      jest.spyOn(console, 'log').mockImplementation(() => undefined)
      params = new Subject<Record<string, string>>()
    })

    afterEach(() => {
      globalThis.EventSource = original
      jest.restoreAllMocks()
    })

    function openOn(namespaceId: string, caseId: string): ComponentRef<CaseChatComponent> {
      TestBed.overrideProvider(ActivatedRoute, {
        useValue: { snapshot: { queryParams: { case: caseId, ns: namespaceId } }, queryParams: params },
      })
      const ref = makeComponent()
      ref.instance.ngOnInit()
      return ref
    }

    it('does not open a stream nor load the members of a case of another namespace', () => {
      const ref = openOn('ns-1', 'c-1')
      try {
        const streams = (globalThis.EventSource as unknown as jest.Mock).mock.calls.length
        memberState.listMembers.mockClear()

        params.next({ ns: 'ns-2', case: 'c-2' })

        expect(ref.instance['caseId']).toBe('c-1')
        expect(globalThis.EventSource).toHaveBeenCalledTimes(streams)
        expect(memberState.listMembers).not.toHaveBeenCalled()
      } finally {
        ref.destroy()
      }
    })

    it('still follows a case of its own namespace', () => {
      const ref = openOn('ns-1', 'c-1')
      try {
        memberState.listMembers.mockClear()

        params.next({ ns: 'ns-1', case: 'c-2' })

        expect(ref.instance['caseId']).toBe('c-2')
        expect(globalThis.EventSource).toHaveBeenLastCalledWith('/api/cases/c-2/events')
        expect(memberState.listMembers).toHaveBeenCalledWith('c-2')
      } finally {
        ref.destroy()
      }
    })

    it('follows a case when the address carries no namespace, as before', () => {
      const ref = openOn('ns-1', 'c-1')
      try {
        params.next({ case: 'c-2' })

        expect(ref.instance['caseId']).toBe('c-2')
      } finally {
        ref.destroy()
      }
    })

    it('a chat built for the new namespace loads the models, and the prompts and agents, of that namespace', () => {
      const ref = openOn('ns-2', 'c-3')
      try {
        expect(aiModels.listAvailable).toHaveBeenCalledWith('ns-2')
        expect(ref.injector.get(ComposerAutocompleteService)['namespaceId']).toBe('ns-2')
        expect(memberState.listMembers).toHaveBeenCalledWith('c-3')
      } finally {
        ref.destroy()
      }
    })
  })

  describe('model and effort of the next message', () => {
    const loadCase = (extra: Partial<Case> = {}): void => {
      TestBed.inject(CaseStateService).cases.set([{ id: 'c-1', namespaceId: 'ns-1', status: 'IDLE', ...extra } as Case])
    }
    const selected = (id: string, agentName: string) =>
      ({
        id,
        type: 'AgentSelectedEvent',
        caseId: 'c-1',
        namespaceId: 'ns-1',
        timestamp: '2026-01-01T00:00:00Z',
        agentId: `agent-${agentName}`,
        agentName,
      }) as unknown as import('@whoz-oss/agentos-api-client').CaseEvent

    it('asks nothing while the case is not in the loaded list', () => {
      const ref = makeComponent()

      expect(effectiveQuery()).toBeNull()
      ref.destroy()
    })

    it('asks for the namespace default agent in a new case, with the choices of the case', () => {
      loadCase({ modelName: 'BIG', reasoningEffort: ReasoningEffort.HIGH })
      const ref = makeComponent()

      expect(effectiveQuery()).toEqual({
        namespaceId: 'ns-1',
        agentName: null,
        modelName: 'BIG',
        reasoningEffort: ReasoningEffort.HIGH,
      })
      ref.destroy()
    })

    it('sends no model nor effort when the case chose none', () => {
      loadCase()
      const ref = makeComponent()

      expect(effectiveQuery()).toEqual({
        namespaceId: 'ns-1',
        agentName: null,
        modelName: null,
        reasoningEffort: null,
      })
      ref.destroy()
    })

    it('follows the agent of the last agent selection of the conversation', () => {
      loadCase()
      const ref = makeComponent()

      ref.instance['events'].set([selected('s-1', 'Archay'), selected('s-2', 'Sway')])

      expect(effectiveQuery()?.agentName).toBe('Sway')
      ref.destroy()
    })

    it('follows an agent typed with a leading @mention before the last selection', () => {
      loadCase()
      const ref = makeComponent()
      ref.instance['events'].set([selected('s-1', 'Sway')])

      ref.instance['inputValue'].set('@Archay hello')
      expect(effectiveQuery()?.agentName).toBe('Archay')

      ref.instance['inputValue'].set('hello @Archay')
      expect(effectiveQuery()?.agentName).toBe('Sway')
      ref.destroy()
    })

    it('follows the case when its model or effort change', () => {
      loadCase()
      const ref = makeComponent()
      expect(effectiveQuery()?.modelName).toBeNull()

      loadCase({ modelName: 'SMALL', reasoningEffort: ReasoningEffort.LOW })

      expect(effectiveQuery()).toEqual(
        expect.objectContaining({ modelName: 'SMALL', reasoningEffort: ReasoningEffort.LOW })
      )
      ref.destroy()
    })

    describe('as rendered, with the real state service', () => {
      let originalEventSource: typeof EventSource

      beforeEach(() => {
        originalEventSource = globalThis.EventSource
        globalThis.EventSource = jest.fn(() =>
          Object.assign(new EventTarget(), { close: jest.fn() })
        ) as unknown as typeof EventSource
        jest.spyOn(console, 'log').mockImplementation(() => undefined)
      })

      afterEach(() => {
        globalThis.EventSource = originalEventSource
        jest.restoreAllMocks()
      })

      /** The server answers per agent and model: the API model name says which query it was resolved for. */
      const answerFor = (_ns: string, agent?: string, model?: string) =>
        of({
          agentName: agent ?? 'Archay',
          apiModelName: `${agent ?? 'default-agent'}/${model ?? 'own-model'}`,
          effortApplies: true,
        })

      function render(): { ref: ComponentRef<CaseChatComponent>; chip: () => HTMLButtonElement } {
        TestBed.overrideProvider(NamespaceEffectiveSettingsControllerService, {
          useValue: { getNamespaceEffectiveSettings: jest.fn().mockImplementation(answerFor) },
        })
        TestBed.overrideProvider(EffectiveSettingsStateService, {
          useFactory: () => new EffectiveSettingsStateService(),
        })
        TestBed.overrideComponent(CaseChatComponent, {
          remove: {
            imports: [
              DrawerComponent,
              ExchangeShellComponent,
              CaseUsageComponent,
              KebabMenuComponent,
              ConfirmDialogComponent,
              ComposerAttachmentsComponent,
              VoiceRecorderComponent,
            ],
          },
          add: {
            imports: [
              StubDrawerComponent,
              StubExchangeShellComponent,
              StubCaseUsageComponent,
              StubKebabMenuComponent,
              StubConfirmDialogComponent,
              StubComposerAttachmentsComponent,
              StubVoiceRecorderComponent,
            ],
          },
        })
        TestBed.inject(CaseStateService).cases.set([
          { id: 'c-1', namespaceId: 'ns-1', status: 'IDLE' } as Case,
          { id: 'c-2', namespaceId: 'ns-1', status: 'IDLE', modelName: 'SMALL' } as Case,
        ])
        const ref = makeComponent()
        TestBed.inject(ApplicationRef).attachView(ref.hostView)
        ref.changeDetectorRef.detectChanges()
        const host = ref.location.nativeElement as HTMLElement
        return { ref, chip: () => host.querySelector<HTMLButtonElement>('button.case-settings__chip')! }
      }

      const text = (chip: HTMLButtonElement): string =>
        chip.querySelector('.case-settings__chip-value')?.textContent?.replace(/\s+/g, ' ').trim() ?? ''
      const settle = (ref: ComponentRef<CaseChatComponent>): void => {
        TestBed.tick()
        tick(EFFECTIVE_SETTINGS_DEBOUNCE_MS)
        ref.changeDetectorRef.detectChanges()
      }

      it('never shows the model of the previous agent when a typed @mention changes', fakeAsync(() => {
        const { ref, chip } = render()
        ref.instance['inputValue'].set('@Archay hi')
        settle(ref)
        expect(text(chip())).toBe('auto · Archay/own-model')

        ref.instance['inputValue'].set('@Sway hi')
        ref.changeDetectorRef.detectChanges()

        expect(text(chip())).toBe('default · agent default')
        expect(chip().title).not.toContain('Archay/own-model')

        settle(ref)
        expect(text(chip())).toBe('auto · Sway/own-model')
        ref.destroy()
      }))

      it('never shows the settings of the previous case, with another model, when the case switches', fakeAsync(() => {
        const { ref, chip } = render()
        settle(ref)
        expect(text(chip())).toBe('auto · default-agent/own-model')

        ref.instance['_activeCaseId'].set('c-2')
        ref.changeDetectorRef.detectChanges()

        // The new case chose SMALL: until its answer, the chip says so, with no model name of the other case.
        expect(text(chip())).toBe('default · SMALL')
        expect(chip().title).not.toContain('own-model')

        settle(ref)
        expect(text(chip())).toBe('auto · default-agent/SMALL')
        ref.destroy()
      }))
    })

    describe('in a shared case', () => {
      const members = (guest = false): MemberItem[] => [
        { id: 'u-0', email: 'me@example.com', role: 'MEMBER', guest } as MemberItem,
        { id: 'u-1', email: 'alice@example.com', role: 'ADMIN', guest: false } as MemberItem,
      ]
      const sharedChat = (guest = false): ComponentRef<CaseChatComponent> => {
        loadCase()
        const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
        userState.currentUser.set({ id: 'u-0' } as User)
        const ref = makeComponent()
        ref.instance['memberDirectory'].set(members(guest))
        shareCase(ref, 2)
        return ref
      }

      it("asks for the default agent, with the composer's choice, while no agent is addressed", () => {
        const ref = sharedChat()

        expect(effectiveQuery()).toEqual({
          namespaceId: 'ns-1',
          agentName: null,
          modelName: null,
          reasoningEffort: null,
        })
        ref.destroy()
      })

      it('asks for the agent addressed, ignoring the last selection', () => {
        const ref = sharedChat()
        ref.instance['events'].set([selected('s-1', 'Archay')])

        ref.instance['inputValue'].set('@code')
        ref.instance['onAgentSelected']({ name: 'code-review' } as import('@whoz-oss/agentos-api-client').AgentConfig)

        expect(effectiveQuery()?.agentName).toBe('code-review')
        ref.destroy()
      })

      it('asks nothing for a guest, who addresses no agent', () => {
        const ref = sharedChat(true)

        expect(effectiveQuery()).toBeNull()
        ref.destroy()
      })
    })
  })

  describe('/effort command', () => {
    const loadCase = (): void => {
      TestBed.inject(CaseStateService).cases.set([{ id: 'c-1', namespaceId: 'ns-1', status: 'IDLE' } as Case])
    }

    it('sets the effort of the composer and sends nothing to the agent', async () => {
      loadCase()
      const ref = makeComponent()
      ref.instance['inputValue'].set('/effort high')

      await ref.instance['submit']()

      expect(ref.instance['chosenEffort']()).toBe(ReasoningEffort.HIGH)
      expect(http.post).not.toHaveBeenCalled()
      expect(ref.instance['inputValue']()).toBe('')
    })

    it('keeps the text and sends nothing when the case is not in the loaded list', async () => {
      const ref = makeComponent()
      ref.instance['inputValue'].set('/effort high')

      await ref.instance['submit']()

      expect(ref.instance['chosenEffort']()).toBeNull()
      expect(http.post).not.toHaveBeenCalled()
      expect(ref.instance['inputValue']()).toBe('/effort high')
    })

    it('opens the level picker on an unknown level instead of doing nothing', async () => {
      loadCase()
      const ref = makeComponent()
      ref.instance['inputValue'].set('/effort hihg')

      await ref.instance['submit']()

      expect(ref.injector.get(ComposerAutocompleteService).effortSuggestions()).toHaveLength(EFFORT_OPTIONS.length)
      expect(ref.instance['chosenEffort']()).toBeNull()
      expect(http.post).not.toHaveBeenCalled()
    })

    it('works in a shared case too, without addressing an agent', async () => {
      loadCase()
      const ref = makeComponent()
      shareCase(ref, 2)
      ref.instance['inputValue'].set('/effort low')

      await ref.instance['submit']()

      expect(ref.instance['chosenEffort']()).toBe(ReasoningEffort.LOW)
      expect(http.post).not.toHaveBeenCalled()
      expect(ref.instance['inputValue']()).toBe('')
    })
  })

  describe('model and effort chip of a shared case (#2142)', () => {
    const loadCase = (extra: Partial<Case> = {}): void => {
      TestBed.inject(CaseStateService).cases.set([{ id: 'c-1', namespaceId: 'ns-1', status: 'IDLE', ...extra } as Case])
    }
    const members = (guest = false): MemberItem[] => [
      { id: 'u-0', email: 'me@example.com', role: 'MEMBER', guest } as MemberItem,
      { id: 'u-1', email: 'alice@example.com', role: 'ADMIN', guest: false } as MemberItem,
    ]

    /** A chat of the current user (u-0) on a case shared with one other person, with the case in the loaded list. */
    function sharedChat(guest = false, extra: Partial<Case> = {}): ComponentRef<CaseChatComponent> {
      loadCase(extra)
      const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
      userState.currentUser.set({ id: 'u-0' } as User)
      const ref = makeComponent()
      ref.instance['memberDirectory'].set(members(guest))
      shareCase(ref, 2)
      return ref
    }

    const agent = { name: 'code-review' } as import('@whoz-oss/agentos-api-client').AgentConfig
    const addressAgent = (ref: ComponentRef<CaseChatComponent>): void => {
      ref.instance['inputValue'].set('@code')
      ref.instance['onAgentSelected'](agent)
    }

    it('is usable by a member of a shared case without addressing an agent', () => {
      const ref = sharedChat()
      const autocomplete = ref.injector.get(ComposerAutocompleteService)

      expect(ref.instance['addressedAgent']()).toBeNull()
      expect(ref.instance['canChangeEffort']()).toBe(true)
      expect(autocomplete.canChangeEffort()).toBe(true)
      expect(autocomplete.canChangeModel()).toBe(true)
    })

    it('keeps the choice in the composer: no call to the case state, nothing saved on the case', () => {
      const ref = sharedChat()

      ref.instance['onModelSelected']({ model: 'BIG', label: 'BIG', description: '' })
      ref.instance['onEffortSelected'](EFFORT_OPTIONS[4]!)

      expect(ref.instance['chosenModel']()).toBe('BIG')
      expect(ref.instance['chosenEffort']()).toBe(EFFORT_OPTIONS[4]!.effort)
      expect(http.post).not.toHaveBeenCalled()
      expect(JSON.parse(localStorage.getItem(COMPOSER_SETTINGS_KEY_PREFIX + 'c-1')!)).toEqual({
        modelName: 'BIG',
        reasoningEffort: EFFORT_OPTIONS[4]!.effort,
      })
    })

    it('is inert while the agent runs, and on an ended case', () => {
      const ref = sharedChat()

      ref.instance['isRunning'].set(true)
      expect(ref.injector.get(ComposerAutocompleteService).canChangeModel()).toBe(false)

      ref.instance['isRunning'].set(false)
      ref.instance['_sseStatus'].set('KILLED')
      expect(ref.injector.get(ComposerAutocompleteService).canChangeModel()).toBe(false)
    })

    it('is inert for a guest, who cannot address an agent', () => {
      const ref = sharedChat(true)

      expect(ref.instance['canChangeEffort']()).toBe(false)
      ref.instance['onModelSelected']({ model: 'BIG', label: 'BIG', description: '' })
      expect(ref.instance['chosenModel']()).toBeNull()
      expect(localStorage.getItem(COMPOSER_SETTINGS_KEY_PREFIX + 'c-1')).toBeNull()
    })

    it('is unchanged in a solo case: usable without addressing anybody', () => {
      loadCase()
      const ref = makeComponent()
      shareCase(ref, 1)
      const autocomplete = ref.injector.get(ComposerAutocompleteService)

      expect(autocomplete.canChangeEffort()).toBe(true)
      expect(autocomplete.canChangeModel()).toBe(true)
    })

    it('forgets an open /model picker when the case becomes shared', () => {
      loadCase()
      const ref = makeComponent()
      const autocomplete = ref.injector.get(ComposerAutocompleteService)
      autocomplete.modelSuggestions.set([AGENT_MODEL_CHOICE])

      shareCase(ref, 2)

      expect(autocomplete.modelSuggestions()).toEqual([])
    })

    describe('the choice and the default of the case', () => {
      it('starts from the default the case was created with', () => {
        const ref = sharedChat(false, { modelName: 'SMALL', reasoningEffort: ReasoningEffort.LOW })

        expect(ref.instance['chosenModel']()).toBe('SMALL')
        expect(ref.instance['chosenEffort']()).toBe(ReasoningEffort.LOW)
      })

      it('lets the own choice win over the default, field by field once one is made', () => {
        const ref = sharedChat(false, { modelName: 'SMALL', reasoningEffort: ReasoningEffort.LOW })

        ref.instance['onModelSelected']({ model: 'BIG', label: 'BIG', description: '' })

        expect(ref.instance['chosenModel']()).toBe('BIG')
        // The effort the choice was made on is kept next to it.
        expect(ref.instance['chosenEffort']()).toBe(ReasoningEffort.LOW)
      })

      it("lets the user go back to each agent's own model, over a default of the case", () => {
        const ref = sharedChat(false, { modelName: 'SMALL' })

        ref.instance['onModelSelected'](AGENT_MODEL_CHOICE)

        expect(ref.instance['chosenModel']()).toBeNull()
      })

      it('asks the effective settings of what is chosen', () => {
        const ref = sharedChat(false, { modelName: 'SMALL' })
        ref.instance['onEffortSelected'](EFFORT_OPTIONS[4]!)

        expect(effectiveQuery()).toEqual(
          expect.objectContaining({ modelName: 'SMALL', reasoningEffort: EFFORT_OPTIONS[4]!.effort })
        )
      })

      it('remembers the choice of the case, which survives a reload of the chat', () => {
        const first = sharedChat()
        first.instance['onModelSelected']({ model: 'BIG', label: 'BIG', description: '' })
        first.destroy()

        const second = makeComponent()

        expect(second.instance['chosenModel']()).toBe('BIG')
      })

      it('reads the choice of the case on display again when the chat moves to it', () => {
        const ref = sharedChat()
        ref.instance['onModelSelected']({ model: 'BIG', label: 'BIG', description: '' })
        const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
        const original = globalThis.EventSource
        globalThis.EventSource = jest.fn(() =>
          Object.assign(new EventTarget(), { close: jest.fn() })
        ) as unknown as typeof EventSource
        try {
          ref.instance['caseId'] = 'c-2'
          ref.instance['reinitialise']()
          expect(ref.instance['chosenModel']()).toBeNull()

          ref.instance['caseId'] = 'c-1'
          ref.instance['reinitialise']()
          expect(ref.instance['chosenModel']()).toBe('BIG')
        } finally {
          globalThis.EventSource = original
          log.mockRestore()
        }
      })
    })

    describe('a model that the picker no longer lists (AC12)', () => {
      /** The models the namespace offers, as the chat reads them once loaded. */
      const loadModels = (ref: ComponentRef<CaseChatComponent>, ...values: string[]): void => {
        ref.instance['availableModels'].set(values.map((value) => ({ value, label: value })))
        ref.instance['modelsLoaded'].set(true)
      }
      const store = (modelName: string | null, reasoningEffort: ReasoningEffort | null): void =>
        localStorage.setItem(COMPOSER_SETTINGS_KEY_PREFIX + 'c-1', JSON.stringify({ modelName, reasoningEffort }))

      /**
       * The chat rendered, so that its effects run (they run with the view), and opened: the models of the namespace
       * (BIG, SMALL, claude-haiku, claude-opus) are read as ngOnInit does.
       */
      function renderChat(): { ref: ComponentRef<CaseChatComponent> } {
        const original = globalThis.EventSource
        globalThis.EventSource = jest.fn(() =>
          Object.assign(new EventTarget(), { close: jest.fn() })
        ) as unknown as typeof EventSource
        jest.spyOn(console, 'log').mockImplementation(() => undefined)
        TestBed.overrideComponent(CaseChatComponent, {
          remove: {
            imports: [
              DrawerComponent,
              ExchangeShellComponent,
              CaseUsageComponent,
              KebabMenuComponent,
              ConfirmDialogComponent,
              ComposerAttachmentsComponent,
              VoiceRecorderComponent,
            ],
          },
          add: {
            imports: [
              StubDrawerComponent,
              StubExchangeShellComponent,
              StubCaseUsageComponent,
              StubKebabMenuComponent,
              StubConfirmDialogComponent,
              StubComposerAttachmentsComponent,
              StubVoiceRecorderComponent,
            ],
          },
        })
        loadCase()
        const ref = makeComponent()
        try {
          TestBed.inject(ApplicationRef).attachView(ref.hostView)
          ref.changeDetectorRef.detectChanges()
          // The effect that drops the stale model wrote a signal: one more pass settles the view.
          ref.changeDetectorRef.detectChanges()
        } finally {
          globalThis.EventSource = original
        }
        return { ref }
      }
      const askAgent = async (ref: ComponentRef<CaseChatComponent>): Promise<Record<string, unknown>> => {
        addressAgent(ref)
        ref.instance['inputValue'].set('@code-review hi')
        await ref.instance['submit']()
        return http.post.mock.calls[0]![1] as Record<string, unknown>
      }

      it('drops a stored model that is gone, keeps its effort, and sends no model with the message', async () => {
        store('GONE', ReasoningEffort.HIGH)
        const ref = sharedChat()
        loadModels(ref, 'BIG', 'SMALL')

        expect(ref.instance['chosenModel']()).toBeNull()
        expect(ref.instance['chosenEffort']()).toBe(ReasoningEffort.HIGH)
        const body = await askAgent(ref)

        expect(body).toMatchObject({ mode: 'AGENT', reasoningEffort: ReasoningEffort.HIGH })
        expect(body).not.toHaveProperty('modelName')
      })

      it('rewrites the stored choice without the model that is gone', () => {
        store('GONE', ReasoningEffort.HIGH)
        const { ref } = renderChat()
        try {
          expect(JSON.parse(localStorage.getItem(COMPOSER_SETTINGS_KEY_PREFIX + 'c-1')!)).toEqual({
            modelName: null,
            reasoningEffort: ReasoningEffort.HIGH,
          })
          expect(ref.instance['composerSettings']()).toEqual({ modelName: null, reasoningEffort: ReasoningEffort.HIGH })
        } finally {
          ref.destroy()
        }
      })

      it('removes the stored choice when the model that is gone was all of it', () => {
        store('GONE', null)
        const { ref } = renderChat()
        try {
          expect(localStorage.getItem(COMPOSER_SETTINGS_KEY_PREFIX + 'c-1')).toBeNull()
          expect(ref.instance['chosenModel']()).toBeNull()
        } finally {
          ref.destroy()
        }
      })

      it('keeps a stored model that the loaded models list', () => {
        store('BIG', ReasoningEffort.LOW)
        const { ref } = renderChat()
        try {
          expect(JSON.parse(localStorage.getItem(COMPOSER_SETTINGS_KEY_PREFIX + 'c-1')!)).toEqual({
            modelName: 'BIG',
            reasoningEffort: ReasoningEffort.LOW,
          })
          expect(ref.instance['chosenModel']()).toBe('BIG')
        } finally {
          ref.destroy()
        }
      })

      it('does not send a case default model that is gone either', async () => {
        const ref = sharedChat(false, { modelName: 'GONE' })
        loadModels(ref, 'BIG')

        expect(ref.instance['chosenModel']()).toBeNull()
        const body = await askAgent(ref)

        expect(body).not.toHaveProperty('modelName')
      })

      it('asks the effective settings of what will run, not of the model that is gone', () => {
        store('GONE', null)
        const ref = sharedChat()

        loadModels(ref, 'BIG')

        expect(effectiveQuery()).toEqual(expect.objectContaining({ modelName: null }))
      })

      it('keeps a model that is listed, whatever its case', async () => {
        store('big', null)
        const ref = sharedChat()
        loadModels(ref, 'BIG')

        expect(ref.instance['chosenModel']()).toBe('big')
        const body = await askAgent(ref)

        expect(body).toMatchObject({ modelName: 'big' })
      })

      it('leaves the choice alone until the models are loaded, and when none could be read', async () => {
        store('GONE', null)
        const ref = sharedChat()

        expect(ref.instance['chosenModel']()).toBe('GONE')
        expect(localStorage.getItem(COMPOSER_SETTINGS_KEY_PREFIX + 'c-1')).not.toBeNull()
        // The server falls back to the agent's own model when it does not resolve: the message goes.
        const body = await askAgent(ref)
        expect(body).toMatchObject({ modelName: 'GONE' })
      })

      it('lets the user pick a listed model again after the stale one was dropped', () => {
        store('GONE', ReasoningEffort.LOW)
        const ref = sharedChat()
        loadModels(ref, 'BIG')

        ref.instance['onModelSelected']({ model: 'BIG', label: 'BIG', description: '' })

        expect(ref.instance['chosenModel']()).toBe('BIG')
        expect(ref.instance['chosenEffort']()).toBe(ReasoningEffort.LOW)
      })
    })

    describe('what travels with the message', () => {
      it('sends the choice with a message addressed to an agent of a shared case', async () => {
        const ref = sharedChat()
        ref.instance['onModelSelected']({ model: 'BIG', label: 'BIG', description: '' })
        ref.instance['onEffortSelected'](EFFORT_OPTIONS[4]!)
        addressAgent(ref)
        ref.instance['inputValue'].set('@code-review check this')

        await ref.instance['submit']()

        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
          content: '@code-review check this',
          userId: 'default-user',
          mode: 'AGENT',
          agentName: 'code-review',
          modelName: 'BIG',
          reasoningEffort: EFFORT_OPTIONS[4]!.effort,
        })
      })

      it('sends the choice with the message of a solo case', async () => {
        loadCase()
        const ref = makeComponent()
        ref.instance['onEffortSelected'](EFFORT_OPTIONS[3]!)
        ref.instance['inputValue'].set('hello')

        await ref.instance['submit']()

        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
          content: 'hello',
          userId: 'default-user',
          reasoningEffort: EFFORT_OPTIONS[3]!.effort,
        })
      })

      it('sends the default of the case when nothing was chosen in the composer', async () => {
        const ref = sharedChat(false, { modelName: 'SMALL' })
        addressAgent(ref)
        ref.instance['inputValue'].set('@code-review hi')

        await ref.instance['submit']()

        expect(http.post.mock.calls[0]![1]).toMatchObject({ mode: 'AGENT', modelName: 'SMALL' })
      })

      it('sends nothing of it with a message for the people only', async () => {
        const ref = sharedChat()
        ref.instance['onModelSelected']({ model: 'BIG', label: 'BIG', description: '' })
        ref.instance['onEffortSelected'](EFFORT_OPTIONS[4]!)
        ref.instance['inputValue'].set('hello team')

        await ref.instance['submit']()

        const body = http.post.mock.calls[0]![1] as Record<string, unknown>
        expect(body['mode']).toBe('HUMAN')
        expect(body).not.toHaveProperty('modelName')
        expect(body).not.toHaveProperty('reasoningEffort')
      })

      it('sends nothing of it with the answer to a question of the agent', () => {
        loadCase()
        const ref = makeComponent()
        ref.instance['onModelSelected']({ model: 'BIG', label: 'BIG', description: '' })

        ref.instance['onQuestionAnswered']({ id: 'q-1' } as never, 'blue')

        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', { content: 'blue', answerToEventId: 'q-1' })
      })

      it('sends the choice with a voice message', async () => {
        const ref = sharedChat()
        ref.instance['onModelSelected']({ model: 'BIG', label: 'BIG', description: '' })
        let settings: unknown
        const start = jest.spyOn(ref.instance['voice'], 'start').mockImplementation((_target, handlers) => {
          settings = handlers.messageSettings?.()
          return Promise.resolve()
        })

        ref.instance['startRecording']()

        expect(start).toHaveBeenCalled()
        expect(settings).toEqual({ modelName: 'BIG' })
      })
    })

    describe('as rendered', () => {
      let originalEventSource: typeof EventSource

      beforeEach(() => {
        originalEventSource = globalThis.EventSource
        globalThis.EventSource = jest.fn(() =>
          Object.assign(new EventTarget(), { close: jest.fn() })
        ) as unknown as typeof EventSource
        jest.spyOn(console, 'log').mockImplementation(() => undefined)
      })

      afterEach(() => {
        globalThis.EventSource = originalEventSource
        jest.restoreAllMocks()
      })

      /** Renders the chat of u-0 on a case shared with u-1 (the members are read when it opens). */
      function render(guest = false): { ref: ComponentRef<CaseChatComponent>; chip: () => HTMLButtonElement } {
        TestBed.overrideComponent(CaseChatComponent, {
          remove: {
            imports: [
              DrawerComponent,
              ExchangeShellComponent,
              CaseUsageComponent,
              KebabMenuComponent,
              ConfirmDialogComponent,
              ComposerAttachmentsComponent,
              VoiceRecorderComponent,
            ],
          },
          add: {
            imports: [
              StubDrawerComponent,
              StubExchangeShellComponent,
              StubCaseUsageComponent,
              StubKebabMenuComponent,
              StubConfirmDialogComponent,
              StubComposerAttachmentsComponent,
              StubVoiceRecorderComponent,
            ],
          },
        })
        loadCase()
        const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
        userState.currentUser.set({ id: 'u-0' } as User)
        memberState.listMembers.mockReturnValue(of(members(guest)))
        const ref = makeComponent()
        TestBed.inject(ApplicationRef).attachView(ref.hostView)
        ref.changeDetectorRef.detectChanges()
        const host = ref.location.nativeElement as HTMLElement
        return { ref, chip: () => host.querySelector<HTMLButtonElement>('button.case-settings__chip')! }
      }

      it('enables the chip of a member of a shared case with an empty composer', () => {
        const { ref, chip } = render()
        try {
          expect(ref.instance['teamChat']()).toBe(true)
          expect(ref.instance['addressedAgent']()).toBeNull()
          expect(chip().disabled).toBe(false)
          expect(chip().title).toContain('Reasoning effort and AI model')
        } finally {
          ref.destroy()
        }
      })

      it('disables the chip while the agent runs', () => {
        const { ref, chip } = render()
        try {
          ref.instance['isRunning'].set(true)
          ref.changeDetectorRef.detectChanges()

          expect(chip().disabled).toBe(true)
          expect(ref.injector.get(ComposerAutocompleteService).canChangeModel()).toBe(false)
        } finally {
          ref.destroy()
        }
      })

      it('disables the chip for a guest', () => {
        const { ref, chip } = render(true)
        try {
          expect(ref.instance['isGuest']()).toBe(true)
          expect(chip()?.disabled ?? true).toBe(true)
        } finally {
          ref.destroy()
        }
      })
    })
  })

  describe('/model command', () => {
    const MODELS = [null, 'BIG', 'SMALL', 'claude-haiku', 'claude-opus']
    const loadCase = (extra: Partial<Case> = {}): void => {
      TestBed.inject(CaseStateService).cases.set([{ id: 'c-1', namespaceId: 'ns-1', status: 'IDLE', ...extra } as Case])
    }
    const open = (): ComponentRef<CaseChatComponent> => {
      const original = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
      const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
      const ref = makeComponent()
      ref.instance.ngOnInit()
      globalThis.EventSource = original
      log.mockRestore()
      return ref
    }

    it('loads the chat models of the namespace once the chat opens, transcription model left out', () => {
      const ref = open()

      expect(aiModels.listAvailable).toHaveBeenCalledWith('ns-1')
      expect(ref.instance['modelChoiceList']().map((c) => c.model)).toEqual(MODELS)
      ref.destroy()
    })

    it('sets the model of the composer and sends nothing to the agent', async () => {
      loadCase()
      const ref = open()
      ref.instance['inputValue'].set('/model big')

      await ref.instance['submit']()

      expect(ref.instance['chosenModel']()).toBe('BIG')
      expect(http.post).not.toHaveBeenCalled()
      expect(ref.instance['inputValue']()).toBe('')
      ref.destroy()
    })

    it('goes back to each agents own model with /model agent', async () => {
      loadCase({ modelName: 'BIG' })
      const ref = open()
      ref.instance['inputValue'].set('/model agent')

      await ref.instance['submit']()

      expect(ref.instance['chosenModel']()).toBeNull()
      expect(http.post).not.toHaveBeenCalled()
      ref.destroy()
    })

    it('picking the way back in the picker clears the choice, over the default of the case', () => {
      loadCase({ modelName: 'BIG' })
      const ref = makeComponent()

      ref.instance['onModelSelected'](AGENT_MODEL_CHOICE)

      expect(ref.instance['chosenModel']()).toBeNull()
    })

    it('picking from the chip keeps the text of the composer: nothing typed is lost', () => {
      loadCase()
      const ref = makeComponent()
      ref.instance['inputValue'].set('hello world')

      ref.instance['onModelSelected']({ model: 'BIG', label: 'BIG', description: '' })
      ref.instance['onEffortSelected'](EFFORT_OPTIONS[4]!)

      expect(ref.instance['chosenModel']()).toBe('BIG')
      expect(ref.instance['chosenEffort']()).toBe(EFFORT_OPTIONS[4]!.effort)
      expect(ref.instance['inputValue']()).toBe('hello world')
    })

    it('picking after typing the command removes the command', () => {
      loadCase()
      const ref = makeComponent()

      ref.instance['inputValue'].set('/model')
      ref.instance['onModelSelected']({ model: 'BIG', label: 'BIG', description: '' })
      expect(ref.instance['inputValue']()).toBe('')

      ref.instance['inputValue'].set('/effort h')
      ref.instance['onEffortSelected'](EFFORT_OPTIONS[4]!)
      expect(ref.instance['inputValue']()).toBe('')
    })

    it('keeps the text and sends nothing when the case is not in the loaded list', async () => {
      const ref = open()
      ref.instance['inputValue'].set('/model BIG')

      await ref.instance['submit']()

      expect(ref.instance['chosenModel']()).toBeNull()
      expect(http.post).not.toHaveBeenCalled()
      expect(ref.instance['inputValue']()).toBe('/model BIG')
      ref.destroy()
    })

    it('opens the model picker on an unknown or missing name instead of doing nothing', async () => {
      loadCase()
      const ref = open()
      const autocomplete = ref.injector.get(ComposerAutocompleteService)

      for (const text of ['/model nope', '/model']) {
        autocomplete.modelSuggestions.set([])
        ref.instance['inputValue'].set(text)
        await ref.instance['submit']()
        expect(autocomplete.modelSuggestions().map((c) => c.model)).toEqual(MODELS)
      }
      expect(ref.instance['chosenModel']()).toBeNull()
      expect(http.post).not.toHaveBeenCalled()
      ref.destroy()
    })

    it('is not a command when the text only mentions it: the message still goes to the agent', async () => {
      loadCase()
      const ref = open()
      ref.instance['inputValue'].set('which /model should I use?')

      await ref.instance['submit']()

      expect(ref.instance['chosenModel']()).toBeNull()
      expect(http.post).toHaveBeenCalledTimes(1)
      ref.destroy()
    })

    it('is not offered on an ended case', () => {
      loadCase({ status: CaseStatusEnum.KILLED })
      const ref = open()
      ref.instance['_sseStatus'].set('KILLED')
      const autocomplete = ref.injector.get(ComposerAutocompleteService)

      autocomplete.onInput('/model', ref.instance['inputValue'])

      expect(autocomplete.modelSuggestions()).toEqual([])
      ref.destroy()
    })

    it('lets the user choose a model, then address an agent: the choice goes with that message', async () => {
      loadCase()
      const ref = open()
      ref.instance['inputValue'].set('/model BIG')
      await ref.instance['submit']()
      ref.instance['inputValue'].set('@reviewer check this')

      await ref.instance['submit']()

      expect(http.post).toHaveBeenCalledTimes(1)
      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
        content: '@reviewer check this',
        userId: 'default-user',
        modelName: 'BIG',
      })
      ref.destroy()
    })
  })

  it('a failed message send keeps the text and the uploaded chips for a retry', async () => {
    const ref = makeComponent()
    ref.instance['inputValue'].set('analyse this file')
    attachments(ref).addFiles([new File(['x'], 'report.pdf')])
    http.post.mockImplementationOnce(() => {
      calls.push('post')
      return throwError(() => new Error('network down'))
    })

    await ref.instance['submit']()

    expect(ref.instance['inputValue']()).toBe('analyse this file')
    expect(attachments(ref).attachments()[0]!.status).toBe('uploaded')

    await ref.instance['submit']()

    // The retry does not re-upload (chip already uploaded) and sends the same content.
    expect(exchangeState.uploadFile).toHaveBeenCalledTimes(1)
    expect(http.post).toHaveBeenCalledTimes(2)
    expect(ref.instance['inputValue']()).toBe('')
    expect(attachments(ref).attachments()).toEqual([])
  })

  it('a case switch during the upload aborts the send', async () => {
    const ref = makeComponent()
    ref.instance['inputValue'].set('draft written for the old case')
    attachments(ref).addFiles([new File(['x'], 'a.pdf')])
    exchangeState.uploadFile.mockImplementation(async () => {
      // Simulates reinitialise() firing on a sidebar case switch mid-upload.
      ref.instance['caseId'] = 'c-2'
      attachments(ref).reset()
      return { success: true }
    })

    await ref.instance['submit']()

    expect(http.post).not.toHaveBeenCalled()
  })

  it('is not re-entrant: a second submit while one is in flight does not double-send', async () => {
    const ref = makeComponent()
    ref.instance['inputValue'].set('analyse this file')
    attachments(ref).addFiles([new File(['x'], 'report.pdf')])
    let resolveUpload!: (v: { success: boolean }) => void
    exchangeState.uploadFile.mockReturnValue(new Promise<{ success: boolean }>((resolve) => (resolveUpload = resolve)))

    const first = ref.instance['submit']()
    await ref.instance['submit']() // fired while the first is still awaiting the upload
    resolveUpload({ success: true })
    await first

    expect(exchangeState.uploadFile).toHaveBeenCalledTimes(1)
    expect(http.post).toHaveBeenCalledTimes(1)
  })

  it('canSend is false while uploading or on a terminal case, even with attachments staged', () => {
    const ref = makeComponent()
    attachments(ref).addFiles([new File(['x'], 'a.pdf')])
    expect(ref.instance['canSend']).toBe(true)

    attachments(ref).isUploading.set(true)
    expect(ref.instance['canSend']).toBe(false)

    attachments(ref).isUploading.set(false)
    // isTerminal is now a computed derived from _sseStatus; drive it via the signal.
    ref.instance['_sseStatus'].set('KILLED')
    expect(ref.instance['canSend']).toBe(false)
  })

  describe('cost pause in the composer', () => {
    // Placement in the composer and the focus on the pause are covered by case-chat.cost-pause.spec.ts, which renders
    // the real template: this spec never does.
    it('owns one run cost state per chat', () => {
      const ref = makeComponent()
      const other = makeComponent()
      expect(ref.injector.get(CaseRunCostStateService)).not.toBe(other.injector.get(CaseRunCostStateService))
    })
  })

  describe('project of the case in the header (#2121)', () => {
    const projects = () =>
      TestBed.inject(ProjectStateService) as unknown as { projects: ReturnType<typeof signal<unknown[]>> }
    const cases = () =>
      (TestBed.inject(CaseStateService) as unknown as { cases: ReturnType<typeof signal<unknown[]>> }).cases

    it('names the project the open case is in', () => {
      const ref = makeComponent()
      cases().set([{ id: 'c-1', namespaceId: 'ns-1', projectId: 'p-1' }])
      projects().projects.set([{ id: 'p-1', name: 'Roadmap' }])

      expect(ref.instance['projectName']()).toBe('Roadmap')
    })

    it('names nothing for a case at namespace level', () => {
      const ref = makeComponent()
      cases().set([{ id: 'c-1', namespaceId: 'ns-1', projectId: null }])
      projects().projects.set([{ id: 'p-1', name: 'Roadmap' }])

      expect(ref.instance['projectName']()).toBeNull()
    })

    it('names nothing while the list of projects has not arrived, rather than a placeholder', () => {
      const ref = makeComponent()
      cases().set([{ id: 'c-1', namespaceId: 'ns-1', projectId: 'p-1' }])

      expect(ref.instance['projectName']()).toBeNull()
    })
  })

  describe('status of the case in the header glyph', () => {
    it.each([
      ['RUNNING', 'Agent at work'],
      ['PENDING', 'Starting'],
      ['CREATED', 'Starting'],
      ['IDLE', 'Waiting for your message'],
      ['KILLED', 'Stopped'],
      ['ERROR', 'Ended with an error'],
      ['SOMETHING_ELSE', 'Waiting for your message'],
    ])('says %s in words: %s', (status, label) => {
      const ref = makeComponent()
      ref.instance['_sseStatus'].set(status)

      expect(ref.instance['statusLabel']()).toBe(label)
    })

    it('says the case is waiting for a message before any status is known', () => {
      const ref = makeComponent()

      expect(ref.instance['statusLabel']()).toBe('Waiting for your message')
    })
  })

  describe('case header overflow menu', () => {
    /** Keys of the menu, a separator being told as `sep`. */
    const keysOf = (ref: ComponentRef<CaseChatComponent>): string[] =>
      ref.instance['caseMenuItems']().map((i: { key: string; variant?: string }) =>
        i.variant === 'separator' ? 'sep' : i.key
      )

    it('offers usage, Copy case ID, then labelled danger items for stop and delete', () => {
      const ref = makeComponent()
      const items = ref.instance['caseMenuItems']()
      expect(keysOf(ref)).toEqual(['usage', 'copyId', 'debugExport', 'sep', 'stop', 'delete'])
      expect(
        items
          .filter((i: { variant?: string }) => i.variant !== 'separator')
          .map((i: { key: string; label: string }) => [i.key, i.label])
      ).toEqual([
        ['usage', 'Hide usage'],
        ['copyId', 'Copy case ID'],
        ['debugExport', 'Download debug export'],
        ['stop', 'Stop case'],
        ['delete', 'Delete case'],
      ])
      expect(items.filter((i: { key: string }) => ['stop', 'delete'].includes(i.key))).toEqual([
        expect.objectContaining({ variant: 'danger' }),
        expect.objectContaining({ variant: 'danger' }),
      ])
    })

    it('offers Continue in a new case… after usage, and not as a danger item, when the shell allows it', () => {
      const ref = makeComponent()
      ref.setInput('canContinue', true)

      const items = ref.instance['caseMenuItems']()

      expect(keysOf(ref)).toEqual(['usage', 'copyId', 'debugExport', 'continue', 'sep', 'stop', 'delete'])
      expect(items[3]).toEqual({ key: 'continue', label: 'Continue in a new case…', icon: 'drive_file_move' })
    })

    it('does not offer it by default, nor when the shell does not allow it', () => {
      const ref = makeComponent()
      expect(ref.instance['caseMenuItems']().map((i: { key: string }) => i.key)).not.toContain('continue')

      ref.setInput('canContinue', false)

      expect(ref.instance['caseMenuItems']().map((i: { key: string }) => i.key)).not.toContain('continue')
    })

    it('does not offer it to a guest, who only gets the harmless items', () => {
      const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
      userState.currentUser.set({ id: 'u-0' } as User)
      const ref = makeComponent()
      ref.setInput('canContinue', true)
      ref.instance['memberDirectory'].set([{ id: 'u-0', role: 'MEMBER', guest: true } as MemberItem])

      expect(ref.instance['isGuest']()).toBe(true)
      expect(ref.instance['caseMenuItems']().map((i: { key: string }) => i.key)).not.toContain('continue')
    })

    it('asks the shell to continue the case, and opens no confirmation nor sends anything', () => {
      const ref = makeComponent()
      ref.setInput('canContinue', true)
      const requested: string[] = []
      ref.instance.continueRequested.subscribe((id) => requested.push(id))

      ref.instance['onCaseMenuAction']('continue')

      expect(requested).toEqual(['c-1'])
      expect(ref.instance['confirmingKill']()).toBe(false)
      expect(ref.instance['confirmingDelete']()).toBe(false)
      expect(http.post).not.toHaveBeenCalled()
    })

    it('opens the confirmations, never acting directly', () => {
      const ref = makeComponent()
      ref.instance['onCaseMenuAction']('stop')
      expect(ref.instance['confirmingKill']()).toBe(true)
      ref.instance['onCaseMenuAction']('delete')
      expect(ref.instance['confirmingDelete']()).toBe(true)
      expect(http.post).not.toHaveBeenCalled()
    })

    it('says Show usage when the strip is hidden, and toggles the preference from the menu', () => {
      const ref = makeComponent()
      expect(ref.instance['caseMenuItems']()[0]).toEqual(expect.objectContaining({ key: 'usage', label: 'Hide usage' }))

      ref.instance['onCaseMenuAction']('usage')
      expect(setShowUsage).toHaveBeenLastCalledWith(false)

      showUsage.set(false)
      expect(ref.instance['caseMenuItems']()[0]).toEqual(expect.objectContaining({ key: 'usage', label: 'Show usage' }))
      ref.instance['onCaseMenuAction']('usage')
      expect(setShowUsage).toHaveBeenLastCalledWith(true)
    })

    it('offers a guest the usage, Copy case ID and debug export items only: no Continue, Stop nor Delete', () => {
      const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
      userState.currentUser.set({ id: 'u-0' } as User)
      const ref = makeComponent()
      ref.setInput('canContinue', true)
      ref.instance['memberDirectory'].set([{ id: 'u-0', role: 'MEMBER', guest: true } as MemberItem])

      expect(keysOf(ref)).toEqual(['usage', 'copyId', 'debugExport'])
    })

    describe('Copy case ID', () => {
      let writeText: jest.Mock

      beforeEach(() => {
        writeText = jest.fn().mockResolvedValue(undefined)
        Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })
      })

      afterEach(() => jest.useRealTimers())

      it('copies the reference of the case and announces it, then clears the announcement', async () => {
        jest.useFakeTimers()
        const ref = makeComponent()

        ref.instance['onCaseMenuAction']('copyId')
        for (let i = 0; i < 10; i++) await Promise.resolve()

        expect(writeText).toHaveBeenCalledWith('agentos://case/c-1')
        expect(ref.instance['copyAnnouncement']()).toBe('Case ID copied')
        // Nothing else happened: no confirmation, no request.
        expect(ref.instance['confirmingKill']()).toBe(false)
        expect(ref.instance['confirmingDelete']()).toBe(false)
        expect(http.post).not.toHaveBeenCalled()

        jest.advanceTimersByTime(2000)
        expect(ref.instance['copyAnnouncement']()).toBe('')
      })

      it('is available to a guest', async () => {
        const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
        userState.currentUser.set({ id: 'u-0' } as User)
        const ref = makeComponent()
        ref.instance['memberDirectory'].set([{ id: 'u-0', role: 'MEMBER', guest: true } as MemberItem])

        ref.instance['onCaseMenuAction']('copyId')
        await Promise.resolve()

        expect(writeText).toHaveBeenCalledWith('agentos://case/c-1')
      })
    })

    describe('Download debug export', () => {
      let createObjectURL: jest.Mock
      let clicked: HTMLAnchorElement[]

      beforeEach(() => {
        clicked = []
        // jsdom implements neither createObjectURL nor revokeObjectURL.
        createObjectURL = jest.fn(() => 'blob:http://localhost/debug-export')
        Object.defineProperty(URL, 'createObjectURL', { configurable: true, writable: true, value: createObjectURL })
        Object.defineProperty(URL, 'revokeObjectURL', { configurable: true, writable: true, value: jest.fn() })
        jest.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
          clicked.push(this)
        })
      })

      afterEach(() => jest.restoreAllMocks())

      it('downloads the archive under the name the server gave it, and is offered again once done', () => {
        const pending = new Subject<{ blob: Blob; fileName: string }>()
        const download = jest.spyOn(TestBed.inject(CaseDebugExportService), 'download').mockReturnValue(pending)
        const ref = makeComponent()

        ref.instance['onCaseMenuAction']('debugExport')

        expect(download).toHaveBeenCalledWith('c-1')
        const waiting = ref.instance['caseMenuItems']().find((i: { key: string }) => i.key === 'debugExport')
        expect(waiting).toEqual(expect.objectContaining({ label: 'Preparing debug export…', disabled: true }))
        // A second click while it is prepared asks nothing more.
        ref.instance['onCaseMenuAction']('debugExport')
        expect(download).toHaveBeenCalledTimes(1)

        pending.next({ blob: new Blob(['zip'], { type: 'application/zip' }), fileName: 'agentos-case-c-1-debug.zip' })
        pending.complete()

        expect(clicked.map((anchor) => anchor.download)).toEqual(['agentos-case-c-1-debug.zip'])
        const ready = ref.instance['caseMenuItems']().find((i: { key: string }) => i.key === 'debugExport')
        expect(ready).toEqual({ key: 'debugExport', label: 'Download debug export', icon: 'bug_report' })
        expect(ref.instance['confirmingKill']()).toBe(false)
        expect(ref.instance['confirmingDelete']()).toBe(false)
      })

      it('says under the composer that the export failed, with the status', () => {
        jest
          .spyOn(TestBed.inject(CaseDebugExportService), 'download')
          .mockReturnValue(throwError(() => ({ status: 500 })))
        const ref = makeComponent()

        ref.instance['onCaseMenuAction']('debugExport')

        expect(ref.instance['sendError']()).toBe('The debug export could not be prepared (HTTP 500). Try again.')
        expect(clicked).toEqual([])
        expect(ref.instance['exportingDebug']()).toBe(false)
      })
    })

    it('disables stop once the case has ended', () => {
      const ref = makeComponent()
      ref.instance['_sseStatus'].set('KILLED')
      const stop = ref.instance['caseMenuItems']().find((i: { key: string }) => i.key === 'stop')
      expect(stop?.disabled).toBe(true)
      ref.instance['onCaseMenuAction']('stop')
      expect(ref.instance['confirmingKill']()).toBe(false)
    })
  })

  describe('phone layout of the case bar', () => {
    let phone$: BehaviorSubject<{ matches: boolean }>
    let originalEventSource: typeof EventSource

    beforeEach(() => {
      originalEventSource = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
      jest.spyOn(console, 'log').mockImplementation(() => undefined)
      phone$ = new BehaviorSubject({ matches: true })
      TestBed.overrideProvider(BreakpointObserver, { useValue: { observe: () => phone$ } })
    })

    afterEach(() => {
      globalThis.EventSource = originalEventSource
      jest.restoreAllMocks()
    })

    const keysOf = (ref: ComponentRef<CaseChatComponent>): string[] =>
      ref.instance['caseMenuItems']().map((i: { key: string; variant?: string }) =>
        i.variant === 'separator' ? 'sep' : i.key
      )

    /** Renders the chat of the current user (u-0) on a case whose members are [members], the heavy children stubbed. */
    function render(members: MemberItem[] = [{ id: 'u-0', role: 'ADMIN', guest: false } as MemberItem]): {
      ref: ComponentRef<CaseChatComponent>
      host: HTMLElement
    } {
      TestBed.overrideComponent(CaseChatComponent, {
        remove: {
          imports: [
            DrawerComponent,
            ExchangeShellComponent,
            CaseUsageComponent,
            KebabMenuComponent,
            ConfirmDialogComponent,
            ComposerAttachmentsComponent,
            VoiceRecorderComponent,
          ],
        },
        add: {
          imports: [
            StubDrawerComponent,
            StubExchangeShellComponent,
            StubCaseUsageComponent,
            StubKebabMenuComponent,
            StubConfirmDialogComponent,
            StubComposerAttachmentsComponent,
            StubVoiceRecorderComponent,
          ],
        },
      })
      const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
      userState.currentUser.set({ id: 'u-0' } as User)
      memberState.listMembers.mockReturnValue(of(members))
      const ref = makeComponent()
      TestBed.inject(ApplicationRef).attachView(ref.hostView)
      ref.changeDetectorRef.detectChanges()
      return { ref, host: ref.location.nativeElement as HTMLElement }
    }

    // The title is bound (not a static attribute) on some icon buttons: it is read on their native button.
    const button = (host: HTMLElement, title: string): HTMLButtonElement | null =>
      host.querySelector<HTMLButtonElement>(`ds-icon-button button[title="${title}"]`)
    const control = button

    it('shows no ☰ nor (+) without compactNav, and none on a wide screen with it', () => {
      const { ref, host } = render()
      try {
        expect(control(host, 'Cases')).toBeNull()
        expect(control(host, 'New case')).toBeNull()

        ref.setInput('compactNav', true)
        phone$.next({ matches: false })
        ref.changeDetectorRef.detectChanges()

        expect(control(host, 'Cases')).toBeNull()
        expect(control(host, 'New case')).toBeNull()
      } finally {
        ref.destroy()
      }
    })

    it('shows ☰ and (+) with compactNav on a phone, and they ask the shell', () => {
      const { ref, host } = render()
      try {
        ref.setInput('compactNav', true)
        ref.changeDetectorRef.detectChanges()
        const navigations: string[] = []
        ref.instance.navRequested.subscribe(() => navigations.push('nav'))
        ref.instance.createRequested.subscribe(() => navigations.push('create'))

        button(host, 'Cases')!.click()
        button(host, 'New case')!.click()

        expect(navigations).toEqual(['nav', 'create'])
      } finally {
        ref.destroy()
      }
    })

    it('shows the dot on ☰ only while there are unread notifications', () => {
      const { ref, host } = render()
      try {
        ref.setInput('compactNav', true)
        ref.changeDetectorRef.detectChanges()
        expect(host.querySelector('.case-chat__header-nav-dot')).toBeNull()

        ref.setInput('navUnread', true)
        ref.changeDetectorRef.detectChanges()

        expect(host.querySelector('.case-chat__header-nav-dot')).not.toBeNull()
        expect(control(host, 'Cases, unread notifications')).not.toBeNull()
      } finally {
        ref.destroy()
      }
    })

    it('keeps only the glyph, the title, (+) and the menu on a phone', () => {
      const members = [
        { id: 'u-0', role: 'ADMIN', guest: false } as MemberItem,
        { id: 'u-1', role: 'MEMBER', guest: false } as MemberItem,
      ]
      const { ref, host } = render(members)
      try {
        ref.setInput('compactNav', true)
        ref.instance['presentUserIds'].set(['u-1'])
        ref.instance['invitedAgents'].set([{ name: 'Architect' } as never])
        ref.changeDetectorRef.detectChanges()

        expect(host.querySelector('agentos-case-status-glyph')).not.toBeNull()
        expect(host.querySelector('.case-chat__header-title')).not.toBeNull()
        expect(host.querySelector('ds-kebab-menu')).not.toBeNull()
        expect(control(host, 'New case')).not.toBeNull()
        // The status is the glyph alone, said in words on hover; no chip for the status, the mode or the cost limit.
        expect(host.querySelector('.case-chat__header-status')).not.toBeNull()
        expect(host.querySelector('.case-chat__header-badge')).toBeNull()
        expect(host.querySelector('.case-chat__header-mode')).toBeNull()
        expect(host.querySelector('.case-chat__header-cost-threshold')).toBeNull()
        expect(host.querySelector('.case-chat__header-agents')).toBeNull()
        expect(host.querySelector('.case-chat__presence')).toBeNull()
        expect(host.querySelector('.case-chat__header-sep')).toBeNull()
        expect(control(host, 'Participants')).toBeNull()
        expect(host.querySelector('.case-chat__header-star')).toBeNull()
        expect(host.querySelector('.case-chat__header-exchange')).toBeNull()
      } finally {
        ref.destroy()
      }
    })

    it('keeps the whole header on a wide screen, without the status, mode and cost threshold chips', () => {
      phone$.next({ matches: false })
      const { ref, host } = render()
      try {
        // A case with a cost threshold: it is still editable and in the usage strip, but not a chip of the header.
        const caseState = TestBed.inject(CaseStateService) as unknown as { cases: WritableSignal<Case[]> }
        caseState.cases.set([{ id: 'c-1', namespaceId: 'ns-1', status: 'IDLE', runCostThreshold: 5 } as Case])
        ref.changeDetectorRef.detectChanges()

        const status = host.querySelector('.case-chat__header-status')
        expect(status).not.toBeNull()
        expect(status!.getAttribute('role')).toBe('img')
        expect(status!.getAttribute('title')).toBe('Waiting for your message')
        expect(status!.getAttribute('aria-label')).toBe('Waiting for your message')
        expect(host.querySelector('.case-chat__header-badge')).toBeNull()
        expect(host.querySelector('.case-chat__header-mode')).toBeNull()
        expect(host.querySelector('.case-chat__header-cost-threshold')).toBeNull()
        expect(host.querySelector('.case-chat__header-exchange')).not.toBeNull()
        expect(host.querySelector('.case-chat__header-star')).not.toBeNull()
        expect(control(host, 'Participants')).not.toBeNull()
      } finally {
        ref.destroy()
      }
    })

    it('orders the icons of the bar like the project bar: avatars, participants, files, separator, star, menu', () => {
      phone$.next({ matches: false })
      const { ref, host } = render()
      try {
        const header = host.querySelector('.case-chat__header') as HTMLElement
        const position = (selector: string): number => {
          const element = header.querySelector(selector)
          return element ? Array.from(header.querySelectorAll('*')).indexOf(element) : -1
        }
        const share = position('.case-chat__header-share')
        const files = position('.case-chat__header-exchange')
        const separator = position('.case-chat__header-sep')
        const star = position('.case-chat__header-star')
        const menu = position('ds-kebab-menu')

        expect(share).toBeGreaterThan(-1)
        expect(share).toBeLessThan(files)
        expect(files).toBeLessThan(separator)
        expect(separator).toBeLessThan(star)
        expect(star).toBeLessThan(menu)
      } finally {
        ref.destroy()
      }
    })

    it('puts Participants before Files in the phone menu, then the favorite: the order of the bar', () => {
      const { ref } = render()
      try {
        const keys = ref.instance['caseMenuItems']()
          .map((i: { key: string }) => i.key)
          .filter((key: string) => ['share', 'files', 'favorite'].includes(key))

        expect(keys).toEqual(['share', 'files', 'favorite'])
      } finally {
        ref.destroy()
      }
    })

    it('says the status in words on the glyph, and follows it', () => {
      phone$.next({ matches: false })
      const { ref, host } = render()
      try {
        ref.instance['_sseStatus'].set('RUNNING')
        ref.changeDetectorRef.detectChanges()

        const status = host.querySelector('.case-chat__header-status')!
        expect(status.getAttribute('title')).toBe('Agent at work')
        expect(status.getAttribute('aria-label')).toBe('Agent at work')
      } finally {
        ref.destroy()
      }
    })

    it('shows the member count on the Participants button of a shared case, even when nobody else is here', () => {
      phone$.next({ matches: false })
      const members = [
        { id: 'u-0', role: 'ADMIN', guest: false } as MemberItem,
        { id: 'u-1', role: 'MEMBER', guest: false } as MemberItem,
        { id: 'u-2', role: 'MEMBER', guest: false } as MemberItem,
      ]
      const { ref, host } = render(members)
      try {
        expect(host.querySelector('.case-chat__share-badge')?.textContent?.trim()).toBe('3')
        expect(control(host, 'Participants · 3')).not.toBeNull()
        expect(host.querySelector('.case-chat__presence')).toBeNull()

        // Somebody opens the case: their avatar shows live, the count stays.
        ref.instance['presentUserIds'].set(['u-1'])
        ref.changeDetectorRef.detectChanges()

        expect(host.querySelector('.case-chat__presence')).not.toBeNull()
        expect(host.querySelector('.case-chat__share-badge')?.textContent?.trim()).toBe('3')
      } finally {
        ref.destroy()
      }
    })

    it('shows no badge on the Participants button of a case that is not shared', () => {
      phone$.next({ matches: false })
      const { ref, host } = render()
      try {
        expect(host.querySelector('.case-chat__share-badge')).toBeNull()
        expect(control(host, 'Participants')).not.toBeNull()
      } finally {
        ref.destroy()
      }
    })

    it('lists on a phone Share, Files, favorites, then usage, Continue, then Stop and Delete', () => {
      const { ref } = render()
      try {
        ref.setInput('canContinue', true)
        ref.instance['invitedAgents'].set([{ name: 'Architect' } as never])
        ref.instance['memberCount'].set(1)
        gitChanges.count.set(3)

        expect(keysOf(ref)).toEqual([
          'share',
          'files',
          'favorite',
          'sep',
          'usage',
          'copyId',
          'debugExport',
          'continue',
          'sep',
          'stop',
          'delete',
        ])
        const labels = ref.instance['caseMenuItems']().map((i: { label: string }) => i.label)
        expect(labels).toContain('Files (3 changed)')
        expect(labels).toContain('Participants')
        expect(labels).toContain('Add to favorites')
        // The conversation mode is not an entry of the menu any more.
        expect(labels.some((label: string) => label.includes('conversation'))).toBe(false)
      } finally {
        ref.destroy()
      }
    })

    it('says Files alone when nothing changed, and Participants with the member count once shared', () => {
      const { ref } = render()
      try {
        ref.instance['memberCount'].set(1)

        let labels = ref.instance['caseMenuItems']().map((i: { label: string }) => i.label)

        expect(labels).toContain('Files')
        expect(labels).toContain('Participants')

        ref.instance['memberCount'].set(2)

        labels = ref.instance['caseMenuItems']().map((i: { label: string }) => i.label)

        expect(labels).toContain('Participants (2)')
        expect(labels).not.toContain('Participants')
      } finally {
        ref.destroy()
      }
    })

    it('offers a guest on a phone Files, favorites and usage only', () => {
      const { ref } = render([{ id: 'u-0', role: 'MEMBER', guest: true } as MemberItem])
      try {
        ref.setInput('canContinue', true)
        ref.instance['memberCount'].set(2)

        expect(ref.instance['isGuest']()).toBe(true)
        expect(keysOf(ref)).toEqual(['files', 'favorite', 'sep', 'usage', 'copyId', 'debugExport'])
      } finally {
        ref.destroy()
      }
    })

    it('runs the phone items: Files and Share open their panel, favorites toggles the star', () => {
      const { ref } = render()
      try {
        const stars: Array<{ id: string; starred: boolean }> = []
        ref.instance.starToggled.subscribe((event) => stars.push(event))

        ref.instance['onCaseMenuAction']('files')
        expect(ref.instance['drawerPanel']()).toBe('files')
        expect(ref.instance['exchangeOpen']()).toBe(true)

        ref.instance['exchangeOpen'].set(false)
        ref.instance['onCaseMenuAction']('share')
        expect(ref.instance['drawerPanel']()).toBe('members')

        ref.instance['onCaseMenuAction']('favorite')
        expect(stars).toEqual([{ id: 'c-1', starred: true }])
      } finally {
        ref.destroy()
      }
    })

    it('hides the usage strip when the preference says so, and shows it otherwise', () => {
      const { ref, host } = render()
      try {
        expect(host.querySelector('agentos-case-usage')).not.toBeNull()

        showUsage.set(false)
        ref.changeDetectorRef.detectChanges()

        expect(host.querySelector('agentos-case-usage')).toBeNull()
      } finally {
        ref.destroy()
      }
    })

    it('confirms the deletion in a dialog: confirm emits the case id and closes, cancel emits nothing', () => {
      StubConfirmDialogComponent.instances.length = 0
      const { ref, host } = render()
      try {
        const deleted: string[] = []
        ref.instance.deleteRequested.subscribe((id) => deleted.push(id))
        const dialog = () =>
          StubConfirmDialogComponent.instances.find((candidate) => candidate.title() === 'Delete this case?')!

        ref.instance['onCaseMenuAction']('delete')
        ref.changeDetectorRef.detectChanges()
        expect(ref.instance['confirmingDelete']()).toBe(true)
        expect(dialog().open()).toBe(true)
        // No inline confirmation any more.
        expect(host.querySelector('.case-chat__header-confirm')).toBeNull()

        dialog().cancelled.emit()
        expect(deleted).toEqual([])
        expect(ref.instance['confirmingDelete']()).toBe(false)

        ref.instance['onCaseMenuAction']('delete')
        dialog().confirmed.emit()
        expect(deleted).toEqual(['c-1'])
        expect(ref.instance['confirmingDelete']()).toBe(false)
      } finally {
        ref.destroy()
      }
    })

    it('starts the composer on one line', () => {
      const { ref, host } = render()
      try {
        expect(host.querySelector('textarea.case-chat__input')?.getAttribute('rows')).toBe('1')
      } finally {
        ref.destroy()
      }
    })

    describe('actions under the messages (#2045)', () => {
      const conversation = [
        {
          id: 'm-user',
          type: 'MessageEvent',
          caseId: 'c-1',
          namespaceId: 'ns-1',
          timestamp: '2026-01-01T10:00:00Z',
          metadata: { id: '', created: '', modified: '', removed: false },
          actor: { id: 'u-0', role: ActorRoleEnum.USER, displayName: 'Me' },
          content: [{ type: 'Text', content: 'hello' }],
        },
        {
          id: 'm-agent',
          type: 'MessageEvent',
          caseId: 'c-1',
          namespaceId: 'ns-1',
          timestamp: '2026-01-01T10:00:05Z',
          metadata: { id: '', created: '', modified: '', removed: false },
          actor: { id: 'a-1', role: ActorRoleEnum.AGENT, displayName: 'Dev' },
          content: [{ type: 'Text', content: 'hi there' }],
          llmProvider: 'anthropic',
          llmModel: 'claude-opus',
        },
      ]

      const bars = (host: HTMLElement): HTMLElement[] =>
        Array.from(host.querySelectorAll<HTMLElement>('agentos-message-actions'))

      it('makes the actions of every message one menu on a phone', () => {
        const { ref, host } = render()
        try {
          ref.instance['events'].set(conversation as never)
          ref.changeDetectorRef.detectChanges()

          expect(bars(host)).toHaveLength(2)
          for (const bar of bars(host)) {
            expect(bar.querySelector('ds-kebab-menu')).not.toBeNull()
            expect(bar.querySelector('ds-copy-button')).toBeNull()
          }
        } finally {
          ref.destroy()
        }
      })

      it('puts the model of an agent answer first in its menu, and none in the one of a user message', () => {
        const { ref, host } = render()
        try {
          ref.instance['events'].set(conversation as never)
          ref.changeDetectorRef.detectChanges()
          const items = (bar: HTMLElement): string[] => {
            bar.querySelector<HTMLButtonElement>('ds-kebab-menu button.ds-icon-button')!.click()
            ref.changeDetectorRef.detectChanges()
            const labels = Array.from(document.querySelectorAll<HTMLButtonElement>('button[mat-menu-item]')).map(
              (item) => item.textContent?.replace(/\s+/g, ' ').trim() ?? ''
            )
            document.body.querySelectorAll('.cdk-overlay-container').forEach((overlay) => (overlay.innerHTML = ''))
            return labels
          }

          expect(items(bars(host)[1]!)[0]).toContain('anthropic · claude-opus')
          expect(items(bars(host)[0]!).some((label) => label.includes('claude-opus'))).toBe(false)
          expect(ref.instance['agentModelAttribution'](conversation[1] as never)).toBe('anthropic · claude-opus')
          expect(ref.instance['agentModelAttribution'](conversation[0] as never)).toBeNull()
        } finally {
          ref.destroy()
        }
      })

      it('keeps the row of buttons on a wide screen', () => {
        phone$.next({ matches: false })
        const { ref, host } = render()
        try {
          ref.instance['events'].set(conversation as never)
          ref.changeDetectorRef.detectChanges()

          expect(bars(host)).toHaveLength(2)
          for (const bar of bars(host)) {
            expect(bar.querySelector('ds-kebab-menu')).toBeNull()
            expect(bar.querySelector('ds-copy-button')).not.toBeNull()
          }
        } finally {
          ref.destroy()
        }
      })
    })
  })

  describe('selection action from the exchange viewer', () => {
    const action = {
      ref: { scope: ExchangeFileEntryScopeEnum.CASE, path: 'notes/todo.md' },
      selection: 'Buy milk',
      startLine: 2,
      endLine: 2,
      instruction: '@Writer translate this',
      unsavedChanges: false,
    }
    /** The message the chat posts: the marker carries the id of the request the service registered. */
    const expectedMessage = (): string => {
      const request = TestBed.inject(ExchangeSelectionRequestService).requests()[0]!
      return [
        '@Writer translate this',
        '[Selection from case:notes/todo.md, line 2]\n```markdown\nBuy milk\n```',
        proposalInstructions(request.id),
        '[Files referenced: case:notes/todo.md]',
      ].join('\n\n')
    }

    it('runs the agent directly when the composer could send now', () => {
      const ref = makeComponent()
      ref.instance['inputValue'].set('half-written draft')

      ref.instance['onSelectionAction'](action)

      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
        content: expectedMessage(),
        userId: 'default-user',
      })
      expect(ref.instance['isRunning']()).toBe(true)
      // The draft the user was writing is left alone.
      expect(ref.instance['inputValue']()).toBe('half-written draft')
    })

    it('runs the agent in a shared case, not as a plain message to the people (#2114)', () => {
      const ref = makeComponent()
      shareCase(ref, 2)

      ref.instance['onSelectionAction'](action)

      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
        content: expectedMessage(),
        userId: 'default-user',
      })
      expect(ref.instance['isRunning']()).toBe(true)
    })

    it('does not let the draft of the chat composer route the selection message in a room (#2114)', () => {
      const ref = makeComponent()
      shareCase(ref, 2)
      ref.instance['invitedAgents'].set([{ name: 'Other', description: '' }])
      ref.instance['inputValue'].set('@Other hi')

      ref.instance['onSelectionAction'](action)

      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
        content: expectedMessage(),
        userId: 'default-user',
      })
      expect(ref.instance['isRunning']()).toBe(true)
      expect(ref.instance['inputValue']()).toBe('@Other hi')
    })

    it('stays a plain team message for a guest, who never runs an agent', () => {
      const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
      userState.currentUser.set({ id: 'u-0' } as User)
      const ref = makeComponent()
      ref.instance['memberDirectory'].set([
        { id: 'u-0', externalId: 'me', email: 'me@example.com', role: 'MEMBER', guest: true } as MemberItem,
        { id: 'u-1', externalId: 'alice', email: 'alice@example.com', role: 'ADMIN', guest: false } as MemberItem,
      ])
      shareCase(ref, 2)

      ref.instance['onSelectionAction'](action)

      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
        content: expectedMessage(),
        userId: 'default-user',
        mode: 'HUMAN',
      })
      expect(ref.instance['isRunning']()).toBe(false)
    })

    it.each([
      ['an agent turn is running', (ref: ComponentRef<CaseChatComponent>) => ref.instance['isRunning'].set(true)],
      ['the case has ended', (ref: ComponentRef<CaseChatComponent>) => ref.instance['_sseStatus'].set('KILLED')],
      ['files are uploading', (ref: ComponentRef<CaseChatComponent>) => attachments(ref).isUploading.set(true)],
      ['a send is in flight', (ref: ComponentRef<CaseChatComponent>) => (ref.instance['submitting'] = true)],
    ])('puts the message in the composer instead when %s', (_name, block) => {
      const ref = makeComponent()
      block(ref)

      ref.instance['onSelectionAction'](action)

      expect(http.post).not.toHaveBeenCalled()
      expect(ref.instance['inputValue']()).toBe(expectedMessage())
    })

    it('appends to the draft of the composer rather than replacing it', () => {
      const ref = makeComponent()
      ref.instance['isRunning'].set(true)
      ref.instance['inputValue'].set('my draft')

      ref.instance['onSelectionAction'](action)

      expect(ref.instance['inputValue']()).toBe(`my draft\n\n${expectedMessage()}`)
    })

    it('registers a waiting request for the selection, with its offsets', () => {
      const ref = makeComponent()

      ref.instance['onSelectionAction']({ ...action, from: 4, to: 12 })

      expect(TestBed.inject(ExchangeSelectionRequestService).requests()).toEqual([
        expect.objectContaining({
          ref: action.ref,
          from: 4,
          to: 12,
          selection: 'Buy milk',
          instruction: '@Writer translate this',
          status: 'waiting',
        }),
      ])
    })

    describe('the answer of the agent, from the event stream', () => {
      const metadata = { id: '', created: '', modified: '', removed: false }
      let source: EventTarget & { close: jest.Mock }
      let original: typeof EventSource
      let ref: ComponentRef<CaseChatComponent>
      let requestId: string

      const message = (id: string, role: 'USER' | 'AGENT', text: string) => ({
        type: 'MessageEvent',
        id,
        caseId: 'c-1',
        namespaceId: 'ns-1',
        timestamp: '2026-01-01T00:00:00Z',
        metadata,
        actor: { id: role === 'USER' ? 'u-1' : 'a-1', role, displayName: role },
        content: [{ type: 'Text', content: text }],
      })
      const emit = (type: string, event: object) =>
        source.dispatchEvent(new MessageEvent(type, { data: JSON.stringify({ type, ...event }) }))
      const current = () => TestBed.inject(ExchangeSelectionRequestService).get(requestId)!
      const postedMarker = () => `[selection-request:${requestId}]`

      beforeEach(() => {
        original = globalThis.EventSource
        source = Object.assign(new EventTarget(), { close: jest.fn() })
        globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
        jest.spyOn(console, 'log').mockImplementation(() => undefined)
        ref = makeComponent()
        ref.instance['connectSse']()
        ref.instance['onSelectionAction'](action)
        requestId = TestBed.inject(ExchangeSelectionRequestService).requests()[0]!.id
      })

      afterEach(() => {
        ref.destroy()
        globalThis.EventSource = original
        jest.restoreAllMocks()
      })

      it('moves the request to proposed when the first agent message after the marked one has a proposal block', () => {
        emit('MessageEvent', message('m-1', 'USER', `ask\n${postedMarker()}`))
        expect(current().status).toBe('waiting')

        emit('MessageEvent', message('m-2', 'AGENT', 'Better wording.\n```proposal\nAcheter du lait\n```'))

        expect(current()).toEqual(
          expect.objectContaining({ status: 'proposed', proposal: 'Acheter du lait', answer: 'Better wording.' })
        )
      })

      it('moves it to answered, with the text, when the agent gives no proposal block', () => {
        emit('MessageEvent', message('m-1', 'USER', postedMarker()))
        emit('MessageEvent', message('m-2', 'AGENT', 'Nothing to change here.'))
        expect(current()).toEqual(expect.objectContaining({ status: 'answered', answer: 'Nothing to change here.' }))
      })

      it('only settles it with the first agent message, not the hand-offs that follow', () => {
        emit('MessageEvent', message('m-1', 'USER', postedMarker()))
        emit('MessageEvent', message('m-2', 'AGENT', 'Done.\n```proposal\nfirst\n```'))
        emit('MessageEvent', message('m-3', 'AGENT', 'Handing back.\n```proposal\nsecond\n```'))
        expect(current().proposal).toBe('first')
      })

      it('ignores an agent message that comes before the marked user message', () => {
        emit('MessageEvent', message('m-0', 'AGENT', '```proposal\nold\n```'))
        expect(current().status).toBe('waiting')
      })

      it('ignores a user message without the marker of a known request', () => {
        emit('MessageEvent', message('m-1', 'USER', 'hello [selection-request:unknown]'))
        emit('MessageEvent', message('m-2', 'AGENT', '```proposal\nx\n```'))
        expect(current().status).toBe('waiting')
      })

      it('fails the request on an ErrorEvent', () => {
        emit('MessageEvent', message('m-1', 'USER', postedMarker()))
        emit('ErrorEvent', { id: 'e-1', caseId: 'c-1', metadata, timestamp: '', message: 'Model unavailable' })
        expect(current()).toEqual(expect.objectContaining({ status: 'failed', answer: 'Model unavailable' }))
      })

      it('fails the request when the case is killed', () => {
        emit('MessageEvent', message('m-1', 'USER', postedMarker()))
        emit('CaseStatusEvent', { id: 's-1', caseId: 'c-1', metadata, timestamp: '', status: 'KILLED' })
        expect(current().status).toBe('failed')
      })
    })
  })

  describe('comments on passages of the answers', () => {
    const metadata = { id: '', created: '', modified: '', removed: false }
    const base = { caseId: 'c-1', namespaceId: 'ns-1', timestamp: '2026-01-01T00:00:00Z', metadata }
    const draft = (id: string, comment = 'why?') => ({
      id,
      eventId: 'm-agent',
      quote: 'step two',
      comment,
      from: 10,
      to: 18,
    })
    const agentAnswer = {
      ...base,
      id: 'm-agent',
      type: 'MessageEvent',
      actor: { id: 'agent-1', displayName: 'Dev', role: ActorRoleEnum.AGENT },
      content: [{ type: 'Text', content: 'Step one, step two.' }],
    }
    const commentedReply = {
      ...base,
      id: 'm-user',
      type: 'MessageEvent',
      actor: { id: 'user-1', displayName: 'Me', role: ActorRoleEnum.USER },
      content: [
        { type: 'Annotation', eventId: 'm-agent', quote: 'step two', comment: 'Too vague.' },
        { type: 'Text', content: 'Please fix it.' },
      ],
    }

    it('posts the comments with the message, then takes them out of the composer', async () => {
      const ref = makeComponent()
      ref.instance['annotations'].set([draft('a-1'), draft('a-2', 'and this?')])
      ref.instance['inputValue'].set('fix both')

      await ref.instance['submit']()

      expect(http.post.mock.calls[0]![1]).toMatchObject({
        content: 'fix both',
        annotations: [
          { eventId: 'm-agent', quote: 'step two', comment: 'why?' },
          { eventId: 'm-agent', quote: 'step two', comment: 'and this?' },
        ],
      })
      expect(ref.instance['annotations']()).toEqual([])
    })

    it('sends a message of comments only, and posts no comments field without any', async () => {
      const ref = makeComponent()
      ref.instance['annotations'].set([draft('a-1')])

      expect(ref.instance['canSend']).toBe(true)
      await ref.instance['submit']()
      expect(http.post.mock.calls[0]![1]).toMatchObject({ content: '', annotations: [expect.anything()] })

      // The first send started a turn: once it is over, a plain message carries no comments field.
      ref.instance['isRunning'].set(false)
      ref.instance['inputValue'].set('plain')
      await ref.instance['submit']()
      expect(http.post.mock.calls[1]![1]).not.toHaveProperty('annotations')
    })

    it('keeps the comments when the send fails', async () => {
      const ref = makeComponent()
      http.post.mockReturnValueOnce(throwError(() => new HttpErrorResponse({ status: 500 })))
      ref.instance['annotations'].set([draft('a-1')])
      ref.instance['inputValue'].set('fix it')

      await ref.instance['submit']()

      expect(ref.instance['annotations']()).toEqual([draft('a-1')])
    })

    const userMessageWith = (id: string, content: object[], extra: object = {}) => ({
      ...base,
      id,
      type: 'MessageEvent',
      actor: { id: 'user-1', displayName: 'Me', role: ActorRoleEnum.USER },
      content,
      ...extra,
    })

    it('posts the comments with a message that uploads files, then takes them out of the composer', async () => {
      const ref = makeComponent()
      ref.instance['annotations'].set([draft('a-1')])
      ref.instance['inputValue'].set('see the file')
      attachments(ref).addFiles([new File(['x'], 'plan.pdf')])

      await ref.instance['submit']()

      const body = http.post.mock.calls[0]![1] as { content: string; annotations: unknown[] }
      expect(body.content).toContain('plan.pdf')
      expect(body.annotations).toEqual([{ eventId: 'm-agent', quote: 'step two', comment: 'why?' }])
      expect(ref.instance['annotations']()).toEqual([])
    })

    it('keeps a comment added while the message is on its way', async () => {
      const ref = makeComponent()
      const response = new Subject<object>()
      http.post.mockReturnValueOnce(response)
      ref.instance['annotations'].set([draft('a-1')])
      ref.instance['inputValue'].set('fix it')

      const sending = ref.instance['submit']()
      ref.instance['onAnnotationAdded']({
        eventId: 'm-agent',
        quote: 'later',
        comment: 'added meanwhile',
        from: -1,
        to: -1,
      })
      response.next({})
      response.complete()
      await sending

      expect(ref.instance['annotations']().map((annotation) => annotation.comment)).toEqual(['added meanwhile'])
    })

    it('takes no more than 50 comments for one message', () => {
      const ref = makeComponent()
      for (let i = 0; i < 51; i++) {
        ref.instance['onAnnotationAdded']({ eventId: 'm-agent', quote: `q${i}`, comment: 'c', from: -1, to: -1 })
      }

      expect(ref.instance['annotations']()).toHaveLength(50)
    })

    it('runs again a message of comments only, with no text', async () => {
      const ref = makeComponent()
      const commentsOnly = userMessageWith('m-comments', [
        { type: 'Annotation', eventId: 'm-agent', quote: 'step two', comment: 'why?' },
      ]) as unknown as CaseMessageEvent

      await ref.instance['rerunMessage'](commentsOnly, '')

      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', { content: '', rerunOf: 'm-comments' })
    })

    it('keeps on a rewind the comments on what stays, and puts back those of the rewound message', () => {
      const original = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
      try {
        const ref = makeComponent()
        const first = userMessageWith('m-first', [{ type: 'Text', content: 'plan it' }])
        const rewound = userMessageWith('m-user', [
          { type: 'Annotation', eventId: 'm-agent', quote: 'step two', comment: 'too vague' },
          { type: 'Text', content: 'fix it' },
        ])
        const later = { ...agentAnswer, id: 'm-later', content: [{ type: 'Text', content: 'Fixed.' }] }
        ref.instance['events'].set([first, agentAnswer, rewound, later] as never)
        ref.instance['annotations'].set([draft('on-answer'), { ...draft('on-later'), eventId: 'm-later' }])

        ref.instance['rewindTarget'].set(rewound as unknown as CaseMessageEvent)
        ref.instance['rewind']()

        expect(ref.instance['inputValue']()).toBe('fix it')
        expect(ref.instance['annotations']().map((annotation) => [annotation.eventId, annotation.comment])).toEqual([
          ['m-agent', 'why?'],
          ['m-agent', 'too vague'],
        ])
      } finally {
        globalThis.EventSource = original
      }
    })

    it('never puts back more than 50 comments on a rewind', () => {
      const original = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
      try {
        const ref = makeComponent()
        const note = { type: 'Annotation', eventId: 'm-agent', quote: 'step two', comment: 'from the message' }
        const notes = Array.from({ length: 30 }, () => note)
        const rewound = userMessageWith('m-user', [...notes, { type: 'Text', content: 'x' }])
        ref.instance['events'].set([agentAnswer, rewound] as never)
        ref.instance['annotations'].set(Array.from({ length: 30 }, (_, index) => draft(`waiting-${index}`)))

        ref.instance['rewindTarget'].set(rewound as unknown as CaseMessageEvent)
        ref.instance['rewind']()

        const annotations = ref.instance['annotations']()
        expect(annotations).toHaveLength(50)
        expect(annotations.filter((annotation) => annotation.comment === 'from the message')).toHaveLength(20)
      } finally {
        globalThis.EventSource = original
      }
    })

    it('takes out, before posting, a comment on an answer a re-run cut out, and says so', async () => {
      const ref = makeComponent()
      const ask = userMessageWith('m-ask', [{ type: 'Text', content: 'plan it' }])
      // The answer is loaded, then cut out by the re-run of the question it answers.
      ref.instance['events'].set([ask, agentAnswer, { ...ask, id: 'm-ask-2', rerunOf: 'm-ask' }] as never)
      ref.instance['annotations'].set([draft('on-cut')])
      ref.instance['inputValue'].set('fix it')

      await ref.instance['submit']()

      expect(http.post).not.toHaveBeenCalled()
      expect(ref.instance['annotations']()).toEqual([])
      expect(ref.instance['sendError']()).toContain('no longer in the conversation')
      expect(ref.instance['inputValue']()).toBe('fix it')
    })

    it('keeps and posts a comment on a message the stream has not replayed yet (right after a rewind)', async () => {
      const ref = makeComponent()
      // Only the start of the case is back: the commented answer is not loaded yet.
      ref.instance['events'].set([userMessageWith('m-first', [{ type: 'Text', content: 'plan it' }])] as never)
      ref.instance['annotations'].set([draft('not-replayed-yet')])
      ref.instance['inputValue'].set('fix it')

      await ref.instance['submit']()

      expect(http.post.mock.calls[0]![1]).toMatchObject({
        annotations: [{ eventId: 'm-agent', quote: 'step two', comment: 'why?' }],
      })
      expect(ref.instance['sendError']()).toBe('')
    })

    it('lets the comments be removed again once a message is sent, with or without files', async () => {
      const ref = makeComponent()
      ref.instance['inputValue'].set('plain')
      await ref.instance['submit']()
      expect(ref.instance['sending']()).toBe(false)

      ref.instance['isRunning'].set(false)
      ref.instance['inputValue'].set('with a file')
      attachments(ref).addFiles([new File(['x'], 'plan.pdf')])
      await ref.instance['submit']()
      expect(ref.instance['sending']()).toBe(false)
    })

    it('says why the server refused a message that carried comments', async () => {
      const ref = makeComponent()
      http.post.mockReturnValueOnce(
        throwError(
          () => new HttpErrorResponse({ status: 400, error: { message: 'A comment on a passage cannot be empty' } })
        )
      )
      ref.instance['annotations'].set([draft('a-1')])
      ref.instance['inputValue'].set('fix it')

      await ref.instance['submit']()

      expect(ref.instance['sendError']()).toBe('The message was not sent: A comment on a passage cannot be empty')
    })

    it('forgets the comments of a case when the chat moves to another one', () => {
      const original = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
      try {
        const ref = makeComponent()
        ref.instance['annotations'].set([draft('a-1')])

        ref.instance['reinitialise']()

        expect(ref.instance['annotations']()).toEqual([])
      } finally {
        globalThis.EventSource = original
      }
    })

    describe('as rendered', () => {
      let originalEventSource: typeof EventSource

      beforeEach(() => {
        originalEventSource = globalThis.EventSource
        globalThis.EventSource = jest.fn(() =>
          Object.assign(new EventTarget(), { close: jest.fn() })
        ) as unknown as typeof EventSource
      })

      afterEach(() => {
        globalThis.EventSource = originalEventSource
      })

      function render(events: unknown[]): { ref: ComponentRef<CaseChatComponent>; host: HTMLElement } {
        TestBed.overrideComponent(CaseChatComponent, {
          remove: {
            imports: [
              DrawerComponent,
              ExchangeShellComponent,
              CaseUsageComponent,
              KebabMenuComponent,
              ConfirmDialogComponent,
              ComposerAttachmentsComponent,
              VoiceRecorderComponent,
            ],
          },
          add: {
            imports: [
              StubDrawerComponent,
              StubExchangeShellComponent,
              StubCaseUsageComponent,
              StubKebabMenuComponent,
              StubConfirmDialogComponent,
              StubComposerAttachmentsComponent,
              StubVoiceRecorderComponent,
            ],
          },
        })
        const ref = makeComponent()
        ref.instance['events'].set(events as never)
        TestBed.inject(ApplicationRef).attachView(ref.hostView)
        ref.changeDetectorRef.detectChanges()
        return { ref, host: ref.location.nativeElement as HTMLElement }
      }

      it('marks the answers of the agents as commentable, and shows the comments a message carries', () => {
        const { host } = render([agentAnswer, commentedReply])

        const answer = host.querySelector('[data-message-id="m-agent"]')!
        expect(answer.hasAttribute('data-annotatable')).toBe(true)
        expect(host.querySelector('.case-chat__bubble-annotation-quote')?.textContent?.trim()).toBe('step two')
        expect(host.querySelector('.case-chat__bubble-annotation-comment')?.textContent).toBe('Too vague.')
        expect(host.querySelector('.case-chat__turn--user .case-chat__message-text--markdown')).not.toBeNull()
      })

      it('drops the comments on answers a re-run cuts out, and keeps those on messages not loaded yet', () => {
        const ask = {
          ...base,
          id: 'm-ask',
          type: 'MessageEvent',
          actor: { id: 'user-1', displayName: 'Me', role: ActorRoleEnum.USER },
          content: [{ type: 'Text', content: 'plan it' }],
        }
        const { ref } = render([ask, agentAnswer])
        ref.instance['annotations'].set([draft('on-cut'), { ...draft('elsewhere'), eventId: 'm-not-loaded' }])
        ref.changeDetectorRef.detectChanges()
        expect(ref.instance['annotations']()).toHaveLength(2)

        ref.instance['events'].set([ask, agentAnswer, { ...ask, id: 'm-ask-2', rerunOf: 'm-ask' }] as never)
        ref.changeDetectorRef.detectChanges()

        expect(ref.instance['annotations']().map((annotation) => annotation.id)).toEqual(['elsewhere'])
      })

      it('offers no comment on the answers of a case that takes no more messages', () => {
        const { ref, host } = render([agentAnswer])
        expect(host.querySelector('[data-message-id="m-agent"]')!.hasAttribute('data-annotatable')).toBe(true)

        ref.instance['caseGone'].set(true)
        ref.changeDetectorRef.detectChanges()

        expect(host.querySelector('[data-message-id="m-agent"]')!.hasAttribute('data-annotatable')).toBe(false)
      })

      it('shows the passage of a sent comment in its answer when its quote is clicked', () => {
        const scrolled = jest.fn()
        const prototype = Element.prototype as { scrollIntoView?: unknown }
        const originalScroll = prototype.scrollIntoView
        prototype.scrollIntoView = scrolled
        try {
          const { host } = render([agentAnswer, commentedReply])

          ;(host.querySelector('.case-chat__bubble-annotation-quote') as HTMLButtonElement).click()

          expect(scrolled).toHaveBeenCalledTimes(1)
          expect(
            (scrolled.mock.contexts[0] as Element).closest('[data-message-id]')?.getAttribute('data-message-id')
          ).toBe('m-agent')
        } finally {
          prototype.scrollIntoView = originalScroll
        }
      })

      it('closes a comment being written when the chat moves to another case', () => {
        const { ref, host } = render([agentAnswer])
        const annotator = ref.instance['annotator']()!
        const range = document.createRange()
        range.selectNodeContents(host)
        annotator['passage'].set({ eventId: 'm-agent', quote: 'step two', from: 0, to: 8, range, element: host })
        annotator['writing'].set(true)
        expect(annotator.isWriting()).toBe(true)

        ref.instance['reinitialise']()

        expect(annotator.isWriting()).toBe(false)
        expect(annotator['passage']()).toBeNull()
      })

      it('disables the cross of the comments while their message is on its way', () => {
        const { ref, host } = render([agentAnswer])
        ref.instance['annotations'].set([draft('a-1')])
        ref.instance['sending'].set(true)
        ref.changeDetectorRef.detectChanges()

        const cross = host.querySelector('.case-chat__annotations ds-icon-button button') as HTMLButtonElement
        expect(cross.disabled).toBe(true)
      })

      it('enables the cross of a comment added after a plain message was sent', async () => {
        const { ref, host } = render([agentAnswer])
        ref.instance['inputValue'].set('plain')
        await ref.instance['submit']()
        ref.instance['isRunning'].set(false)

        ref.instance['annotations'].set([draft('added-after')])
        ref.changeDetectorRef.detectChanges()

        const cross = host.querySelector('.case-chat__annotations ds-icon-button button') as HTMLButtonElement
        expect(cross.disabled).toBe(false)
      })

      it('lists the comments waiting for the next message, and removes one with its cross', () => {
        const { ref, host } = render([agentAnswer])
        ref.instance['annotations'].set([draft('a-1'), draft('a-2', 'second')])
        ref.changeDetectorRef.detectChanges()

        const chips = () => host.querySelectorAll('.case-chat__annotations agentos-annotation-chip')
        expect(chips()).toHaveLength(2)
        ;(chips()[0]!.querySelector('ds-icon-button button') as HTMLButtonElement).click()
        ref.changeDetectorRef.detectChanges()

        expect(ref.instance['annotations']().map((annotation) => annotation.comment)).toEqual(['second'])
        expect(chips()).toHaveLength(1)
      })
    })
  })

  describe('Open buttons of the exchange files an agent wrote', () => {
    const metadata = { id: '', created: '', modified: '', removed: false }
    const base = { caseId: 'c-1', namespaceId: 'ns-1', timestamp: '2026-01-01T00:00:00Z', metadata }
    const write = (path: string, content = 'x') => ({ operation: 'write', path, content })
    const request = (id: string, toolName: string, args: object): ToolRequestEvent => ({
      ...base,
      id: `req-${id}`,
      type: 'ToolRequestEvent',
      toolName,
      toolRequestId: id,
      args: JSON.stringify(args),
    })
    const response = (id: string, toolName: string, success = true): ToolResponseEvent => ({
      ...base,
      id: `res-${id}`,
      type: 'ToolResponseEvent',
      toolName,
      toolRequestId: id,
      output: { content: 'ok' },
      success,
      images: [],
      toolMetadata: {},
    })
    const edit = (id: string, paths: string[], success = true) => [
      request(id, 'case-exchange__editFiles', { edits: paths.map((path) => write(path)) }),
      response(id, 'case-exchange__editFiles', success),
    ]

    let originalEventSource: typeof EventSource

    beforeEach(() => {
      originalEventSource = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
    })

    afterEach(() => {
      globalThis.EventSource = originalEventSource
    })

    function renderChat(events: unknown[]): { ref: ComponentRef<CaseChatComponent>; host: HTMLElement } {
      TestBed.overrideComponent(CaseChatComponent, {
        remove: {
          imports: [
            DrawerComponent,
            ExchangeShellComponent,
            CaseUsageComponent,
            KebabMenuComponent,
            ConfirmDialogComponent,
            ComposerAttachmentsComponent,
            VoiceRecorderComponent,
          ],
        },
        add: {
          imports: [
            StubDrawerComponent,
            StubExchangeShellComponent,
            StubCaseUsageComponent,
            StubKebabMenuComponent,
            StubConfirmDialogComponent,
            StubComposerAttachmentsComponent,
            StubVoiceRecorderComponent,
          ],
        },
      })
      const ref = makeComponent()
      ref.instance['events'].set(events as never)
      TestBed.inject(ApplicationRef).attachView(ref.hostView)
      ref.changeDetectorRef.detectChanges()
      return { ref, host: ref.location.nativeElement as HTMLElement }
    }

    const openButtons = (host: HTMLElement): HTMLButtonElement[] =>
      Array.from(host.querySelectorAll<HTMLButtonElement>('.case-chat__tool-call-open'))

    it('shows one Open button per written file under a successful call, without expanding it', () => {
      const { ref, host } = renderChat(edit('t-1', ['docs/report.md', 'notes/todo.md']))
      try {
        const buttons = openButtons(host)
        expect(buttons.map((button) => button.querySelector('.case-chat__tool-call-open-name')?.textContent)).toEqual([
          'report.md',
          'todo.md',
        ])
        expect(buttons).toHaveLength(2)
        expect(buttons[0]!.getAttribute('aria-label')).toBe('Open case:docs/report.md in the files panel')
        // The card is still collapsed.
        expect(host.querySelector('.case-chat__tool-call-output')).toBeNull()
        // The buttons are not nested in the header button.
        expect(host.querySelector('.case-chat__tool-call-header .case-chat__tool-call-open')).toBeNull()
      } finally {
        ref.destroy()
      }
    })

    it('opens the Files panel on the file, also from the Members panel, with a new request each click', () => {
      const { ref, host } = renderChat(edit('t-1', ['docs/report.md']))
      try {
        ref.instance['openMembersPanel']()
        expect(ref.instance['drawerPanel']()).toBe('members')
        const click = () => openButtons(host)[0]!.click()

        click()

        expect(ref.instance['exchangeOpen']()).toBe(true)
        expect(ref.instance['drawerPanel']()).toBe('files')
        const first = ref.instance['fileOpenRequest']()
        expect(first?.ref).toEqual({ scope: ExchangeFileEntryScopeEnum.CASE, path: 'docs/report.md' })

        click()

        expect(ref.instance['fileOpenRequest']()?.seq).toBeGreaterThan(first!.seq)
      } finally {
        ref.destroy()
      }
    })

    it('forgets the request when the Members panel is shown', () => {
      const { ref, host } = renderChat(edit('t-1', ['a.md']))
      try {
        openButtons(host)[0]!.click()
        expect(ref.instance['fileOpenRequest']()).not.toBeNull()

        ref.instance['openMembersPanel']()

        expect(ref.instance['fileOpenRequest']()).toBeNull()
      } finally {
        ref.destroy()
      }
    })

    it('shows the move destination of a namespace move, with the namespace label', () => {
      const { ref, host } = renderChat([
        request('t-1', 'namespace-exchange__moveFile', { from: 'a.md', to: 'archive/a.md' }),
        response('t-1', 'namespace-exchange__moveFile'),
      ])
      try {
        const buttons = openButtons(host)
        expect(buttons).toHaveLength(1)
        expect(buttons[0]!.getAttribute('aria-label')).toBe('Open namespace:archive/a.md in the files panel')
      } finally {
        ref.destroy()
      }
    })

    it('shows nothing for a failed or pending call, a read, or a tool outside the exchanges', () => {
      const { ref, host } = renderChat([
        ...edit('t-1', ['failed.md'], false),
        request('t-2', 'case-exchange__editFiles', { edits: [write('pending.md')] }),
        request('t-3', 'case-exchange__readFile', { path: 'read.md' }),
        response('t-3', 'case-exchange__readFile'),
        request('t-4', 'FILES__editFiles', { edits: [write('plain.md')] }),
        response('t-4', 'FILES__editFiles'),
      ])
      try {
        expect(openButtons(host)).toHaveLength(0)
      } finally {
        ref.destroy()
      }
    })

    it('shows the deduplicated buttons of a collapsed group, in call order', () => {
      const { ref, host } = renderChat([...edit('t-1', ['a.md', 'b.md']), ...edit('t-2', ['b.md', 'c.md'])])
      try {
        expect(ref.instance['timeline']().map((item) => item.kind)).toEqual(['toolGroup'])
        expect(ref.instance['isToolGroupExpanded']('group-t-1')).toBe(false)
        expect(openButtons(host).map((button) => button.getAttribute('aria-label'))).toEqual([
          'Open case:a.md in the files panel',
          'Open case:b.md in the files panel',
          'Open case:c.md in the files panel',
        ])
      } finally {
        ref.destroy()
      }
    })
  })

  /**
   * A group of tool calls is a neutral card in every state (#1863): no status border, no shimmer, no status icon in its
   * header. The calls inside an expanded group keep their own status look.
   */
  describe('tool-call group look (#1863)', () => {
    const metadata = { id: '', created: '', modified: '', removed: false }
    const base = { caseId: 'c-1', namespaceId: 'ns-1', timestamp: '2026-01-01T00:00:00Z', metadata }
    const toolName = 'FILES__readFile'
    const request = (id: string): ToolRequestEvent => ({
      ...base,
      id: `req-${id}`,
      type: 'ToolRequestEvent',
      toolName,
      toolRequestId: id,
      args: '{"filePath":"a.ts"}',
    })
    const response = (id: string, success = true): ToolResponseEvent => ({
      ...base,
      id: `res-${id}`,
      type: 'ToolResponseEvent',
      toolName,
      toolRequestId: id,
      output: { content: 'ok' },
      success,
      images: [],
      toolMetadata: {},
    })

    let originalEventSource: typeof EventSource

    beforeEach(() => {
      originalEventSource = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
    })

    afterEach(() => {
      globalThis.EventSource = originalEventSource
    })

    function renderChat(events: unknown[]): { ref: ComponentRef<CaseChatComponent>; host: HTMLElement } {
      TestBed.overrideComponent(CaseChatComponent, {
        remove: {
          imports: [
            DrawerComponent,
            ExchangeShellComponent,
            CaseUsageComponent,
            KebabMenuComponent,
            ConfirmDialogComponent,
            ComposerAttachmentsComponent,
            VoiceRecorderComponent,
          ],
        },
        add: {
          imports: [
            StubDrawerComponent,
            StubExchangeShellComponent,
            StubCaseUsageComponent,
            StubKebabMenuComponent,
            StubConfirmDialogComponent,
            StubComposerAttachmentsComponent,
            StubVoiceRecorderComponent,
          ],
        },
      })
      const ref = makeComponent()
      ref.instance['events'].set(events as never)
      TestBed.inject(ApplicationRef).attachView(ref.hostView)
      ref.changeDetectorRef.detectChanges()
      return { ref, host: ref.location.nativeElement as HTMLElement }
    }

    /** The one group of the timeline, checked to carry no status class, and its header, checked to carry no icon. */
    function expectNeutralGroup(host: HTMLElement): HTMLElement {
      const groups = host.querySelectorAll<HTMLElement>('.case-chat__tool-group')
      expect(groups).toHaveLength(1)
      const group = groups[0]!
      expect(group.classList.contains('case-chat__tool-group--running')).toBe(false)
      expect(group.classList.contains('case-chat__tool-group--failed')).toBe(false)
      const header = group.querySelector<HTMLElement>('.case-chat__tool-group-header')!
      expect(header.querySelector('.case-chat__tool-call-icon')).toBeNull()
      expect(header.querySelector('.case-chat__tool-call-spinner')).toBeNull()
      expect(header.querySelector('.material-symbols-outlined')).toBeNull()
      // What stays: the label, the count and the chevron.
      expect(header.querySelector('.case-chat__tool-group-label')).not.toBeNull()
      expect(header.querySelector('.case-chat__tool-group-count')).not.toBeNull()
      expect(header.querySelector('.case-chat__tool-call-chevron')).not.toBeNull()
      return group
    }

    it('has no running look nor header spinner while a call is pending', () => {
      const { ref, host } = renderChat([request('t-1'), response('t-1'), request('t-2')])
      try {
        expectNeutralGroup(host)
      } finally {
        ref.destroy()
      }
    })

    it('has no failed look nor header icon when a call failed, collapsed, and keeps the textual failure count', () => {
      const { ref, host } = renderChat([request('t-1'), response('t-1'), request('t-2'), response('t-2', false)])
      try {
        const group = expectNeutralGroup(host)
        expect(group.querySelector('.case-chat__tool-group-label')?.textContent).toBe('Used 2 tools')
        const count = group.querySelector('.case-chat__tool-group-count')?.textContent ?? ''
        expect(count).toContain('2 tools')
        expect(count).toContain('1 failed')
      } finally {
        ref.destroy()
      }
    })

    it('stays neutral once expanded, while each call keeps its own status look and icon', () => {
      const { ref, host } = renderChat([request('t-1'), response('t-1'), request('t-2'), response('t-2', false)])
      try {
        ref.instance['toggleToolGroup']('group-t-1')
        ref.changeDetectorRef.detectChanges()

        const group = expectNeutralGroup(host)
        const calls = Array.from(
          group.querySelectorAll<HTMLElement>('.case-chat__tool-group-calls .case-chat__tool-call')
        )
        expect(calls).toHaveLength(2)
        const [ok, failed] = calls as [HTMLElement, HTMLElement]
        expect(ok.classList.contains('case-chat__tool-call--success')).toBe(true)
        expect(ok.classList.contains('case-chat__tool-call--error')).toBe(false)
        expect(ok.querySelector('.case-chat__tool-call-icon')?.textContent?.trim()).toBe('check_circle')
        expect(failed.classList.contains('case-chat__tool-call--error')).toBe(true)
        expect(failed.classList.contains('case-chat__tool-call--success')).toBe(false)
        expect(failed.querySelector('.case-chat__tool-call-icon')?.textContent?.trim()).toBe('error')
      } finally {
        ref.destroy()
      }
    })

    it('has no success icon in its header when every call succeeded', () => {
      const { ref, host } = renderChat([request('t-1'), response('t-1'), request('t-2'), response('t-2')])
      try {
        const group = expectNeutralGroup(host)
        expect(group.querySelector('.case-chat__tool-group-header')?.textContent).not.toContain('check_circle')
        expect(group.querySelector('.case-chat__tool-group-count')?.textContent).not.toContain('failed')
      } finally {
        ref.destroy()
      }
    })

    /**
     * Tool calls and groups are frameless while collapsed and framed only once expanded (#2110): the `--expanded`
     * modifier is the contract of the neutral divider frame, the status classes stay on the call.
     */
    describe('frameless tool calls (#2110)', () => {
      const expandedCall = 'case-chat__tool-call--expanded'
      const expandedGroup = 'case-chat__tool-group--expanded'

      it('frames a standalone call only while it is expanded, keeping its status class', () => {
        const { ref, host } = renderChat([request('t-1'), response('t-1')])
        try {
          const call = host.querySelector<HTMLElement>('.case-chat__tool-call')!
          expect(call.classList.contains('case-chat__tool-call--success')).toBe(true)
          expect(call.classList.contains(expandedCall)).toBe(false)

          ref.instance['toggleToolCall']('t-1')
          ref.changeDetectorRef.detectChanges()
          expect(call.classList.contains(expandedCall)).toBe(true)
          expect(call.classList.contains('case-chat__tool-call--success')).toBe(true)

          ref.instance['toggleToolCall']('t-1')
          ref.changeDetectorRef.detectChanges()
          expect(call.classList.contains(expandedCall)).toBe(false)
          expect(call.classList.contains('case-chat__tool-call--success')).toBe(true)
        } finally {
          ref.destroy()
        }
      })

      it('frames a pending call only while it is expanded, keeping its pending class', () => {
        const { ref, host } = renderChat([request('t-1')])
        try {
          const call = host.querySelector<HTMLElement>('.case-chat__tool-call')!
          expect(call.classList.contains('case-chat__tool-call--pending')).toBe(true)
          expect(call.classList.contains(expandedCall)).toBe(false)

          ref.instance['toggleToolCall']('t-1')
          ref.changeDetectorRef.detectChanges()
          expect(call.classList.contains('case-chat__tool-call--pending')).toBe(true)
          expect(call.classList.contains(expandedCall)).toBe(true)
        } finally {
          ref.destroy()
        }
      })

      it('frames a group only while it is expanded, and its inner calls only once each is expanded', () => {
        const { ref, host } = renderChat([request('t-1'), response('t-1'), request('t-2'), response('t-2', false)])
        try {
          const group = host.querySelector<HTMLElement>('.case-chat__tool-group')!
          expect(group.classList.contains(expandedGroup)).toBe(false)

          ref.instance['toggleToolGroup']('group-t-1')
          ref.changeDetectorRef.detectChanges()
          expect(group.classList.contains(expandedGroup)).toBe(true)

          const calls = Array.from(
            group.querySelectorAll<HTMLElement>('.case-chat__tool-group-calls .case-chat__tool-call')
          )
          expect(calls).toHaveLength(2)
          expect(calls.map((c) => c.classList.contains(expandedCall))).toEqual([false, false])

          ref.instance['toggleToolCall']('t-1')
          ref.changeDetectorRef.detectChanges()
          expect(calls.map((c) => c.classList.contains(expandedCall))).toEqual([true, false])

          ref.instance['toggleToolGroup']('group-t-1')
          ref.changeDetectorRef.detectChanges()
          expect(group.classList.contains(expandedGroup)).toBe(false)
        } finally {
          ref.destroy()
        }
      })
    })
  })

  /**
   * The markdown hosts of the timeline carry `[agentosCaseRefs]`: a case reference in a message is labelled with the title
   * the reader may see, and opens the case on a click. Each assertion is on the title, which only the directive writes:
   * without it the anchor keeps the placeholder `Case <8 characters>`.
   */
  describe('case references in the timeline', () => {
    const ID = '0b6f3f5e-3c1a-4a43-9a6e-7d0c5b1f2a11'
    const metadata = { id: '', created: '', modified: '', removed: false }
    const message = (id: string, role: ActorRoleEnum, text: string): CaseMessageEvent =>
      ({
        id,
        type: 'MessageEvent',
        caseId: 'c-1',
        namespaceId: 'ns-1',
        timestamp: '2026-01-01T10:00:00Z',
        metadata,
        actor: { id: role === ActorRoleEnum.USER ? 'u-1' : 'a-1', role, displayName: id },
        content: [{ type: 'Text', content: text }],
      }) as unknown as CaseMessageEvent
    let navigateByUrl: jest.Mock
    let originalEventSource: typeof EventSource

    beforeEach(() => {
      originalEventSource = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
      jest.spyOn(console, 'log').mockImplementation(() => undefined)
      navigateByUrl = jest.fn().mockResolvedValue(true)
      TestBed.overrideProvider(Router, { useValue: { navigateByUrl, navigate: jest.fn() } })
      TestBed.overrideProvider(CaseTitleStateService, {
        useValue: { titleOf: jest.fn(() => signal<CaseTitle>({ state: 'known', title: 'Billing migration' })) },
      })
      TestBed.overrideComponent(CaseChatComponent, {
        remove: {
          imports: [
            DrawerComponent,
            ExchangeShellComponent,
            CaseUsageComponent,
            KebabMenuComponent,
            ConfirmDialogComponent,
            ComposerAttachmentsComponent,
            VoiceRecorderComponent,
          ],
        },
        add: {
          imports: [
            StubDrawerComponent,
            StubExchangeShellComponent,
            StubCaseUsageComponent,
            StubKebabMenuComponent,
            StubConfirmDialogComponent,
            StubComposerAttachmentsComponent,
            StubVoiceRecorderComponent,
          ],
        },
      })
    })

    afterEach(() => {
      globalThis.EventSource = originalEventSource
      jest.restoreAllMocks()
    })

    /** Renders the chat; the markdown of each message is cached as it is when the stream delivers it. */
    function render(events: CaseMessageEvent[] = []): { ref: ComponentRef<CaseChatComponent>; host: HTMLElement } {
      const ref = makeComponent()
      for (const event of events) {
        const text = ref.instance['bodyOf'](event) as string
        ref.instance['messageHtmlCache'].set(event.id, ref.instance['renderMarkdown'](text))
      }
      ref.instance['events'].set(events as never)
      TestBed.inject(ApplicationRef).attachView(ref.hostView)
      ref.changeDetectorRef.detectChanges()
      return { ref, host: ref.location.nativeElement as HTMLElement }
    }

    /** Lets the observer and the effects of the directive settle. */
    async function settle(ref: ComponentRef<CaseChatComponent>): Promise<void> {
      ref.changeDetectorRef.detectChanges()
      await Promise.resolve()
      await new Promise((resolve) => setTimeout(resolve))
      ref.changeDetectorRef.detectChanges()
    }

    const anchorIn = (scope: Element | null): HTMLAnchorElement | null =>
      scope?.querySelector<HTMLAnchorElement>(`a[data-case-ref="${ID}"]`) ?? null
    const text = `See agentos://case/${ID} for the details`

    it('labels the reference of an answer of the agent with the title, and keeps its href at the root of the app', async () => {
      const { ref, host } = render([message('m-agent', ActorRoleEnum.AGENT, text)])
      try {
        await settle(ref)

        const anchor = anchorIn(host.querySelector('[data-message-id="m-agent"]'))
        expect(anchor?.getAttribute('href')).toBe(`/home?case=${ID}`)
        expect(anchor?.textContent).toBe('Billing migration')
      } finally {
        ref.destroy()
      }
    })

    it('opens the case in the app on a plain click, and leaves a Ctrl-click to the browser', async () => {
      const { ref, host } = render([message('m-agent', ActorRoleEnum.AGENT, text)])
      try {
        await settle(ref)
        const anchor = anchorIn(host)!

        const plain = new MouseEvent('click', { bubbles: true, cancelable: true, button: 0 })
        anchor.dispatchEvent(plain)
        expect(plain.defaultPrevented).toBe(true)
        expect(navigateByUrl).toHaveBeenCalledWith(`/home?case=${ID}`)

        navigateByUrl.mockClear()
        const ctrl = new MouseEvent('click', { bubbles: true, cancelable: true, button: 0, ctrlKey: true })
        anchor.dispatchEvent(ctrl)
        expect(ctrl.defaultPrevented).toBe(false)
        expect(navigateByUrl).not.toHaveBeenCalled()
      } finally {
        ref.destroy()
      }
    })

    it('labels the reference of a message of the user too, in its bubble', async () => {
      const { ref, host } = render([message('m-user', ActorRoleEnum.USER, text)])
      try {
        await settle(ref)

        const anchor = anchorIn(host.querySelector('.case-chat__turn--user'))
        expect(anchor?.textContent).toBe('Billing migration')
      } finally {
        ref.destroy()
      }
    })

    it('labels the reference of a user message that also carries files, whose text has its own host', async () => {
      const withFile = message(
        'm-user',
        ActorRoleEnum.USER,
        `${text}\n\n[Files attached to the case exchange: report.pdf]`
      )
      const { ref, host } = render([withFile])
      try {
        await settle(ref)

        expect(host.querySelector('.case-chat__bubble--with-files')).not.toBeNull()
        expect(anchorIn(host.querySelector('.case-chat__bubble--with-files'))?.textContent).toBe('Billing migration')
      } finally {
        ref.destroy()
      }
    })

    it('labels the reference of the streaming answer, again on every chunk', async () => {
      const { ref, host } = render()
      try {
        ref.instance['streamingText'].set(`Looking at agentos://case/${ID}`)
        await settle(ref)
        const streaming = (): Element | null => host.querySelector('.case-chat__turn--streaming')
        expect(anchorIn(streaming())?.textContent).toBe('Billing migration')

        // The stream replaces the whole HTML on each chunk: the new anchor is labelled again.
        ref.instance['streamingText'].set(`Looking at agentos://case/${ID} and going on`)
        await settle(ref)
        expect(anchorIn(streaming())?.textContent).toBe('Billing migration')
      } finally {
        ref.destroy()
      }
    })

    it('labels the reference of the answer of the /btw aside', async () => {
      const answer = new Subject<{ answer: string }>()
      TestBed.overrideProvider(SideQuestionApiService, { useValue: { ask: jest.fn().mockReturnValue(answer) } })
      const { ref, host } = render()
      try {
        ref.instance['sideQuestions'].ask('c-1', 'which case?')
        answer.next({ answer: `It is agentos://case/${ID}` })
        await settle(ref)

        expect(anchorIn(host.querySelector('.case-chat__aside-answer'))?.textContent).toBe('Billing migration')
      } finally {
        ref.destroy()
      }
    })
  })

  describe('guest tag next to the author of a turn', () => {
    const metadata = { id: '', created: '', modified: '', removed: false }
    const GUEST_INFO =
      'Guest: not a member of this namespace. They can read this conversation and the case files, and post messages ' +
      'to the people of the case. They cannot see the namespace files nor address an agent.'
    const members = [
      { id: 'u-1', externalId: 'me', email: 'me@example.com', role: 'ADMIN', guest: false },
      { id: 'u-2', externalId: 'bob', email: 'bob@example.com', firstname: 'Bob', role: 'MEMBER', guest: false },
      { id: 'u-3', externalId: 'jane', email: 'jane@acme.com', firstname: 'Jane', role: 'MEMBER', guest: true },
    ] as MemberItem[]
    const teamMessage = (id: string, actorId: string, name: string): CaseMessageEvent =>
      ({
        id,
        type: 'MessageEvent',
        caseId: 'c-1',
        namespaceId: 'ns-1',
        timestamp: '2026-01-01T10:00:00Z',
        metadata,
        startsAgentTurn: false,
        actor: { id: actorId, role: ActorRoleEnum.USER, displayName: name },
        content: [{ type: 'Text', content: `hello from ${name}` }],
      }) as unknown as CaseMessageEvent

    let originalEventSource: typeof EventSource

    beforeEach(() => {
      originalEventSource = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
    })

    afterEach(() => {
      globalThis.EventSource = originalEventSource
    })

    /** Renders the chat of the current user [me] (u-1) on a case shared with [members], with [events] on screen. */
    function renderChat(
      events: CaseMessageEvent[],
      me = 'u-1'
    ): { ref: ComponentRef<CaseChatComponent>; host: HTMLElement } {
      TestBed.overrideComponent(CaseChatComponent, {
        remove: {
          imports: [
            DrawerComponent,
            ExchangeShellComponent,
            CaseUsageComponent,
            KebabMenuComponent,
            ConfirmDialogComponent,
            ComposerAttachmentsComponent,
            VoiceRecorderComponent,
          ],
        },
        add: {
          imports: [
            StubDrawerComponent,
            StubExchangeShellComponent,
            StubCaseUsageComponent,
            StubKebabMenuComponent,
            StubConfirmDialogComponent,
            StubComposerAttachmentsComponent,
            StubVoiceRecorderComponent,
          ],
        },
      })
      const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
      userState.currentUser.set({ id: me } as User)
      memberState.listMembers.mockReturnValue(of(members))
      const ref = makeComponent()
      ref.instance['events'].set(events)
      TestBed.inject(ApplicationRef).attachView(ref.hostView)
      ref.changeDetectorRef.detectChanges()
      return { ref, host: ref.location.nativeElement as HTMLElement }
    }

    const authorOf = (host: HTMLElement, name: string): HTMLElement =>
      Array.from(host.querySelectorAll<HTMLElement>('.case-chat__teammate-author')).find((author) =>
        author.textContent?.includes(name)
      )!

    it('follows the name of a guest with (Guest) and an info icon that says what a guest can and cannot see', () => {
      const { ref, host } = renderChat([teamMessage('m-1', 'u-3', 'Jane')])
      try {
        const author = authorOf(host, 'Jane')
        expect(author.querySelector('.case-chat__guest-tag')?.textContent).toBe('(Guest)')
        const icon = author.querySelector('.case-chat__guest-info')!
        expect(icon.getAttribute('title')).toBe(GUEST_INFO)
        expect(icon.getAttribute('aria-label')).toBe(GUEST_INFO)
      } finally {
        ref.destroy()
      }
    })

    it('shows neither on the name of a member of the namespace', () => {
      const { ref, host } = renderChat([teamMessage('m-1', 'u-2', 'Bob')])
      try {
        const author = authorOf(host, 'Bob')
        expect(author.querySelector('.case-chat__guest-tag')).toBeNull()
        expect(author.querySelector('.case-chat__guest-info')).toBeNull()
      } finally {
        ref.destroy()
      }
    })

    it('shows it to the guest too, on their own team message', () => {
      const { ref, host } = renderChat([teamMessage('m-1', 'u-3', 'Jane')], 'u-3')
      try {
        const author = host.querySelector<HTMLElement>('.case-chat__teammate-author')!
        expect(author.textContent).toContain('You')
        expect(author.querySelector('.case-chat__guest-tag')?.textContent).toBe('(Guest)')
      } finally {
        ref.destroy()
      }
    })

    it('matches the author with the member list whatever the case of their id, and never tags an agent', () => {
      const ref = makeComponent()
      ref.instance['memberDirectory'].set(members)

      expect(ref.instance['isGuestAuthor']({ id: 'U-3', role: ActorRoleEnum.USER, displayName: 'Jane' })).toBe(true)
      expect(ref.instance['isGuestAuthor']({ id: 'u-3', role: ActorRoleEnum.AGENT, displayName: 'Jane' })).toBe(false)
      expect(ref.instance['isGuestAuthor']({ id: 'u-2', role: ActorRoleEnum.USER, displayName: 'Bob' })).toBe(false)
      expect(ref.instance['isGuestAuthor']({ role: ActorRoleEnum.USER, displayName: 'Nobody' })).toBe(false)
    })
  })

  /** The badge of the Files button counts the files changed in the Git workspace of the case (#1890), nothing else. */
  describe('changed files badge on the Files button (#1890)', () => {
    let originalEventSource: typeof EventSource

    beforeEach(() => {
      originalEventSource = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
      TestBed.overrideComponent(CaseChatComponent, {
        remove: {
          imports: [
            DrawerComponent,
            ExchangeShellComponent,
            CaseUsageComponent,
            KebabMenuComponent,
            ConfirmDialogComponent,
            ComposerAttachmentsComponent,
            VoiceRecorderComponent,
          ],
        },
        add: {
          imports: [
            StubDrawerComponent,
            StubExchangeShellComponent,
            StubCaseUsageComponent,
            StubKebabMenuComponent,
            StubConfirmDialogComponent,
            StubComposerAttachmentsComponent,
            StubVoiceRecorderComponent,
          ],
        },
      })
    })

    afterEach(() => {
      globalThis.EventSource = originalEventSource
    })

    function render(): { ref: ComponentRef<CaseChatComponent>; host: HTMLElement } {
      const ref = makeComponent()
      TestBed.inject(ApplicationRef).attachView(ref.hostView)
      ref.changeDetectorRef.detectChanges()
      return { ref, host: ref.location.nativeElement as HTMLElement }
    }

    const badge = (host: HTMLElement): HTMLElement | null => host.querySelector('.case-chat__exchange-badge')
    /** The native button of the Files icon button, which carries the title the user reads. */
    const filesButton = (host: HTMLElement): HTMLButtonElement =>
      host.querySelector<HTMLButtonElement>('[data-track="CaseChat-openFiles"]')!

    it('shows the number of changed files, with a title that says what it counts', () => {
      gitChanges.count.set(3)
      const { ref, host } = render()
      try {
        expect(badge(host)?.textContent?.trim()).toBe('3')
        expect(filesButton(host).title).toBe('Files · 3 changed files')
      } finally {
        ref.destroy()
      }
    })

    it('says changed file, in the singular, for one', () => {
      gitChanges.count.set(1)
      const { ref, host } = render()
      try {
        expect(badge(host)?.textContent?.trim()).toBe('1')
        expect(filesButton(host).title).toBe('Files · 1 changed file')
      } finally {
        ref.destroy()
      }
    })

    it.each([0, null])('shows no badge and a plain title when the count is %s', (count) => {
      gitChanges.count.set(count)
      const { ref, host } = render()
      try {
        expect(badge(host)).toBeNull()
        expect(filesButton(host).title).toBe('Files')
      } finally {
        ref.destroy()
      }
    })

    it('never falls back on the total number of file entries of the exchanges', () => {
      exchangeState.fileCount.set(7)
      gitChanges.count.set(null)
      const { ref, host } = render()
      try {
        expect(badge(host)).toBeNull()
        expect(filesButton(host).title).not.toContain('7')
      } finally {
        ref.destroy()
      }
    })

    it('hides the badge while the Files drawer is open, and brings it back when it closes', () => {
      gitChanges.count.set(3)
      const { ref, host } = render()
      try {
        ref.instance['exchangeOpen'].set(true)
        ref.changeDetectorRef.detectChanges()
        expect(badge(host)).toBeNull()

        ref.instance['exchangeOpen'].set(false)
        ref.changeDetectorRef.detectChanges()
        expect(badge(host)?.textContent?.trim()).toBe('3')
      } finally {
        ref.destroy()
      }
    })

    it('follows the count as it changes', () => {
      gitChanges.count.set(2)
      const { ref, host } = render()
      try {
        gitChanges.count.set(5)
        ref.changeDetectorRef.detectChanges()
        expect(badge(host)?.textContent?.trim()).toBe('5')
      } finally {
        ref.destroy()
      }
    })

    it('tells the state which case is on display and whether the drawer is open', () => {
      const { ref } = render()
      try {
        expect(gitChanges.bind).toHaveBeenLastCalledWith('c-1', false)

        ref.instance['exchangeOpen'].set(true)
        ref.changeDetectorRef.detectChanges()

        expect(gitChanges.bind).toHaveBeenLastCalledWith('c-1', true)
      } finally {
        ref.destroy()
      }
    })
  })

  describe('Open buttons of the files a message carries', () => {
    const userText = [
      'look',
      '',
      '[Files attached to the case exchange: report.pdf]',
      '[Files referenced: namespace:docs/readme.md]',
    ].join('\n')
    const userMessageEvent = {
      id: 'm-1',
      type: 'MessageEvent',
      caseId: 'c-1',
      namespaceId: 'ns-1',
      timestamp: '2026-01-01T00:00:00Z',
      metadata: { id: '', created: '', modified: '', removed: false },
      actor: { id: 'u-1', role: ActorRoleEnum.USER, displayName: 'You' },
      content: [{ type: 'Text', content: userText }],
    }

    let originalEventSource: typeof EventSource

    beforeEach(() => {
      originalEventSource = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
    })

    afterEach(() => {
      globalThis.EventSource = originalEventSource
    })

    function renderChat(): { ref: ComponentRef<CaseChatComponent>; host: HTMLElement } {
      TestBed.overrideComponent(CaseChatComponent, {
        remove: {
          imports: [
            DrawerComponent,
            ExchangeShellComponent,
            CaseUsageComponent,
            KebabMenuComponent,
            ConfirmDialogComponent,
            ComposerAttachmentsComponent,
            VoiceRecorderComponent,
          ],
        },
        add: {
          imports: [
            StubDrawerComponent,
            StubExchangeShellComponent,
            StubCaseUsageComponent,
            StubKebabMenuComponent,
            StubConfirmDialogComponent,
            StubComposerAttachmentsComponent,
            StubVoiceRecorderComponent,
          ],
        },
      })
      const ref = makeComponent()
      ref.instance['events'].set([userMessageEvent] as never)
      TestBed.inject(ApplicationRef).attachView(ref.hostView)
      ref.changeDetectorRef.detectChanges()
      return { ref, host: ref.location.nativeElement as HTMLElement }
    }

    const chipButtons = (host: HTMLElement): HTMLButtonElement[] =>
      Array.from(host.querySelectorAll<HTMLButtonElement>('agentos-file-chip .file-chip__open'))

    it('shows every file chip of a sent message as an open button', () => {
      const { ref, host } = renderChat()
      try {
        expect(chipButtons(host).map((button) => button.getAttribute('aria-label'))).toEqual([
          'Open case:report.pdf in the files panel',
          'Open namespace:docs/readme.md in the files panel',
        ])
      } finally {
        ref.destroy()
      }
    })

    it('opens the Files panel on the file of the chip clicked, with a new request each click', () => {
      const { ref, host } = renderChat()
      try {
        ref.instance['openMembersPanel']()

        chipButtons(host)[1]!.click()

        expect(ref.instance['exchangeOpen']()).toBe(true)
        expect(ref.instance['drawerPanel']()).toBe('files')
        const second = ref.instance['fileOpenRequest']()
        expect(second?.ref).toEqual({ scope: ExchangeFileEntryScopeEnum.NAMESPACE, path: 'docs/readme.md' })

        chipButtons(host)[0]!.click()

        const first = ref.instance['fileOpenRequest']()
        expect(first?.ref).toEqual({ scope: ExchangeFileEntryScopeEnum.CASE, path: 'report.pdf' })
        expect(first!.seq).toBeGreaterThan(second!.seq)
      } finally {
        ref.destroy()
      }
    })
  })

  /**
   * The offer to share the case, made by the shell right after "Continue in…" (#1902). The banner is the real one; the
   * heavy children are stubbed, and the share panel is a stand-in that only says whether it is shown.
   */
  describe('offer to share the case (#1902)', () => {
    let originalEventSource: typeof EventSource

    beforeEach(() => {
      originalEventSource = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
      jest.spyOn(console, 'log').mockImplementation(() => undefined)
    })

    afterEach(() => {
      globalThis.EventSource = originalEventSource
      jest.restoreAllMocks()
    })

    /** Renders the chat with [offer] given by the shell, as a member (or as a guest) of the case. */
    function render(
      offer: { namespaceName: string } | null,
      guest = false
    ): { ref: ComponentRef<CaseChatComponent>; host: HTMLElement; closed: jest.Mock } {
      TestBed.overrideComponent(CaseChatComponent, {
        remove: {
          imports: [
            DrawerComponent,
            ExchangeShellComponent,
            CaseUsageComponent,
            CaseMembersComponent,
            KebabMenuComponent,
            ConfirmDialogComponent,
            ComposerAttachmentsComponent,
            VoiceRecorderComponent,
          ],
        },
        add: {
          imports: [
            StubDrawerComponent,
            StubExchangeShellComponent,
            StubCaseUsageComponent,
            StubCaseMembersComponent,
            StubKebabMenuComponent,
            StubConfirmDialogComponent,
            StubComposerAttachmentsComponent,
            StubVoiceRecorderComponent,
          ],
        },
      })
      const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
      userState.currentUser.set({ id: 'u-0' } as User)
      memberState.listMembers.mockReturnValue(
        of([{ id: 'u-0', email: 'me@example.com', role: 'ADMIN', guest } as MemberItem])
      )
      const ref = makeComponent()
      ref.setInput('shareOffer', offer)
      const closed = jest.fn()
      ref.instance.shareOfferClosed.subscribe(closed)
      TestBed.inject(ApplicationRef).attachView(ref.hostView)
      ref.changeDetectorRef.detectChanges()
      return { ref, host: ref.location.nativeElement as HTMLElement, closed }
    }

    const banner = (host: HTMLElement): HTMLElement | null => host.querySelector('agentos-share-offer-banner')
    const click = (host: HTMLElement, label: string): void =>
      Array.from(host.querySelectorAll('agentos-share-offer-banner button'))
        .find((candidate) => candidate.textContent?.trim() === label)!
        .dispatchEvent(new MouseEvent('click', { bubbles: true }))

    it('shows the banner, naming the namespace, under the header of the case', () => {
      const { ref, host } = render({ namespaceName: 'Alpha' })
      try {
        expect(banner(host)?.textContent?.replace(/\s+/g, ' ')).toContain('Share this case with people in Alpha?')
        expect(
          host.querySelector('.case-chat__header')!.compareDocumentPosition(banner(host)!) &
            Node.DOCUMENT_POSITION_FOLLOWING
        ).toBeTruthy()
      } finally {
        ref.destroy()
      }
    })

    it('shows no banner without an offer', () => {
      const { ref, host } = render(null)
      try {
        expect(banner(host)).toBeNull()
      } finally {
        ref.destroy()
      }
    })

    it('shows no banner to a guest, who has no share panel', () => {
      const { ref, host } = render({ namespaceName: 'Alpha' }, true)
      try {
        expect(ref.instance['isGuest']()).toBe(true)
        expect(banner(host)).toBeNull()
      } finally {
        ref.destroy()
      }
    })

    it('opens the share panel on Share..., and tells the shell the offer is spent', () => {
      const { ref, host, closed } = render({ namespaceName: 'Alpha' })
      try {
        click(host, 'Share...')
        ref.changeDetectorRef.detectChanges()

        expect(ref.instance['drawerPanel']()).toBe('members')
        expect(ref.instance['exchangeOpen']()).toBe(true)
        expect(host.querySelector('agentos-case-members')).not.toBeNull()
        expect(closed).toHaveBeenCalledTimes(1)
      } finally {
        ref.destroy()
      }
    })

    it('only tells the shell on Not now: nothing opens and nothing is sent', () => {
      const { ref, host, closed } = render({ namespaceName: 'Alpha' })
      try {
        click(host, 'Not now')
        ref.changeDetectorRef.detectChanges()

        expect(closed).toHaveBeenCalledTimes(1)
        expect(ref.instance['exchangeOpen']()).toBe(false)
        expect(ref.instance['drawerPanel']()).toBe('files')
        expect(host.querySelector('agentos-case-members')).toBeNull()
        expect(http.post).not.toHaveBeenCalled()
      } finally {
        ref.destroy()
      }
    })

    it('removes the banner when the shell withdraws the offer', () => {
      const { ref, host } = render({ namespaceName: 'Alpha' })
      try {
        expect(banner(host)).not.toBeNull()

        ref.setInput('shareOffer', null)
        ref.changeDetectorRef.detectChanges()

        expect(banner(host)).toBeNull()
      } finally {
        ref.destroy()
      }
    })
  })

  describe('kill with confirmation', () => {
    it('clicking kill does not call the API until confirmed', () => {
      const ref = makeComponent()
      // Simulate clicking the kill button (sets confirmingKill to true, does NOT call API)
      ref.instance['confirmingKill'].set(true)
      expect(http.post).not.toHaveBeenCalled()
    })

    it('cancelling the kill dialog fires no request and closes the dialog', () => {
      const ref = makeComponent()
      ref.instance['confirmingKill'].set(true)
      // Simulate cancel (what the (cancelled) output does)
      ref.instance['confirmingKill'].set(false)
      expect(http.post).not.toHaveBeenCalled()
      expect(ref.instance['confirmingKill']()).toBe(false)
    })

    it('confirming kill POSTs to the kill endpoint and closes the dialog', () => {
      const ref = makeComponent()
      ref.instance['confirmingKill'].set(true)
      // Simulate confirming (what the (confirmed) output does)
      ref.instance['kill']()
      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/kill', {})
      expect(ref.instance['confirmingKill']()).toBe(false)
    })
  })

  describe('rewind', () => {
    const metadata = { id: '', created: '', modified: '', removed: false }
    const message = (id: string, role: 'USER' | 'AGENT', text: string): CaseMessageEvent =>
      ({
        id,
        type: 'MessageEvent',
        caseId: 'c-1',
        namespaceId: 'ns-1',
        timestamp: '2026-01-01T10:00:00Z',
        metadata,
        actor: { id: role === 'USER' ? 'u-1' : 'a-1', role, displayName: role },
        content: [{ type: 'Text', content: text }],
      }) as unknown as CaseMessageEvent
    const userMessage = (id = 'm-1', text = 'first question') => message(id, 'USER', text)

    let original: typeof EventSource
    let eventSourceCtor: jest.Mock

    beforeEach(() => {
      original = globalThis.EventSource
      eventSourceCtor = jest.fn(() => Object.assign(new EventTarget(), { close: jest.fn() }))
      globalThis.EventSource = eventSourceCtor as unknown as typeof EventSource
    })

    afterEach(() => {
      globalThis.EventSource = original
    })

    it('POSTs the event id, reinitialises the chat and puts the message text back in the composer', () => {
      const ref = makeComponent()
      try {
        ref.instance['events'].set([userMessage('m-1', 'first question'), message('m-2', 'AGENT', 'an answer')])
        const caseState = TestBed.inject(CaseStateService)

        ref.instance['askRewind'](userMessage('m-1', 'first question'))
        // Asking never acts: the confirmation comes first.
        expect(http.post).not.toHaveBeenCalled()
        ref.instance['rewind']()

        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/rewind', { eventId: 'm-1' })
        expect(caseState.updateCaseStatus).toHaveBeenCalledWith('c-1', 'IDLE')
        // reinitialise(): the history is cleared and the stream reopened, to replay the shortened one.
        expect(ref.instance['events']()).toEqual([])
        expect(eventSourceCtor).toHaveBeenCalledTimes(1)
        expect(ref.instance['inputValue']()).toBe('first question')
        expect(ref.instance['rewindTarget']()).toBeNull()
      } finally {
        ref.destroy()
      }
    })

    it('leaves the chat and the composer unchanged when the server refuses', () => {
      const error = jest.spyOn(console, 'error').mockImplementation(() => undefined)
      const ref = makeComponent()
      try {
        const events = [userMessage('m-1'), message('m-2', 'AGENT', 'an answer')]
        ref.instance['events'].set(events)
        ref.instance['inputValue'].set('a draft')
        http.post.mockReturnValueOnce(throwError(() => new HttpErrorResponse({ status: 409 })))

        ref.instance['askRewind'](userMessage('m-1'))
        ref.instance['rewind']()

        expect(ref.instance['events']()).toEqual(events)
        expect(ref.instance['inputValue']()).toBe('a draft')
        expect(eventSourceCtor).not.toHaveBeenCalled()
        expect(TestBed.inject(CaseStateService).updateCaseStatus).not.toHaveBeenCalled()
        // The request is over: rewinding is possible again.
        expect(ref.instance['canRewind']()).toBe(true)
      } finally {
        ref.destroy()
        error.mockRestore()
      }
    })

    it('does nothing when the confirmation is cancelled', () => {
      const ref = makeComponent()
      ref.instance['askRewind'](userMessage())
      expect(ref.instance['rewindTarget']()).not.toBeNull()

      ref.instance['rewindTarget'].set(null)
      ref.instance['rewind']()

      expect(http.post).not.toHaveBeenCalled()
    })

    it('is not offered while the agent runs', () => {
      const ref = makeComponent()
      ref.instance['isRunning'].set(true)

      expect(ref.instance['canRewind']()).toBe(false)
      ref.instance['askRewind'](userMessage())
      expect(ref.instance['rewindTarget']()).toBeNull()
    })

    it('is not offered on a terminal case', () => {
      const ref = makeComponent()
      ref.instance['_sseStatus'].set('KILLED')

      expect(ref.instance['canRewind']()).toBe(false)
      ref.instance['askRewind'](userMessage())
      expect(ref.instance['rewindTarget']()).toBeNull()
    })

    it('is not offered without write access to the case', () => {
      const ref = makeComponent()
      exchangeState.canWriteCase.set(false)

      expect(ref.instance['canRewind']()).toBe(false)
      ref.instance['askRewind'](userMessage())
      expect(ref.instance['rewindTarget']()).toBeNull()
    })

    it('is not offered for an agent message', () => {
      const ref = makeComponent()

      ref.instance['askRewind'](message('m-2', 'AGENT', 'an answer'))

      expect(ref.instance['rewindTarget']()).toBeNull()
    })

    /**
     * What the actions bar under a bubble offers: the template binds its rewind button to canRewindMessage, like the
     * pencil to canEditMessage. The rendering of the button itself is covered by message-actions.component.spec.
     */
    describe('the rewind button under a bubble', () => {
      it('is offered under a user message, and never under an agent message', () => {
        const ref = makeComponent()

        expect(ref.instance['canRewindMessage'](userMessage())).toBe(true)
        expect(ref.instance['canRewindMessage'](message('m-2', 'AGENT', 'an answer'))).toBe(false)
      })

      it("is not offered under the message of a teammate, nor the pencil: a teammate's turn carries no buttons", () => {
        const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
        userState.currentUser.set({ id: 'u-1' } as User)
        const ref = makeComponent()
        const bob = {
          ...userMessage('m-3', 'from Bob'),
          actor: { id: 'u-2', role: ActorRoleEnum.USER, displayName: 'Bob' },
        } as CaseMessageEvent

        expect(ref.instance['canRewindMessage'](bob)).toBe(false)
        expect(ref.instance['canEditMessage'](bob)).toBe(false)
      })

      describe('as rendered', () => {
        /** Renders the chat with [events] in its timeline. Must run before anything else injects from the TestBed. */
        function renderChat(events: CaseMessageEvent[]): { ref: ComponentRef<CaseChatComponent>; host: HTMLElement } {
          TestBed.overrideComponent(CaseChatComponent, {
            remove: {
              imports: [
                DrawerComponent,
                ExchangeShellComponent,
                CaseUsageComponent,
                KebabMenuComponent,
                ConfirmDialogComponent,
                ComposerAttachmentsComponent,
                VoiceRecorderComponent,
              ],
            },
            add: {
              imports: [
                StubDrawerComponent,
                StubExchangeShellComponent,
                StubCaseUsageComponent,
                StubKebabMenuComponent,
                StubConfirmDialogComponent,
                StubComposerAttachmentsComponent,
                StubVoiceRecorderComponent,
              ],
            },
          })
          const ref = makeComponent()
          ref.instance['events'].set(events)
          TestBed.inject(ApplicationRef).attachView(ref.hostView)
          ref.changeDetectorRef.detectChanges()
          return { ref, host: ref.location.nativeElement as HTMLElement }
        }

        /** The rewind buttons of the actions bar of each bubble, in timeline order. */
        const rewindButtons = (host: HTMLElement): HTMLButtonElement[][] =>
          Array.from(host.querySelectorAll('agentos-message-actions')).map((bar) =>
            Array.from(bar.querySelectorAll('button')).filter((button) => button.title === REWIND_TOOLTIP)
          )

        it('shows the button in the actions bar of a user message, and not in the one of an agent message', () => {
          const { ref, host } = renderChat([userMessage('m-1'), message('m-2', 'AGENT', 'an answer')])
          try {
            expect(rewindButtons(host).map((buttons) => buttons.length)).toEqual([1, 0])
            // The old floating button over the bubble is gone.
            expect(host.querySelector('.case-chat__bubble-rewind')).toBeNull()
          } finally {
            ref.destroy()
          }
        })

        it('opens the confirmation for that message when clicked, and sends nothing', () => {
          const { ref, host } = renderChat([userMessage('m-1'), message('m-2', 'AGENT', 'an answer')])
          try {
            rewindButtons(host)[0]![0]!.click()

            expect(ref.instance['rewindTarget']()?.id).toBe('m-1')
            expect(http.post).not.toHaveBeenCalled()
          } finally {
            ref.destroy()
          }
        })

        it('shows an agent reply with a robot avatar, and none on a message of the current user', () => {
          const { ref, host } = renderChat([userMessage('m-1'), message('m-2', 'AGENT', 'an answer')])
          try {
            const agentTurns = host.querySelectorAll('.case-chat__turn--ai')
            expect(agentTurns).toHaveLength(1)
            expect(agentTurns[0]!.querySelector('.case-chat__agent-avatar')).not.toBeNull()
            expect(host.querySelectorAll('.case-chat__agent-avatar')).toHaveLength(1)
          } finally {
            ref.destroy()
          }
        })

        it('removes the button once the case can no longer be rewound', () => {
          const { ref, host } = renderChat([userMessage('m-1'), message('m-2', 'AGENT', 'an answer')])
          try {
            exchangeState.canWriteCase.set(false)
            ref.changeDetectorRef.detectChanges()

            expect(rewindButtons(host).map((buttons) => buttons.length)).toEqual([0, 0])
          } finally {
            ref.destroy()
          }
        })
      })

      it('is hidden on every bubble whenever the case cannot be rewound', () => {
        const ref = makeComponent()
        const blockers: Array<() => void> = [
          () => ref.instance['isRunning'].set(true),
          () => ref.instance['_sseStatus'].set('KILLED'),
          () => exchangeState.canWriteCase.set(false),
        ]

        for (const block of blockers) {
          ref.instance['isRunning'].set(false)
          ref.instance['_sseStatus'].set('')
          exchangeState.canWriteCase.set(true)
          expect(ref.instance['canRewindMessage'](userMessage())).toBe(true)

          block()

          expect(ref.instance['canRewindMessage'](userMessage())).toBe(false)
        }
      })
    })

    it('is not offered in a shared case, and comes back when the case is no longer shared', () => {
      const ref = makeComponent()
      expect(ref.instance['canRewindMessage'](userMessage())).toBe(true)

      // Others read and answer this history: erasing or forking it under them is confusing.
      shareCase(ref, 2)
      expect(ref.instance['canRewind']()).toBe(false)
      expect(ref.instance['canRewindMessage'](userMessage())).toBe(false)
      ref.instance['askRewind'](userMessage())
      expect(ref.instance['rewindTarget']()).toBeNull()

      shareCase(ref, 1)
      expect(ref.instance['canRewindMessage'](userMessage())).toBe(true)
    })

    it('is not offered while a message is being sent', () => {
      const ref = makeComponent()
      ref.instance['submitting'] = true

      expect(ref.instance['canRewind']()).toBe(false)
    })

    it('does not refill the composer of another case when the user switched during the request', () => {
      const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
      const ref = makeComponent()
      try {
        const response = new Subject<unknown>()
        http.post.mockReturnValueOnce(response)
        ref.instance['askRewind'](userMessage('m-1', 'text of the old case'))
        ref.instance['rewind']()

        ref.instance['caseId'] = 'c-2'
        ref.instance['reinitialise']()
        eventSourceCtor.mockClear()
        response.next({})
        response.complete()

        expect(ref.instance['inputValue']()).toBe('')
        expect(eventSourceCtor).not.toHaveBeenCalled()
        expect(TestBed.inject(CaseStateService).updateCaseStatus).not.toHaveBeenCalled()
      } finally {
        ref.destroy()
        log.mockRestore()
      }
    })

    it('blocks a second rewind while the first is in flight', () => {
      const ref = makeComponent()
      http.post.mockReturnValueOnce(new Subject<unknown>())
      ref.instance['askRewind'](userMessage())
      ref.instance['rewind']()

      expect(ref.instance['canRewind']()).toBe(false)
      ref.instance['askRewind'](userMessage())
      expect(ref.instance['rewindTarget']()).toBeNull()
    })
  })

  describe('delete a message or a file', () => {
    const metadata = { id: '', created: '', modified: '', removed: false }
    const text = (id: string, role: ActorRoleEnum, actorId: string, body = id, startsAgentTurn?: boolean) =>
      ({
        id,
        type: 'MessageEvent',
        caseId: 'c-1',
        namespaceId: 'ns-1',
        timestamp: '2026-01-01T10:00:00Z',
        metadata,
        actor: { id: actorId, role, displayName: actorId },
        content: [{ type: 'Text', content: body }],
        startsAgentTurn,
      }) as unknown as CaseMessageEvent
    const mine = (id = 'm-1', body = 'my question') => text(id, ActorRoleEnum.USER, 'u-1', body)
    const agentMessage = (id = 'm-2', body = 'an answer') => text(id, ActorRoleEnum.AGENT, 'a-1', body)
    const teammate = (id = 'm-3') => text(id, ActorRoleEnum.USER, 'u-2')

    let original: typeof EventSource

    beforeEach(() => {
      original = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
      const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
      userState.currentUser.set({ id: 'u-1' } as User)
    })

    afterEach(() => {
      globalThis.EventSource = original
    })

    describe('who can delete which message', () => {
      it('offers it on my own message and on an agent message', () => {
        const ref = makeComponent()

        expect(ref.instance['canDeleteMessage'](mine())).toBe(true)
        expect(ref.instance['canDeleteMessage'](agentMessage())).toBe(true)
      })

      it('never offers it on the message of a teammate', () => {
        const ref = makeComponent()

        expect(ref.instance['canDeleteMessage'](teammate())).toBe(false)
      })

      it('offers it in a shared case too: on my message, on an agent answer, not on a teammate message', () => {
        const ref = makeComponent()
        shareCase(ref, 2)

        expect(ref.instance['canDeleteMessage'](mine())).toBe(true)
        expect(ref.instance['canDeleteMessage'](agentMessage())).toBe(true)
        expect(ref.instance['canDeleteMessage'](teammate())).toBe(false)
      })

      it('offers it on my own message to the team, with copy, but no edit nor rewind', () => {
        const ref = makeComponent()
        shareCase(ref, 2)
        const toTeam = text('m-9', ActorRoleEnum.USER, 'u-1', 'hello team', false)

        expect(ref.instance['hasMessageActions'](toTeam)).toBe(true)
        expect(ref.instance['canDeleteMessage'](toTeam)).toBe(true)
        expect(ref.instance['canEditMessage'](toTeam)).toBe(false)
        expect(ref.instance['canRewindMessage'](toTeam)).toBe(false)
      })

      it('never offers it on the message that gave an agent the floor', () => {
        const ref = makeComponent()
        const handoff = {
          ...mine('m-h', 'Raise-hand point'),
          sessionContext: { handRaise: { agentName: 'Architect', reason: 'risk', invitedBy: 'Me' } },
        } as unknown as CaseMessageEvent

        expect(ref.instance['canDeleteMessage'](handoff)).toBe(false)
      })

      it('is not offered to a guest', () => {
        const ref = makeComponent()
        ref.instance['memberDirectory'].set([{ id: 'u-1', role: 'MEMBER', guest: true } as MemberItem])

        expect(ref.instance['canDeleteMessage'](mine())).toBe(false)
      })

      it('is not offered without write access to the case', () => {
        const ref = makeComponent()
        exchangeState.canWriteCase.set(false)

        expect(ref.instance['canDeleteMessage'](mine())).toBe(false)
      })

      it('is not offered while the case runs, on a case that has ended, nor while a message is being sent', () => {
        const ref = makeComponent()

        ref.instance['isRunning'].set(true)
        expect(ref.instance['canDeleteMessage'](mine())).toBe(false)
        ref.instance['isRunning'].set(false)

        ref.instance['_sseStatus'].set('KILLED')
        expect(ref.instance['canDeleteMessage'](mine())).toBe(false)
        ref.instance['_sseStatus'].set('')

        ref.instance['submitting'] = true
        expect(ref.instance['canDeleteMessage'](mine())).toBe(false)
        ref.instance['submitting'] = false

        expect(ref.instance['canDeleteMessage'](mine())).toBe(true)
      })

      it('is not offered while a bubble is being edited, nor while a re-run is on its way', () => {
        const ref = makeComponent()
        ref.instance['events'].set([mine('m-1'), agentMessage('m-2')])

        ref.instance['startMessageEdit'](mine('m-1'))
        expect(ref.instance['canDeleteMessage'](agentMessage('m-2'))).toBe(false)
        ref.instance['cancelMessageEdit']()
        expect(ref.instance['canDeleteMessage'](agentMessage('m-2'))).toBe(true)

        ref.instance['pendingRerun'].set({ targetId: 'm-1', text: 'edited' })
        expect(ref.instance['canDeleteMessage'](agentMessage('m-2'))).toBe(false)
      })
    })

    describe('deleting a message', () => {
      it('asks first: opening the confirmation sends nothing', () => {
        const ref = makeComponent()

        ref.instance['askDeleteMessage'](mine())

        expect(ref.instance['deleteMessageTarget']()?.id).toBe('m-1')
        expect(http.delete).not.toHaveBeenCalled()
      })

      it('does not even ask for a message that cannot be deleted', () => {
        const ref = makeComponent()

        ref.instance['askDeleteMessage'](teammate())

        expect(ref.instance['deleteMessageTarget']()).toBeNull()
      })

      it('sends the delete, closes the dialog and removes the message from the timeline, keeping the others', () => {
        const ref = makeComponent()
        ref.instance['events'].set([mine('m-1'), agentMessage('m-2')])
        ref.instance['askDeleteMessage'](mine('m-1'))

        ref.instance['deleteMessage']()

        expect(http.delete).toHaveBeenCalledWith('/api/cases/c-1/messages/m-1')
        expect(ref.instance['deleteMessageTarget']()).toBeNull()
        expect(ref.instance['events']().map((event) => event.id)).toEqual(['m-2'])
      })

      it('does nothing when the confirmation is cancelled', () => {
        const ref = makeComponent()
        ref.instance['events'].set([mine('m-1')])
        ref.instance['askDeleteMessage'](mine('m-1'))

        ref.instance['deleteMessageTarget'].set(null)
        ref.instance['deleteMessage']()

        expect(http.delete).not.toHaveBeenCalled()
        expect(ref.instance['events']()).toHaveLength(1)
      })

      it('keeps the message and says why when the server refuses', () => {
        const error = jest.spyOn(console, 'error').mockImplementation(() => undefined)
        try {
          const ref = makeComponent()
          ref.instance['events'].set([mine('m-1'), agentMessage('m-2')])
          const cases: Array<[number, string]> = [
            [403, 'You can only delete your own messages.'],
            [409, 'Wait for the agent to finish before deleting a message.'],
            [500, 'The message could not be deleted.'],
          ]
          for (const [status, message] of cases) {
            http.delete.mockReturnValueOnce(throwError(() => new HttpErrorResponse({ status })))

            ref.instance['askDeleteMessage'](mine('m-1'))
            ref.instance['deleteMessage']()

            expect(ref.instance['events']().map((event) => event.id)).toEqual(['m-1', 'm-2'])
            expect(ref.instance['sendError']()).toBe(message)
            // The request is over: deleting is possible again.
            expect(ref.instance['canDeleteMessage'](mine('m-1'))).toBe(true)
          }
        } finally {
          error.mockRestore()
        }
      })

      it('blocks a second deletion while the first is in flight', () => {
        const ref = makeComponent()
        http.delete.mockReturnValueOnce(new Subject<unknown>())
        ref.instance['events'].set([mine('m-1'), agentMessage('m-2')])
        ref.instance['askDeleteMessage'](mine('m-1'))
        ref.instance['deleteMessage']()

        expect(ref.instance['canDeleteMessage'](agentMessage('m-2'))).toBe(false)
        ref.instance['askDeleteMessage'](agentMessage('m-2'))
        expect(ref.instance['deleteMessageTarget']()).toBeNull()
      })

      it('does not touch the timeline of another case when the user switched during the request', () => {
        const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
        const ref = makeComponent()
        try {
          const response = new Subject<unknown>()
          http.delete.mockReturnValueOnce(response)
          ref.instance['events'].set([mine('m-1')])
          ref.instance['askDeleteMessage'](mine('m-1'))
          ref.instance['deleteMessage']()

          ref.instance['caseId'] = 'c-2'
          ref.instance['reinitialise']()
          ref.instance['events'].set([mine('m-1', 'same id, other case')])
          response.next(null)
          response.complete()

          expect(ref.instance['events']().map((event) => event.id)).toEqual(['m-1'])
        } finally {
          ref.destroy()
          log.mockRestore()
        }
      })
    })

    describe('the deletion told by the stream', () => {
      let source: EventTarget & { close: jest.Mock }
      let ref: ComponentRef<CaseChatComponent>

      const emit = (type: string, event: object) =>
        source.dispatchEvent(new MessageEvent(type, { data: JSON.stringify({ type, ...event }) }))

      beforeEach(() => {
        source = Object.assign(new EventTarget(), { close: jest.fn() })
        globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
        jest.spyOn(console, 'log').mockImplementation(() => undefined)
        ref = makeComponent()
        ref.instance['connectSse']()
      })

      afterEach(() => {
        ref.destroy()
        jest.restoreAllMocks()
      })

      it('removes every deleted event from the timeline, and does not keep itself in the log', () => {
        emit('MessageEvent', mine('m-1'))
        emit('MessageEvent', agentMessage('m-2'))
        emit('ToolRequestEvent', { id: 't-1', toolRequestId: 'r-1', toolName: 'X__y' })
        expect(ref.instance['events']()).toHaveLength(3)

        emit('case-event', {
          type: 'MessageDeletedEvent',
          id: 'd-1',
          caseId: 'c-1',
          messageId: 'm-1',
          deletedEventIds: ['m-1', 't-1'],
        })

        expect(ref.instance['events']().map((event) => event.id)).toEqual(['m-2'])
        expect(ref.instance['events']().some((event) => event.type === 'MessageDeletedEvent')).toBe(false)
      })

      it('is understood on its own channel name too', () => {
        emit('MessageEvent', mine('m-1'))

        emit('MessageDeletedEvent', { id: 'd-1', messageId: 'm-1', deletedEventIds: ['m-1'] })

        expect(ref.instance['events']()).toEqual([])
      })

      it('removes the message alone when the event carries no list of ids', () => {
        emit('MessageEvent', mine('m-1'))
        emit('MessageEvent', agentMessage('m-2'))

        emit('case-event', { type: 'MessageDeletedEvent', id: 'd-1', messageId: 'm-1' })

        expect(ref.instance['events']().map((event) => event.id)).toEqual(['m-2'])
      })

      it('forgets what the chat held about the deleted message: markdown, editor, error and comments', () => {
        emit('MessageEvent', mine('m-1'))
        emit('MessageEvent', agentMessage('m-2'))
        ref.instance['rerunError'].set({ eventId: 'm-1', message: 'nope' })
        ref.instance['editingId'].set('m-1')
        ref.instance['annotations'].set([
          { id: 'a-1', eventId: 'm-2', quote: 'q', comment: 'c', from: 0, to: 1 },
          { id: 'a-2', eventId: 'm-9', quote: 'q', comment: 'c', from: 0, to: 1 },
        ])

        emit('case-event', { type: 'MessageDeletedEvent', id: 'd-1', messageId: 'm-2', deletedEventIds: ['m-2'] })
        emit('case-event', { type: 'MessageDeletedEvent', id: 'd-2', messageId: 'm-1', deletedEventIds: ['m-1'] })

        expect(ref.instance['messageHtmlCache'].has('m-1')).toBe(false)
        expect(ref.instance['messageHtmlCache'].has('m-2')).toBe(false)
        expect(ref.instance['rerunError']()).toBeNull()
        expect(ref.instance['editingId']()).toBeNull()
        expect(ref.instance['annotations']().map((annotation) => annotation.id)).toEqual(['a-2'])
      })

      it('lets the agent the user was waiting for run: it changes nothing of the running state', () => {
        emit('MessageEvent', mine('m-1'))
        ref.instance['isRunning'].set(true)

        emit('case-event', { type: 'MessageDeletedEvent', id: 'd-1', messageId: 'm-1', deletedEventIds: ['m-1'] })

        expect(ref.instance['isRunning']()).toBe(true)
      })
    })

    describe('deleting a file a message carries', () => {
      const caseFile = { name: 'pasted.png', path: 'pasted.png', scope: ExchangeFileEntryScopeEnum.CASE } as never
      const namespaceFile = {
        name: 'readme.md',
        path: 'docs/readme.md',
        scope: ExchangeFileEntryScopeEnum.NAMESPACE,
      } as never

      const deleteFile = () => exchangeState.deleteFile

      it('follows what the user can write: the case for a file of the case, the namespace for one of the namespace', () => {
        const ref = makeComponent()

        expect(ref.instance['canDeleteFile'](caseFile)).toBe(true)
        expect(ref.instance['canDeleteFile'](namespaceFile)).toBe(false)

        exchangeState.canWriteNamespace.set(true)
        exchangeState.canWriteCase.set(false)

        expect(ref.instance['canDeleteFile'](caseFile)).toBe(false)
        expect(ref.instance['canDeleteFile'](namespaceFile)).toBe(true)
      })

      it('is not offered to a guest, nor on a case that is closed', () => {
        const ref = makeComponent()
        ref.instance['_sseStatus'].set('KILLED')
        expect(ref.instance['canDeleteFile'](caseFile)).toBe(false)

        ref.instance['_sseStatus'].set('')
        ref.instance['memberDirectory'].set([{ id: 'u-1', role: 'MEMBER', guest: true } as MemberItem])
        expect(ref.instance['canDeleteFile'](caseFile)).toBe(false)
      })

      it('asks first, naming the file and the exchange, and says the message stays', () => {
        const ref = makeComponent()

        ref.instance['askDeleteFile'](caseFile)

        expect(ref.instance['deleteFileTarget']()).toEqual(caseFile)
        expect(ref.instance['deleteFileMessage']()).toBe(
          '"pasted.png" will be permanently deleted from the case files. The message stays. This cannot be undone.'
        )
        expect(deleteFile()).not.toHaveBeenCalled()
      })

      it('does not even ask for a file that cannot be deleted', () => {
        const ref = makeComponent()

        ref.instance['askDeleteFile'](namespaceFile)

        expect(ref.instance['deleteFileTarget']()).toBeNull()
      })

      it('deletes the file from its exchange once confirmed, and leaves the messages alone', async () => {
        const ref = makeComponent()
        ref.instance['events'].set([mine('m-1')])
        ref.instance['askDeleteFile'](caseFile)

        await ref.instance['deleteFile']()

        expect(deleteFile()).toHaveBeenCalledWith(ExchangeFileEntryScopeEnum.CASE, 'pasted.png')
        expect(ref.instance['deleteFileTarget']()).toBeNull()
        expect(ref.instance['events']().map((event) => event.id)).toEqual(['m-1'])
        expect(ref.instance['sendError']()).toBe('')
        expect(http.delete).not.toHaveBeenCalled()
      })

      it('deletes a file of the namespace when the user may write it', async () => {
        exchangeState.canWriteNamespace.set(true)
        const ref = makeComponent()
        ref.instance['askDeleteFile'](namespaceFile)

        await ref.instance['deleteFile']()

        expect(deleteFile()).toHaveBeenCalledWith(ExchangeFileEntryScopeEnum.NAMESPACE, 'docs/readme.md')
      })

      it('says why when the file could not be deleted', async () => {
        const ref = makeComponent()
        deleteFile().mockResolvedValueOnce({ success: false, error: 'File not found.' })
        ref.instance['askDeleteFile'](caseFile)

        await ref.instance['deleteFile']()

        expect(ref.instance['sendError']()).toBe('File not found.')

        deleteFile().mockResolvedValueOnce({ success: false })
        ref.instance['askDeleteFile'](caseFile)
        await ref.instance['deleteFile']()

        expect(ref.instance['sendError']()).toBe('The file could not be deleted.')
      })

      it('does nothing when the confirmation is cancelled', async () => {
        const ref = makeComponent()
        ref.instance['askDeleteFile'](caseFile)

        ref.instance['deleteFileTarget'].set(null)
        await ref.instance['deleteFile']()

        expect(deleteFile()).not.toHaveBeenCalled()
      })

      it('forgets a confirmation left open when the chat moves to another case', () => {
        const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
        const ref = makeComponent()
        try {
          ref.instance['askDeleteFile'](caseFile)
          ref.instance['askDeleteMessage'](mine())

          ref.instance['reinitialise']()

          expect(ref.instance['deleteFileTarget']()).toBeNull()
          expect(ref.instance['deleteMessageTarget']()).toBeNull()
        } finally {
          ref.destroy()
          log.mockRestore()
        }
      })
    })
  })

  describe('reopen', () => {
    let caseState: { addCase: jest.Mock; updateCaseTitle: jest.Mock; updateCaseStatus: jest.Mock }

    beforeEach(() => {
      caseState = TestBed.inject(CaseStateService) as unknown as typeof caseState
    })

    it('POSTs to the reopen endpoint, clears terminal state, and notifies CaseStateService', () => {
      const original = globalThis.EventSource
      const source = Object.assign(new EventTarget(), { close: jest.fn() })
      globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
      const ref = makeComponent()
      try {
        ref.instance['connectSse']()
        // Put the component in terminal state via _sseStatus (isTerminal is now a computed).
        ref.instance['_sseStatus'].set('KILLED')
        expect(ref.instance['isTerminal']()).toBe(true)

        ref.instance['reopen']()

        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/reopen', {})

        // http.post returns of({}) by default, so the next callback fires synchronously
        expect(caseState.updateCaseStatus).toHaveBeenCalledWith('c-1', 'IDLE')
        // reinitialise() resets _sseStatus to '', so isTerminal() becomes false.
        expect(ref.instance['isTerminal']()).toBe(false)
      } finally {
        ref.destroy()
        globalThis.EventSource = original
      }
    })

    describe('SSE replay regression — reopen after kill', () => {
      it('leaves isTerminal false and EventSource OPEN when KILLED is followed by IDLE in replay', () => {
        jest.useFakeTimers()
        const original = globalThis.EventSource
        const source = Object.assign(new EventTarget(), { close: jest.fn() })
        globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
        const ref = makeComponent()
        try {
          ref.instance['connectSse']()

          const emit = (type: string, id: string, fields: object = {}) =>
            source.dispatchEvent(new MessageEvent(type, { data: JSON.stringify({ type, id, ...fields }) }))

          // Replay: history contains KILLED then IDLE (written by reopen).
          emit('CaseStatusEvent', 'status-killed', { status: 'KILLED' })
          emit('CaseStatusEvent', 'status-idle', { status: 'IDLE' })

          // Before the debounce fires, isTerminal must already be false (computed is live).
          expect(ref.instance['isTerminal']()).toBe(false)

          // Advance past the debounce — the close must NOT fire because isTerminal() is false.
          jest.advanceTimersByTime(400)

          expect(source.close).not.toHaveBeenCalled()
          expect(ref.instance['eventSource']).not.toBeNull()
        } finally {
          ref.destroy()
          globalThis.EventSource = original
          jest.useRealTimers()
        }
      })

      it('closes the stream once the debounce elapses when a lone KILLED has no following IDLE', () => {
        jest.useFakeTimers()
        const original = globalThis.EventSource
        const source = Object.assign(new EventTarget(), { close: jest.fn() })
        globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
        const ref = makeComponent()
        try {
          ref.instance['connectSse']()

          const emit = (type: string, id: string, fields: object = {}) =>
            source.dispatchEvent(new MessageEvent(type, { data: JSON.stringify({ type, id, ...fields }) }))

          emit('CaseStatusEvent', 'status-killed', { status: 'KILLED' })

          // Before debounce: stream still open.
          expect(source.close).not.toHaveBeenCalled()

          jest.advanceTimersByTime(400)

          // After debounce: isTerminal() is true, so the stream must have been closed.
          expect(source.close).toHaveBeenCalledTimes(1)
          expect(ref.instance['eventSource']).toBeNull()
        } finally {
          ref.destroy()
          globalThis.EventSource = original
          jest.useRealTimers()
        }
      })

      it('superseded KILLED produces no terminal notice; only the latest CaseStatusEvent does', () => {
        const ref = makeComponent()
        try {
          const original = globalThis.EventSource
          const source = Object.assign(new EventTarget(), { close: jest.fn() })
          globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
          ref.instance['connectSse']()
          showTechnical.set(true)

          // Replay: KILLED superseded by IDLE
          ref.instance['events'].set([
            {
              type: 'CaseStatusEvent',
              id: 'status-killed',
              caseId: 'c-1',
              namespaceId: 'ns-1',
              timestamp: '',
              metadata: { id: 'status-killed', created: '', modified: '', removed: false },
              status: 'KILLED',
            } as import('@whoz-oss/agentos-api-client').CaseStatusEvent,
            {
              type: 'CaseStatusEvent',
              id: 'status-idle',
              caseId: 'c-1',
              namespaceId: 'ns-1',
              timestamp: '',
              metadata: { id: 'status-idle', created: '', modified: '', removed: false },
              status: 'IDLE',
            } as import('@whoz-oss/agentos-api-client').CaseStatusEvent,
          ])
          ref.instance['_sseStatus'].set('IDLE')

          const timeline = ref.instance['timeline']()
          const terminalNotices = timeline.filter(
            (item) => item.kind === 'notice' && item.notice.severity === 'terminal'
          )
          // The superseded KILLED must NOT produce a terminal notice.
          expect(terminalNotices).toHaveLength(0)

          // Now set only the KILLED event as the sole CaseStatusEvent — it IS the latest.
          ref.instance['events'].set([
            {
              type: 'CaseStatusEvent',
              id: 'status-killed',
              caseId: 'c-1',
              namespaceId: 'ns-1',
              timestamp: '',
              metadata: { id: 'status-killed', created: '', modified: '', removed: false },
              status: 'KILLED',
            } as import('@whoz-oss/agentos-api-client').CaseStatusEvent,
          ])
          ref.instance['_sseStatus'].set('KILLED')

          const timeline2 = ref.instance['timeline']()
          const terminalNotices2 = timeline2.filter(
            (item) => item.kind === 'notice' && item.notice.severity === 'terminal'
          )
          expect(terminalNotices2).toHaveLength(1)

          globalThis.EventSource = original
        } finally {
          ref.destroy()
        }
      })
    })
  })

  it('replaces the generic delegate tool card when its real content-wrapped output contains delegation JSON', () => {
    const ref = makeComponent()
    const toolRequestId = 'tool-request-1'
    const output = JSON.stringify([
      {
        delegationId: 'delegation-1',
        toolRequestId,
        subCaseId: 'sub-case-1',
        agentName: 'Research',
        success: true,
        result: '**Done**',
      },
    ])
    const request: ToolRequestEvent = {
      id: 'request-event-id',
      type: 'ToolRequestEvent',
      caseId: 'c-1',
      namespaceId: 'ns-1',
      timestamp: '2026-01-01T00:00:00Z',
      metadata: { id: 'request-event-id', created: '', modified: '', removed: false },
      toolName: 'DELEGATE__delegate',
      toolRequestId,
      args: '{"delegations":[]}',
    }
    const response: ToolResponseEvent = {
      id: 'response-event-id',
      type: 'ToolResponseEvent',
      caseId: 'c-1',
      namespaceId: 'ns-1',
      timestamp: '2026-01-01T00:00:01Z',
      metadata: { id: 'response-event-id', created: '', modified: '', removed: false },
      toolName: 'DELEGATE__delegate',
      toolRequestId,
      output: { content: output },
      success: true,
      images: [],
      toolMetadata: {},
    }

    // This is the exact source used by the generic tool-card OUTPUT block. Compare
    // semantically because structured tool output is pretty-printed for display.
    const extractedOutput = ref.instance['extractToolOutput']({
      requestId: toolRequestId,
      toolName: request.toolName,
      args: request.args ?? null,
      response,
    })
    expect(extractedOutput).not.toBeNull()
    expect(JSON.parse(extractedOutput!)).toEqual(JSON.parse(output))

    ref.instance['events'].set([request, response])

    const timeline = ref.instance['timeline']()
    expect(timeline).toHaveLength(1)
    expect(timeline[0]).toEqual(
      expect.objectContaining({
        kind: 'delegation',
        delegation: expect.objectContaining({
          delegationId: 'delegation-1',
          toolRequestId,
          subCaseId: 'sub-case-1',
        }),
      })
    )
    expect(timeline.some((item) => item.kind === 'tool')).toBe(false)
  })

  it('folds two consecutive tool calls into one group, and keeps a lone call as a card', () => {
    const ref = makeComponent()
    const metadata = { id: '', created: '', modified: '', removed: false }
    const request = (id: string): ToolRequestEvent => ({
      id: `req-${id}`,
      type: 'ToolRequestEvent',
      caseId: 'c-1',
      namespaceId: 'ns-1',
      timestamp: '2026-01-01T00:00:00Z',
      metadata,
      toolName: 'FILES__readFile',
      toolRequestId: id,
      args: '{"filePath":"a.ts"}',
    })

    ref.instance['events'].set([request('t-1')])
    expect(ref.instance['timeline']().map((item) => item.kind)).toEqual(['tool'])

    ref.instance['events'].set([request('t-1'), request('t-2')])
    const timeline = ref.instance['timeline']()
    expect(timeline.map((item) => item.kind)).toEqual(['toolGroup'])
    expect(timeline[0]).toEqual(expect.objectContaining({ groupId: 'group-t-1' }))
    expect(ref.instance['isToolGroupExpanded']('group-t-1')).toBe(false)
    ref.instance['toggleToolGroup']('group-t-1')
    expect(ref.instance['isToolGroupExpanded']('group-t-1')).toBe(true)
  })

  describe('live tool call grouping', () => {
    const metadata = { id: '', created: '', modified: '', removed: false }
    const base = { caseId: 'c-1', namespaceId: 'ns-1', timestamp: '2026-01-01T00:00:00Z', metadata }
    const request = (id: string): ToolRequestEvent => ({
      ...base,
      id: `req-${id}`,
      type: 'ToolRequestEvent',
      toolName: 'FILES__readFile',
      toolRequestId: id,
      args: '{"filePath":"a.ts"}',
    })
    const response = (id: string): ToolResponseEvent => ({
      ...base,
      id: `res-${id}`,
      type: 'ToolResponseEvent',
      toolName: 'FILES__readFile',
      toolRequestId: id,
      output: { content: 'ok' },
      success: true,
      images: [],
      toolMetadata: {},
    })
    // The backend streams one after each tool response, but never persists it.
    const thinking = (): ThinkingEvent => ({ ...base, id: 'thinking-1', type: 'ThinkingEvent' })

    it('stays one group when a transient ThinkingEvent is streamed between two calls, technical logs on', () => {
      showTechnical.set(true)
      const ref = makeComponent()
      ref.instance['events'].set([request('t-1'), response('t-1'), thinking(), request('t-2'), response('t-2')])

      const timeline = ref.instance['timeline']()
      expect(timeline.map((item) => item.kind)).toEqual(['toolGroup'])
      const group = timeline[0]
      expect(group?.kind === 'toolGroup' && group.calls).toHaveLength(2)
    })

    it('tracks a lone call and the group that grows from it under the same key', () => {
      const ref = makeComponent()

      ref.instance['events'].set([request('t-1'), response('t-1')])
      const [lone] = ref.instance['timeline']()
      expect(lone?.kind).toBe('tool')

      ref.instance['events'].set([request('t-1'), response('t-1'), request('t-2'), response('t-2')])
      const [group] = ref.instance['timeline']()
      expect(group?.kind).toBe('toolGroup')

      const track = ref.instance['trackTimelineItem']
      expect(track(0, lone!)).toBe('group-t-1')
      expect(track(0, group!)).toBe(track(0, lone!))
    })
  })

  describe('question timeline items', () => {
    const metadata = { id: '', created: '', modified: '', removed: false }
    const question = (userId?: string): QuestionEvent => ({
      id: 'q-1',
      type: 'QuestionEvent',
      caseId: 'c-1',
      namespaceId: 'ns-1',
      timestamp: '2026-01-01T00:00:00Z',
      metadata,
      agentId: 'agent-1',
      agentName: 'Agent',
      question: 'Which color?',
      questionType: QuestionEventQuestionTypeEnum.FREE_TEXT,
      userId,
    })
    const answer = (id: string, actorId: string, text: string): AnswerEvent => ({
      id,
      type: 'AnswerEvent',
      caseId: 'c-1',
      namespaceId: 'ns-1',
      timestamp: '2026-01-01T00:00:01Z',
      metadata,
      questionId: 'q-1',
      answer: text,
      actor: { id: actorId, role: ActorRoleEnum.USER, displayName: 'Someone' },
    })

    it('carries the matching answer on the question item', () => {
      const ref = makeComponent()
      ref.instance['events'].set([question(), answer('a-1', 'u-1', 'blue')])

      const timeline = ref.instance['timeline']()
      expect(timeline).toHaveLength(1)
      const item = timeline[0]
      expect(item).toEqual(expect.objectContaining({ kind: 'question' }))
      expect(item?.kind === 'question' && item.answer?.answer).toBe('blue')
    })

    it('leaves answer undefined while the question is unanswered', () => {
      const ref = makeComponent()
      ref.instance['events'].set([question()])

      const item = ref.instance['timeline']()[0]
      expect(item?.kind).toBe('question')
      expect(item?.kind === 'question' && item.answer).toBeUndefined()
    })

    it('keeps a question addressed to A pending on an answer from B, then picks the answer from A', () => {
      const ref = makeComponent()
      const fromB = answer('a-b', 'user-b', 'from B')
      ref.instance['events'].set([question('user-a'), fromB])

      let item = ref.instance['timeline']()[0]
      expect(item?.kind === 'question' && item.answer).toBeUndefined()

      const fromA = answer('a-a', 'user-a', 'from A')
      ref.instance['events'].set([question('user-a'), fromB, fromA])

      item = ref.instance['timeline']()[0]
      expect(item?.kind === 'question' && item.answer).toBe(fromA)
    })

    it('labels an answer You for the current user and by name for anyone else, falling back to You when unnamed', () => {
      const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
      userState.currentUser.set({ id: 'u-1' } as User)
      const ref = makeComponent()
      const mine = {
        ...answer('a-1', 'u-1', 'blue'),
        actor: { id: 'u-1', role: ActorRoleEnum.USER, displayName: 'Me' },
      }
      const theirs = answer('a-2', 'u-2', 'red')
      const unnamed = { ...theirs, actor: { id: 'u-2', role: ActorRoleEnum.USER } } as unknown as AnswerEvent

      expect(ref.instance['answerLabel'](mine)).toBe('You')
      expect(ref.instance['answerLabel'](theirs)).toBe('Someone')
      expect(ref.instance['answerLabel'](unnamed)).toBe('You')

      // The labels follow the signal: before the user is loaded, nobody is 'You' by id.
      userState.currentUser.set(null)
      expect(ref.instance['answerLabel'](mine)).toBe('Me')
    })

    it('labels the message of a collaborator with their name, and your own with You', () => {
      const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
      userState.currentUser.set({ id: 'u-1' } as User)
      const ref = makeComponent()

      expect(ref.instance['actorLabel']({ id: 'u-1', role: ActorRoleEnum.USER, displayName: 'Me' })).toBe('You')
      expect(ref.instance['actorLabel']({ id: 'u-2', role: ActorRoleEnum.USER, displayName: 'Bob' })).toBe('Bob')
      expect(ref.instance['actorLabel']({ id: 'a-1', role: ActorRoleEnum.AGENT, displayName: 'Dev' })).toBe('Dev')
    })

    it('puts a teammate on the left like an agent, with the colour of their avatar, and the current user on the right', () => {
      const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
      userState.currentUser.set({ id: 'u-1' } as User)
      const ref = makeComponent()
      const me = { id: 'U-1', role: ActorRoleEnum.USER, displayName: 'Me' }
      const bob = { id: 'u-2', role: ActorRoleEnum.USER, displayName: 'Bob' }
      const agent = { id: 'a-1', role: ActorRoleEnum.AGENT, displayName: 'Dev' }

      expect(ref.instance['isTeammate'](bob)).toBe(true)
      expect(ref.instance['isTeammate'](me)).toBe(false)
      expect(ref.instance['isTeammate'](agent)).toBe(false)
      // The hue is the one of the header avatar of that member, which is built from the same id.
      expect(ref.instance['authorHue'](bob)).toBe(hueOf('u-2'))
      expect(ref.instance['authorHue'](agent)).toBeNull()
    })

    it('offers no buttons under a message to the team, whoever wrote it, and keeps them under an agentic message', () => {
      const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
      userState.currentUser.set({ id: 'u-1' } as User)
      const ref = makeComponent()
      const from = (id: string, role: ActorRoleEnum, startsAgentTurn?: boolean) =>
        ({
          id: 'm',
          type: 'MessageEvent',
          actor: { id, role, displayName: id },
          content: [],
          startsAgentTurn,
        }) as unknown as CaseMessageEvent

      // My own message to the team: nothing runs from it, so it has no edit nor rewind, but it can be copied and deleted.
      expect(ref.instance['isTeamMessage'](from('u-1', ActorRoleEnum.USER, false))).toBe(true)
      expect(ref.instance['hasMessageActions'](from('u-1', ActorRoleEnum.USER, false))).toBe(true)
      expect(ref.instance['canEditMessage'](from('u-1', ActorRoleEnum.USER, false))).toBe(false)
      expect(ref.instance['canRewindMessage'](from('u-1', ActorRoleEnum.USER, false))).toBe(false)
      // A teammate's message, agentic or not.
      expect(ref.instance['hasMessageActions'](from('u-2', ActorRoleEnum.USER, false))).toBe(false)
      expect(ref.instance['hasMessageActions'](from('u-2', ActorRoleEnum.USER, true))).toBe(false)
      // My own agentic message (startsAgentTurn true or absent) and an agent's keep theirs.
      expect(ref.instance['isTeamMessage'](from('u-1', ActorRoleEnum.USER, true))).toBe(false)
      expect(ref.instance['isTeamMessage'](from('u-1', ActorRoleEnum.USER))).toBe(false)
      expect(ref.instance['hasMessageActions'](from('u-1', ActorRoleEnum.USER))).toBe(true)
      expect(ref.instance['canEditMessage'](from('u-1', ActorRoleEnum.USER))).toBe(true)
      expect(ref.instance['hasMessageActions'](from('a-1', ActorRoleEnum.AGENT))).toBe(true)
      expect(ref.instance['isTeamMessage'](from('a-1', ActorRoleEnum.AGENT, false))).toBe(false)
    })

    it('only treats an unanswered, non-OAuth question as pending (focus target)', () => {
      const ref = makeComponent()
      ref.instance['events'].set([question()])
      expect(ref.instance['pendingQuestionId']()).toBe('q-1')

      ref.instance['events'].set([question(), answer('a-1', 'u-1', 'blue')])
      expect(ref.instance['pendingQuestionId']()).toBeNull()

      ref.instance['events'].set([{ ...question(), questionType: QuestionEventQuestionTypeEnum.OAUTH_AUTHORIZE }])
      expect(ref.instance['pendingQuestionId']()).toBeNull()
    })

    it('does not post a second answer while one is in flight', () => {
      const ref = makeComponent()
      ref.instance['onQuestionAnswered'](question(), 'blue')
      ref.instance['onQuestionAnswered'](question(), 'blue')

      expect(http.post).toHaveBeenCalledTimes(1)
      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', { content: 'blue', answerToEventId: 'q-1' })
    })

    it('does not render the AnswerEvent as its own timeline item, even in technical mode', () => {
      const ref = makeComponent()
      showTechnical.set(true)
      ref.instance['events'].set([question(), answer('a-1', 'u-1', 'blue')])

      expect(ref.instance['timeline']().map((item) => item.kind)).toEqual(['question'])
    })
  })

  describe('technical logs', () => {
    const metadata = { id: '', created: '', modified: '', removed: false }
    const running = (id: string, timestamp: string): AgentRunningEvent => ({
      id,
      type: 'AgentRunningEvent',
      caseId: 'c-1',
      namespaceId: 'ns-1',
      timestamp,
      metadata,
      agentId: 'agent-1',
      agentName: 'dev',
    })

    it('shows the technical log lines with the preference as stored by default', () => {
      const ref = makeComponent()
      ref.instance['events'].set([running('r-1', '2026-01-01T10:20:30Z')])

      expect(ref.instance['timeline']().map((item) => item.kind)).toEqual(['technical'])
    })

    it('hides the technical log lines when the preference is off', () => {
      showTechnical.set(false)
      const ref = makeComponent()
      ref.instance['events'].set([running('r-1', '2026-01-01T10:20:30Z')])

      expect(ref.instance['timeline']()).toEqual([])
    })

    it('reacts to the preference being toggled', () => {
      const ref = makeComponent()
      ref.instance['events'].set([running('r-1', '2026-01-01T10:20:30Z')])
      showTechnical.set(false)
      expect(ref.instance['timeline']()).toEqual([])

      showTechnical.set(true)
      expect(ref.instance['timeline']()).toHaveLength(1)
    })

    it('still shows a warning when the preference is off: it is not a diagnostic', () => {
      showTechnical.set(false)
      const ref = makeComponent()
      const warning: WarnEvent = {
        id: 'w-1',
        type: 'WarnEvent',
        caseId: 'c-1',
        namespaceId: 'ns-1',
        timestamp: '2026-01-01T10:20:31Z',
        metadata,
        message: 'Integration JIRA could not be loaded for this message.',
      }
      ref.instance['events'].set([running('r-1', '2026-01-01T10:20:30Z'), warning])

      expect(ref.instance['timeline']()).toEqual([
        {
          kind: 'notice',
          eventId: 'w-1',
          notice: {
            severity: 'warning',
            title: 'Warning',
            detail: 'Integration JIRA could not be loaded for this message.',
          },
        },
      ])
    })

    const warnEvent = (id: string, message: string): WarnEvent => ({
      id,
      type: 'WarnEvent',
      caseId: 'c-1',
      namespaceId: 'ns-1',
      timestamp: '2026-01-01T10:20:31Z',
      metadata,
      message,
    })
    const userMessage = (id: string): CaseMessageEvent => ({
      id,
      type: 'MessageEvent',
      caseId: 'c-1',
      namespaceId: 'ns-1',
      timestamp: '2026-01-01T10:20:32Z',
      metadata,
      actor: { id: 'u-1', role: ActorRoleEnum.USER, displayName: 'You' },
      content: [],
      startsAgentTurn: true,
    })
    const notices = (ref: ComponentRef<CaseChatComponent>): string[] =>
      ref.instance['timeline']()
        .filter((item) => item.kind === 'notice')
        .map((item) => (item.kind === 'notice' ? (item.notice.detail ?? '') : ''))

    it('shows one warning per turn, however many agent runs repeat it', () => {
      // Every agent run of a message warns, delegates included, and a resume warns again.
      const ref = makeComponent()
      ref.instance['events'].set([
        warnEvent('w-1', 'Integration JIRA failed'),
        warnEvent('w-2', 'Integration JIRA failed'),
      ])

      expect(notices(ref)).toEqual(['Integration JIRA failed'])
    })

    it('warns again once the user has sent another message', () => {
      const ref = makeComponent()
      ref.instance['events'].set([
        warnEvent('w-1', 'Integration JIRA failed'),
        userMessage('m-1'),
        warnEvent('w-2', 'Integration JIRA failed'),
      ])

      expect(notices(ref)).toEqual(['Integration JIRA failed', 'Integration JIRA failed'])
    })

    it('keeps a second warning of the same turn when it says something else', () => {
      const ref = makeComponent()
      ref.instance['events'].set([warnEvent('w-1', 'Integration JIRA failed'), warnEvent('w-2', 'Agent dev not found')])

      expect(notices(ref)).toEqual(['Integration JIRA failed', 'Agent dev not found'])
    })

    it('carries the event timestamp on the technical item', () => {
      const ref = makeComponent()
      ref.instance['events'].set([running('r-1', '2026-01-01T10:20:30Z')])

      const item = ref.instance['timeline']()[0]
      expect(item?.kind === 'technical' && item.item).toEqual({
        label: 'Agent running: dev',
        timestamp: '2026-01-01T10:20:30Z',
      })
    })

    it('formats the timestamp as a date and a time, and falls back to nothing when unparsable', () => {
      const ref = makeComponent()
      const formatted: string = ref.instance['formatMessageDateTime']('2026-06-15T12:20:30Z')

      expect(formatted).toMatch(/2026/)
      expect(formatted).toMatch(/\d{2}:\d{2}:\d{2}/)
      expect(ref.instance['formatMessageDateTime']('not a date')).toBe('')
    })
  })

  describe('iteration limit', () => {
    const metadata = { id: '', created: '', modified: '', removed: false }
    const finished = (id: string, maxIterationsReached?: number): AgentFinishedEvent => ({
      id,
      type: 'AgentFinishedEvent',
      caseId: 'c-1',
      namespaceId: 'ns-1',
      timestamp: '2026-01-01T00:00:00Z',
      metadata,
      agentId: 'agent-1',
      agentName: 'dev',
      maxIterationsReached,
    })
    const userMessage = (id: string): CaseMessageEvent => ({
      id,
      type: 'MessageEvent',
      caseId: 'c-1',
      namespaceId: 'ns-1',
      timestamp: '2026-01-01T00:00:01Z',
      metadata,
      actor: { id: 'u-1', role: ActorRoleEnum.USER, displayName: 'You' },
      content: [],
      startsAgentTurn: true,
    })

    it('shows a run stopped at its limit outside technical mode, unlike a run that completed', () => {
      showTechnical.set(false)
      const ref = makeComponent()
      ref.instance['events'].set([finished('f-1', 20), finished('f-2')])

      const notices = ref.instance['timeline']().filter((item) => item.kind === 'notice')
      expect(notices).toHaveLength(1)
      expect(notices[0]).toEqual(
        expect.objectContaining({
          eventId: 'f-1',
          notice: expect.objectContaining({ title: 'Iteration limit reached' }),
        })
      )
      expect(notices[0]?.kind === 'notice' && notices[0].notice.detail).toContain('dev stopped after 20 iterations')
    })

    it('offers to continue the latest stop until the user writes again', () => {
      const ref = makeComponent()
      ref.instance['events'].set([finished('f-1', 20)])
      expect(ref.instance['continuableStopId']()).toBe('f-1')

      ref.instance['events'].set([finished('f-1', 20), userMessage('m-1')])
      expect(ref.instance['continuableStopId']()).toBeNull()

      ref.instance['events'].set([finished('f-1', 20), userMessage('m-1'), finished('f-2')])
      expect(ref.instance['continuableStopId']()).toBeNull()
    })

    it('treats a limit of 0 as reached', () => {
      const ref = makeComponent()
      ref.instance['events'].set([finished('f-0', 0)])

      expect(ref.instance['timeline']().map((item) => item.kind)).toEqual(['notice'])
      expect(ref.instance['continuableStopId']()).toBe('f-0')
    })

    it('does not continue while a message with attachments is being sent', () => {
      const ref = makeComponent()
      ref.instance['submitting'] = true
      ref.instance['continueAfterLimit']()

      expect(http.post).not.toHaveBeenCalled()
    })

    it('does not continue a case confirmed gone', () => {
      const ref = makeComponent()
      ref.instance['caseGone'].set(true)
      ref.instance['continueAfterLimit']()

      expect(http.post).not.toHaveBeenCalled()
    })

    it('continues by sending a message, once, and not while the agent runs', () => {
      const ref = makeComponent()
      ref.instance['continueAfterLimit']()
      ref.instance['continueAfterLimit']()

      expect(http.post).toHaveBeenCalledTimes(1)
      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', { content: 'Continue', userId: 'default-user' })
    })
  })
  /**
   * The turn figures are attached to the answer the turn produced, which is where a reader looks
   * for them. The arithmetic itself lives in turn-metrics.spec; this covers the wiring.
   */
  describe('turn metrics on the timeline', () => {
    const metadata = { id: '', created: '', modified: '', removed: false }

    const agentMessage = (id: string, timestamp: string) =>
      ({
        id,
        type: 'MessageEvent',
        caseId: 'c-1',
        namespaceId: 'ns-1',
        timestamp,
        metadata,
        actor: { role: 'AGENT', id: 'agent-1', name: 'Agent' },
        content: [{ type: 'TEXT', content: 'done' }],
      }) as never

    const runningEvent = (timestamp: string) =>
      ({
        id: `r-${timestamp}`,
        type: 'AgentRunningEvent',
        caseId: 'c-1',
        namespaceId: 'ns-1',
        timestamp,
        metadata,
      }) as never

    const finishedEvent = (id: string, timestamp: string, cost?: number) =>
      ({
        id,
        type: 'AgentFinishedEvent',
        caseId: 'c-1',
        namespaceId: 'ns-1',
        timestamp,
        metadata,
        agentId: 'agent-1',
        agentName: 'Agent',
        llmUsage: {
          inputTokens: 900,
          outputTokens: 350,
          cacheReadTokens: 0,
          cacheWriteTokens: 0,
          totalTokens: 1250,
          estimatedCostUsd: cost,
        },
      }) as never

    it('carries the figures on the agent message the turn closed', () => {
      const ref = makeComponent()
      ref.instance['events'].set([
        runningEvent('2026-01-01T00:00:00.000Z'),
        agentMessage('m-1', '2026-01-01T00:00:02.000Z'),
        finishedEvent('f-1', '2026-01-01T00:00:03.000Z', 0.42),
      ])

      const message = ref.instance['timeline']().find((item) => item.kind === 'message')!
      expect(message.kind).toBe('message')
      const metrics = (message as { metrics?: { totalTokens: number; cost?: number; durationMs?: number } }).metrics!
      expect(metrics.totalTokens).toBe(1250)
      expect(metrics.cost).toBe(0.42)
      expect(metrics.durationMs).toBe(3000)
    })

    it('leaves a user message untouched', () => {
      const ref = makeComponent()
      const userMessage = {
        id: 'm-0',
        type: 'MessageEvent',
        caseId: 'c-1',
        namespaceId: 'ns-1',
        timestamp: '2026-01-01T00:00:00.000Z',
        metadata,
        actor: { role: 'USER', id: 'u-1', name: 'User' },
        content: [{ type: 'TEXT', content: 'go' }],
      } as never
      ref.instance['events'].set([
        userMessage,
        runningEvent('2026-01-01T00:00:01.000Z'),
        finishedEvent('f-1', '2026-01-01T00:00:02.000Z', 0.1),
      ])

      const messages = ref.instance['timeline']().filter((item) => item.kind === 'message')
      expect(messages).toHaveLength(1)
      // The turn produced no answer, so its figures have no bubble to sit under.
      expect((messages[0] as { metrics?: unknown }).metrics).toBeUndefined()
    })

    it('adds nothing when the turn reported no usage', () => {
      const ref = makeComponent()
      ref.instance['events'].set([
        runningEvent('2026-01-01T00:00:00.000Z'),
        agentMessage('m-1', '2026-01-01T00:00:02.000Z'),
        {
          id: 'f-1',
          type: 'AgentFinishedEvent',
          caseId: 'c-1',
          namespaceId: 'ns-1',
          timestamp: '2026-01-01T00:00:03.000Z',
          metadata,
          agentId: 'agent-1',
          agentName: 'Agent',
        } as never,
      ])

      const message = ref.instance['timeline']().find((item) => item.kind === 'message')!
      expect((message as { metrics?: unknown }).metrics).toBeUndefined()
    })

    it('gives each turn its own figures instead of restating the last one', () => {
      const ref = makeComponent()
      ref.instance['events'].set([
        runningEvent('2026-01-01T00:00:00.000Z'),
        agentMessage('m-1', '2026-01-01T00:00:01.000Z'),
        finishedEvent('f-1', '2026-01-01T00:00:02.000Z', 0.1),
        runningEvent('2026-01-01T00:01:00.000Z'),
        agentMessage('m-2', '2026-01-01T00:01:01.000Z'),
        finishedEvent('f-2', '2026-01-01T00:01:02.000Z', 0.25),
      ])

      const messages = ref.instance['timeline']().filter((item) => item.kind === 'message') as Array<{
        event: { id: string }
        metrics?: { cost?: number; cumulativeCost?: number }
      }>
      expect(messages.map((m) => m.metrics?.cost)).toEqual([0.1, 0.25])
      expect(messages.map((m) => m.metrics?.cumulativeCost)).toEqual([0.1, 0.35])
    })
  })

  /**
   * Edit and re-run of a user message. Like the rest of this spec the template is not rendered: what the pencil
   * shows is decided by canEditMessage, which the template reads, and the rendering of the bar itself is covered by
   * message-actions.component.spec (copy alone, pencil, no fork) and message-editor.component.spec (labels, keys).
   */
  describe('edit and re-run of a user message', () => {
    const metadata = { id: '', created: '', modified: '', removed: false }
    const textMessage = (id: string, role: ActorRoleEnum, text: string, rerunOf?: string): CaseMessageEvent =>
      ({
        id,
        type: 'MessageEvent',
        caseId: 'c-1',
        namespaceId: 'ns-1',
        timestamp: '2026-01-01T10:00:00Z',
        metadata,
        actor: { id: role === ActorRoleEnum.USER ? 'u-1' : 'agent-1', role, displayName: id },
        content: [{ type: 'Text', content: text }],
        rerunOf,
      }) as unknown as CaseMessageEvent
    const user = (id: string, text = id, rerunOf?: string) => textMessage(id, ActorRoleEnum.USER, text, rerunOf)
    const agent = (id: string, text = id) => textMessage(id, ActorRoleEnum.AGENT, text)
    const toolRequest = (id: string): ToolRequestEvent => ({
      id,
      type: 'ToolRequestEvent',
      caseId: 'c-1',
      namespaceId: 'ns-1',
      timestamp: '2026-01-01T10:00:00Z',
      metadata,
      toolName: 'case-exchange__editFiles',
      toolRequestId: id,
      args: '{}',
    })

    /** The messages of the timeline, as [id, text]. */
    const shown = (ref: ComponentRef<CaseChatComponent>): Array<[string, string]> =>
      ref.instance['timeline']().flatMap((item) =>
        item.kind === 'message' ? [[item.event.id, ref.instance['messageText'](item)] as [string, string]] : []
      )
    const kinds = (ref: ComponentRef<CaseChatComponent>): string[] =>
      ref.instance['timeline']().map((item) => (item.kind === 'message' ? `message:${item.event.id}` : item.kind))

    /** A chat of the current user (u-1) with two turns, ready to re-run the first or the second message. */
    function makeChat(): ComponentRef<CaseChatComponent> {
      const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
      userState.currentUser.set({ id: 'u-1' } as User)
      showTechnical.set(false)
      const ref = makeComponent()
      ref.instance['events'].set([
        user('u1', 'first question'),
        toolRequest('t1'),
        agent('a1', 'first answer'),
        user('u2', 'second question'),
        agent('a2', 'second answer'),
      ])
      return ref
    }

    describe('who can edit what', () => {
      it('offers the pencil on a message of the current user, on an idle case', () => {
        const ref = makeChat()

        expect(ref.instance['canEditMessage'](user('u1'))).toBe(true)
      })

      it('never offers it on an agent message', () => {
        const ref = makeChat()

        expect(ref.instance['canEditMessage'](agent('a1'))).toBe(false)
      })

      it('hides it while the case runs', () => {
        const ref = makeChat()
        ref.instance['isRunning'].set(true)

        expect(ref.instance['canEditMessage'](user('u1'))).toBe(false)
      })

      it('hides it on a case that has ended', () => {
        const ref = makeChat()
        ref.instance['_sseStatus'].set('KILLED')

        expect(ref.instance['canEditMessage'](user('u1'))).toBe(false)
      })

      it('hides it on the message of someone else, and while the current user is not known', () => {
        const ref = makeChat()
        const bob = { ...user('u1'), actor: { id: 'u-2', role: ActorRoleEnum.USER, displayName: 'Bob' } }

        expect(ref.instance['canEditMessage'](bob)).toBe(false)

        const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
        userState.currentUser.set(null)
        expect(ref.instance['canEditMessage'](user('u1'))).toBe(false)
      })

      it('hides it on every other bubble while one is being edited, and offers it again once closed', () => {
        const ref = makeChat()

        ref.instance['startMessageEdit'](user('u1'))

        expect(ref.instance['isEditingMessage'](user('u1'))).toBe(true)
        expect(ref.instance['canEditMessage'](user('u2'))).toBe(false)
        ref.instance['startMessageEdit'](user('u2'))
        expect(ref.instance['isEditingMessage'](user('u2'))).toBe(false)

        ref.instance['cancelMessageEdit']()

        expect(ref.instance['isEditingMessage'](user('u1'))).toBe(false)
        expect(ref.instance['canEditMessage'](user('u2'))).toBe(true)
      })

      it('does not open the editor on a message that cannot be edited', () => {
        const ref = makeChat()
        ref.instance['isRunning'].set(true)

        ref.instance['startMessageEdit'](user('u1'))

        expect(ref.instance['isEditingMessage'](user('u1'))).toBe(false)
      })

      it('starts the editor from the text of the message', () => {
        const ref = makeChat()

        expect(ref.instance['editText'](user('u1', 'first question'))).toBe('first question')
      })
    })

    describe('the timeline follows the effective conversation', () => {
      it('shows the re-run message in place of the one it replaces, and not what the replaced run produced', () => {
        const ref = makeChat()
        ref.instance['events'].update((events) => [...events, user('u3', 'second question, edited', 'u2')])

        expect(shown(ref)).toEqual([
          ['u1', 'first question'],
          ['a1', 'first answer'],
          ['u3', 'second question, edited'],
        ])
      })

      it('keeps the whole log: nothing is removed from the events', () => {
        const ref = makeChat()
        ref.instance['events'].update((events) => [...events, user('u3', 'second question, edited', 'u2')])

        expect(ref.instance['events']().map((event) => event.id)).toEqual(['u1', 't1', 'a1', 'u2', 'a2', 'u3'])
      })

      it('follows a chain of re-runs', () => {
        const ref = makeChat()
        ref.instance['events'].update((events) => [
          ...events,
          user('u3', 'once', 'u2'),
          agent('a3'),
          user('u4', 'twice', 'u3'),
        ])

        expect(shown(ref).map(([id]) => id)).toEqual(['u1', 'a1', 'u4'])
      })
    })

    describe('sending a re-run', () => {
      it('posts the new text with the id of the message it replaces, and nothing else of the composer', async () => {
        const ref = makeChat()

        await ref.instance['rerunMessage'](user('u2'), '  second question, edited ')

        expect(http.post).toHaveBeenCalledTimes(1)
        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
          content: 'second question, edited',
          rerunOf: 'u2',
        })
      })

      it('sends the original text as it is when the user just reruns', async () => {
        const ref = makeChat()

        await ref.instance['rerunMessage'](user('u2'), ref.instance['editText'](user('u2', 'second question')))

        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
          content: 'second question',
          rerunOf: 'u2',
        })
      })

      it('sends nothing for an empty text', async () => {
        const ref = makeChat()

        await ref.instance['rerunMessage'](user('u2'), '  \n ')

        expect(http.post).not.toHaveBeenCalled()
        expect(ref.instance['pendingRerun']()).toBeNull()
      })

      it('sends nothing while the case runs', async () => {
        const ref = makeChat()
        ref.instance['isRunning'].set(true)

        await ref.instance['rerunMessage'](user('u2'), 'edited')

        expect(http.post).not.toHaveBeenCalled()
      })

      it('closes the editor and locks the case at once', () => {
        const ref = makeChat()
        http.post.mockReturnValueOnce(new Subject())
        ref.instance['startMessageEdit'](user('u2'))

        void ref.instance['rerunMessage'](user('u2'), 'edited')

        expect(ref.instance['isEditingMessage'](user('u2'))).toBe(false)
        expect(ref.instance['isRunning']()).toBe(true)
        expect(ref.instance['canSend']).toBe(false)
      })
    })

    describe('a message that carries files', () => {
      const attachedLine = '[Files attached to the case exchange: pasted.png]'
      const referencedLine = '[Files referenced: namespace:docs/readme.md]'
      const withFiles = (id = 'u2', text = 'look at this', ...lines: string[]) =>
        // As the composer writes it: the text, a blank line, then the lines of the block joined by a newline.
        user(id, lines.length > 0 ? `${text}\n\n${lines.join('\n')}` : text)
      const timelineMessage = (ref: ComponentRef<CaseChatComponent>, id: string) => {
        const item = ref.instance['timeline']().find(
          (candidate) => candidate.kind === 'message' && candidate.event.id === id
        )
        if (item?.kind !== 'message') throw new Error(`no message ${id}`)
        return item
      }

      /** A chat of the current user, whose last message carries files. */
      function makeChatWithFiles(...lines: string[]): ComponentRef<CaseChatComponent> {
        const ref = makeChat()
        ref.instance['events'].set([
          user('u1', 'first question'),
          agent('a1', 'first answer'),
          withFiles('u2', 'look at this', ...lines),
        ])
        return ref
      }

      it('carries the files of its lines on the timeline, and shows and copies the text alone', () => {
        const ref = makeChatWithFiles(attachedLine, referencedLine)
        const item = timelineMessage(ref, 'u2')

        expect(item.files.map((file) => `${file.kind}:${file.scope}:${file.path}`)).toEqual([
          `attached:${ExchangeFileEntryScopeEnum.CASE}:pasted.png`,
          `referenced:${ExchangeFileEntryScopeEnum.NAMESPACE}:docs/readme.md`,
        ])
        // What the copy button gets, and what the bubble shows.
        expect(ref.instance['messageText'](item)).toBe('look at this')
      })

      it('carries no file for a message without lines, nor for an agent message that has such a line', () => {
        const ref = makeChat()
        ref.instance['events'].set([user('u1', 'plain'), agent('a1', `quoting\n\n${attachedLine}`)])

        expect(timelineMessage(ref, 'u1').files).toEqual([])
        // An agent message is left as it is: its text, line included.
        expect(timelineMessage(ref, 'a1').files).toEqual([])
        expect(ref.instance['messageText'](timelineMessage(ref, 'a1'))).toBe(`quoting\n\n${attachedLine}`)
      })

      it('leaves a line in the middle of the text where it is', () => {
        const ref = makeChat()
        const text = `before\n\n${attachedLine}\n\nafter`
        ref.instance['events'].set([user('u1', text)])

        const item = timelineMessage(ref, 'u1')
        expect(item.files).toEqual([])
        expect(ref.instance['messageText'](item)).toBe(text)
      })

      it('renders the markdown of the text alone: the cache holds no line', () => {
        const original = globalThis.EventSource
        const source = Object.assign(new EventTarget(), { close: jest.fn() })
        globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
        const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
        const ref = makeChat()
        try {
          ref.instance['events'].set([])
          ref.instance['connectSse']()
          source.dispatchEvent(
            new MessageEvent('MessageEvent', {
              data: JSON.stringify(withFiles('u2', 'look at **this**', attachedLine, referencedLine)),
            })
          )

          const html = String(ref.instance['messageHtmlCache'].get('u2'))
          expect(html).toContain('<strong>this</strong>')
          expect(html).not.toContain('Files attached')
          expect(html).not.toContain('Files referenced')
          expect(String(timelineMessage(ref, 'u2').html)).toBe(html)
          expect(timelineMessage(ref, 'u2').files).toHaveLength(2)
        } finally {
          ref.destroy()
          globalThis.EventSource = original
          log.mockRestore()
        }
      })

      it('starts the editor from the text alone', () => {
        const ref = makeChatWithFiles(attachedLine, referencedLine)

        expect(ref.instance['editText'](withFiles('u2', 'look at this', attachedLine, referencedLine))).toBe(
          'look at this'
        )
      })

      it('puts the lines back after the edited text, as they were sent, with the id of the message it replaces', async () => {
        const ref = makeChatWithFiles(attachedLine)

        await ref.instance['rerunMessage'](withFiles('u2', 'look at this', attachedLine), '  edited ')

        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
          content: 'edited\n\n[Files attached to the case exchange: pasted.png]',
          rerunOf: 'u2',
        })
      })

      it('puts back every line of the block, in order', async () => {
        const ref = makeChatWithFiles(attachedLine, referencedLine)

        await ref.instance['rerunMessage'](withFiles('u2', 'look at this', attachedLine, referencedLine), 'edited')

        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
          content: `edited\n\n${attachedLine}\n${referencedLine}`,
          rerunOf: 'u2',
        })
      })

      it('sends the original content as it was on a plain Rerun', async () => {
        const ref = makeChatWithFiles(attachedLine, referencedLine)
        const message = withFiles('u2', 'look at this', attachedLine, referencedLine)

        await ref.instance['rerunMessage'](message, ref.instance['editText'](message))

        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
          content: `look at this\n\n${attachedLine}\n${referencedLine}`,
          rerunOf: 'u2',
        })
      })

      it('can run a message of files only again: the content is the lines alone', async () => {
        const ref = makeChat()
        const filesOnly = user('u2', attachedLine)
        ref.instance['events'].set([user('u1', 'first question'), agent('a1', 'first answer'), filesOnly])

        expect(ref.instance['editText'](filesOnly)).toBe('')
        await ref.instance['rerunMessage'](filesOnly, '')

        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', { content: attachedLine, rerunOf: 'u2' })
      })

      it('can give text to a message of files only', async () => {
        const ref = makeChat()
        const filesOnly = user('u2', attachedLine)
        ref.instance['events'].set([user('u1', 'first question'), filesOnly])

        await ref.instance['rerunMessage'](filesOnly, 'now with words')

        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
          content: `now with words\n\n${attachedLine}`,
          rerunOf: 'u2',
        })
      })

      it('still sends nothing for a message with neither text nor file', async () => {
        const ref = makeChat()

        await ref.instance['rerunMessage'](user('u2', 'second question'), ' ')

        expect(http.post).not.toHaveBeenCalled()
      })

      it('shows the new text and the chips while the re-run is pending, never the raw line', async () => {
        const ref = makeChatWithFiles(attachedLine)
        http.post.mockReturnValueOnce(new Subject())

        void ref.instance['rerunMessage'](withFiles('u2', 'look at this', attachedLine), 'edited **text**')

        const bubble = timelineMessage(ref, 'u2')
        expect(bubble.pending).toBe(true)
        expect(ref.instance['messageText'](bubble)).toBe('edited **text**')
        expect(String(bubble.html)).toContain('<strong>text</strong>')
        expect(String(bubble.html)).not.toContain('Files attached')
        expect(bubble.files).toEqual([
          { name: 'pasted.png', path: 'pasted.png', scope: ExchangeFileEntryScopeEnum.CASE, kind: 'attached' },
        ])
      })

      it('shows the chips of a message of files only while its re-run is pending', () => {
        const ref = makeChat()
        const filesOnly = user('u2', attachedLine)
        ref.instance['events'].set([user('u1', 'first question'), filesOnly])
        http.post.mockReturnValueOnce(new Subject())

        void ref.instance['rerunMessage'](filesOnly, '')

        const bubble = timelineMessage(ref, 'u2')
        expect(bubble.pending).toBe(true)
        expect(ref.instance['messageText'](bubble)).toBe('')
        expect(bubble.files).toHaveLength(1)
      })
    })

    describe('reload: a re-run of the message as it is', () => {
      const attachedLine = '[Files attached to the case exchange: pasted.png]'
      const referencedLine = '[Files referenced: namespace:docs/readme.md]'

      /** What the editor does on Rerun without a change: the text the editor starts from, sent through rerunMessage. */
      const editorRerun = (ref: ComponentRef<CaseChatComponent>, message: CaseMessageEvent) =>
        ref.instance['rerunMessage'](message, ref.instance['editText'](message))

      it('posts exactly what Edit then Rerun without a change posts', async () => {
        const viaEditor = makeChat()
        await editorRerun(viaEditor, user('u2', 'second question'))
        const editorRequest = http.post.mock.calls[0]!
        http.post.mockClear()
        const viaReload = makeChat()

        await viaReload.instance['reloadMessage'](user('u2', 'second question'))

        expect(http.post).toHaveBeenCalledTimes(1)
        expect(http.post.mock.calls[0]).toEqual(editorRequest)
        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
          content: 'second question',
          rerunOf: 'u2',
        })
      })

      it('puts the lines of the files back after the text, as they were sent', async () => {
        const ref = makeChat()
        const message = user('u2', `look at this\n\n${attachedLine}\n${referencedLine}`)
        ref.instance['events'].set([user('u1', 'first question'), agent('a1', 'first answer'), message])

        await ref.instance['reloadMessage'](message)

        expect(http.post).toHaveBeenCalledTimes(1)
        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
          content: `look at this\n\n${attachedLine}\n${referencedLine}`,
          rerunOf: 'u2',
        })
      })

      it('posts the same content as the editor for a message with files', async () => {
        const message = user('u2', `look at this\n\n${attachedLine}`)
        const viaEditor = makeChat()
        await editorRerun(viaEditor, message)
        const editorBody = http.post.mock.calls[0]![1]
        http.post.mockClear()
        const viaReload = makeChat()

        await viaReload.instance['reloadMessage'](message)

        expect(http.post.mock.calls[0]![1]).toEqual(editorBody)
      })

      it('can run a message of files only again: the content is the lines alone', async () => {
        const ref = makeChat()
        const filesOnly = user('u2', attachedLine)
        ref.instance['events'].set([user('u1', 'first question'), filesOnly])

        await ref.instance['reloadMessage'](filesOnly)

        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', { content: attachedLine, rerunOf: 'u2' })
      })

      it('posts nothing while the case runs', async () => {
        const ref = makeChat()
        ref.instance['isRunning'].set(true)

        await ref.instance['reloadMessage'](user('u2', 'second question'))

        expect(http.post).not.toHaveBeenCalled()
        expect(ref.instance['pendingRerun']()).toBeNull()
      })

      it('posts nothing on a message of someone else', async () => {
        const ref = makeChat()
        const bob = {
          ...user('u2', 'second question'),
          actor: { id: 'u-2', role: ActorRoleEnum.USER, displayName: 'Bob' },
        }

        await ref.instance['reloadMessage'](bob)

        expect(http.post).not.toHaveBeenCalled()
        expect(ref.instance['pendingRerun']()).toBeNull()
      })

      it('posts nothing on an agent message', async () => {
        const ref = makeChat()

        await ref.instance['reloadMessage'](agent('a1', 'first answer'))

        expect(http.post).not.toHaveBeenCalled()
      })

      it('posts nothing on a case that has ended', async () => {
        const ref = makeChat()
        ref.instance['_sseStatus'].set('KILLED')

        await ref.instance['reloadMessage'](user('u2', 'second question'))

        expect(http.post).not.toHaveBeenCalled()
      })

      it('posts nothing while a bubble is being edited', async () => {
        const ref = makeChat()
        ref.instance['startMessageEdit'](user('u1', 'first question'))

        await ref.instance['reloadMessage'](user('u2', 'second question'))

        expect(http.post).not.toHaveBeenCalled()
        expect(ref.instance['isEditingMessage'](user('u1'))).toBe(true)
      })

      it('posts nothing a second time while the first reload is pending', () => {
        const ref = makeChat()
        http.post.mockReturnValueOnce(new Subject())

        void ref.instance['reloadMessage'](user('u2', 'second question'))
        void ref.instance['reloadMessage'](user('u2', 'second question'))
        void ref.instance['reloadMessage'](user('u1', 'first question'))

        expect(http.post).toHaveBeenCalledTimes(1)
      })

      it('shows the same pending state as the editor: same bubble, what followed hidden, case locked, log untouched', () => {
        const ref = makeChat()
        http.post.mockReturnValueOnce(new Subject())
        const eventsBefore = ref.instance['events']()

        void ref.instance['reloadMessage'](user('u1', 'first question'))

        expect(ref.instance['pendingRerun']()).toEqual({ targetId: 'u1', text: 'first question' })
        expect(shown(ref)).toEqual([['u1', 'first question']])
        const bubble = ref.instance['timeline']().find((item) => item.kind === 'message')
        expect(bubble?.kind === 'message' && bubble.pending).toBe(true)
        expect(ref.instance['isRunning']()).toBe(true)
        expect(ref.instance['canEditMessage'](user('u1'))).toBe(false)
        expect(ref.instance['events']()).toBe(eventsBefore)
      })

      it('keeps the files as chips while pending, never the raw line', () => {
        const ref = makeChat()
        const message = user('u2', `look at this\n\n${attachedLine}`)
        ref.instance['events'].set([user('u1', 'first question'), message])
        http.post.mockReturnValueOnce(new Subject())

        void ref.instance['reloadMessage'](message)

        const bubble = ref.instance['timeline']().find((item) => item.kind === 'message' && item.event.id === 'u2')
        expect(bubble?.kind === 'message' && bubble.pending).toBe(true)
        expect(bubble?.kind === 'message' && ref.instance['messageText'](bubble)).toBe('look at this')
        expect(bubble?.kind === 'message' && bubble.files).toHaveLength(1)
        expect(bubble?.kind === 'message' && String(bubble.html)).not.toContain('Files attached')
      })

      it('puts the display back and says why when the server refuses, like the editor', async () => {
        const consoleError = jest.spyOn(console, 'error').mockImplementation(() => undefined)
        try {
          const ref = makeChat()
          const before = shown(ref)
          http.post.mockReturnValueOnce(throwError(() => new HttpErrorResponse({ status: 409 })))

          await ref.instance['reloadMessage'](user('u1', 'first question'))

          expect(ref.instance['pendingRerun']()).toBeNull()
          expect(shown(ref)).toEqual(before)
          expect(ref.instance['isRunning']()).toBe(false)
          expect(ref.instance['rerunErrorOf'](user('u1'))).toContain('run is in progress')
          expect(ref.instance['rerunErrorOf'](user('u2'))).toBeNull()
          // And the reload is offered again.
          expect(ref.instance['canEditMessage'](user('u1'))).toBe(true)
        } finally {
          consoleError.mockRestore()
        }
      })

      it('says it too for a failure that is not an answer of the server', async () => {
        const consoleError = jest.spyOn(console, 'error').mockImplementation(() => undefined)
        try {
          const ref = makeChat()
          http.post.mockReturnValueOnce(throwError(() => new Error('network down')))

          await ref.instance['reloadMessage'](user('u1', 'first question'))

          expect(ref.instance['pendingRerun']()).toBeNull()
          expect(ref.instance['rerunErrorOf'](user('u1'))).toContain('could not be sent')
        } finally {
          consoleError.mockRestore()
        }
      })

      it('forgets a previous error when it is sent again', async () => {
        const consoleError = jest.spyOn(console, 'error').mockImplementation(() => undefined)
        try {
          const ref = makeChat()
          http.post.mockReturnValueOnce(throwError(() => new HttpErrorResponse({ status: 400 })))
          await ref.instance['reloadMessage'](user('u1', 'first question'))
          expect(ref.instance['rerunErrorOf'](user('u1'))).not.toBeNull()
          http.post.mockReturnValueOnce(new Subject())

          void ref.instance['reloadMessage'](user('u1', 'first question'))

          expect(ref.instance['rerunErrorOf'](user('u1'))).toBeNull()
        } finally {
          consoleError.mockRestore()
        }
      })
    })

    describe('while the re-run is pending', () => {
      it('keeps the bubble, with the new text, and hides what followed it, without touching the log', () => {
        const ref = makeChat()
        http.post.mockReturnValueOnce(new Subject())
        const eventsBefore = ref.instance['events']()

        void ref.instance['rerunMessage'](user('u1'), 'first question, edited')

        // The bubble is still there, with the new text and the pending look; what came after it is gone.
        expect(shown(ref)).toEqual([['u1', 'first question, edited']])
        const bubble = ref.instance['timeline']().find((item) => item.kind === 'message')
        expect(bubble?.kind === 'message' && bubble.pending).toBe(true)
        expect(kinds(ref)).toEqual(['message:u1'])
        // And nothing was cleared or rebuilt: no blink.
        expect(ref.instance['events']()).toBe(eventsBefore)
      })

      it('keeps what came before the message', () => {
        const ref = makeChat()
        http.post.mockReturnValueOnce(new Subject())

        void ref.instance['rerunMessage'](user('u2'), 'second question, edited')

        expect(shown(ref)).toEqual([
          ['u1', 'first question'],
          ['a1', 'first answer'],
          ['u2', 'second question, edited'],
        ])
        const pending = ref.instance['timeline']().filter((item) => item.kind === 'message' && item.pending)
        expect(pending).toHaveLength(1)
      })

      it('renders the new text through the markdown path', () => {
        const ref = makeChat()
        http.post.mockReturnValueOnce(new Subject())

        void ref.instance['rerunMessage'](user('u2'), 'second **question**')

        const bubble = ref.instance['timeline']().find((item) => item.kind === 'message' && item.pending)
        expect(bubble?.kind === 'message' && String(bubble.html)).toContain('<strong>question</strong>')
      })

      it('offers no pencil on any bubble', () => {
        const ref = makeChat()
        http.post.mockReturnValueOnce(new Subject())

        void ref.instance['rerunMessage'](user('u2'), 'edited')

        expect(ref.instance['canEditMessage'](user('u1'))).toBe(false)
      })

      it('is lifted by the re-run message of the server, which then takes the place of the bubble', () => {
        const original = globalThis.EventSource
        const source = Object.assign(new EventTarget(), { close: jest.fn() })
        globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
        const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
        const ref = makeChat()
        try {
          ref.instance['connectSse']()
          http.post.mockReturnValueOnce(new Subject())
          void ref.instance['rerunMessage'](user('u2'), 'second question, edited')
          expect(ref.instance['pendingRerun']()).not.toBeNull()

          // What the server records: the new message, which re-runs u2.
          const rerun = user('u3', 'second question, edited', 'u2')
          source.dispatchEvent(new MessageEvent('MessageEvent', { data: JSON.stringify(rerun) }))

          expect(ref.instance['pendingRerun']()).toBeNull()
          expect(shown(ref)).toEqual([
            ['u1', 'first question'],
            ['a1', 'first answer'],
            ['u3', 'second question, edited'],
          ])
          const pending = ref.instance['timeline']().filter((item) => item.kind === 'message' && item.pending)
          expect(pending).toHaveLength(0)
          // The log only grew.
          expect(ref.instance['events']().map((event) => event.id)).toEqual(['u1', 't1', 'a1', 'u2', 'a2', 'u3'])
        } finally {
          ref.destroy()
          globalThis.EventSource = original
          log.mockRestore()
        }
      })

      it('is not lifted by an unrelated message', () => {
        const original = globalThis.EventSource
        const source = Object.assign(new EventTarget(), { close: jest.fn() })
        globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
        const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
        const ref = makeChat()
        try {
          ref.instance['connectSse']()
          http.post.mockReturnValueOnce(new Subject())
          void ref.instance['rerunMessage'](user('u2'), 'edited')

          source.dispatchEvent(new MessageEvent('MessageEvent', { data: JSON.stringify(agent('a9')) }))

          expect(ref.instance['pendingRerun']()).not.toBeNull()
        } finally {
          ref.destroy()
          globalThis.EventSource = original
          log.mockRestore()
        }
      })
    })

    describe('when the server refuses', () => {
      let consoleError: jest.SpyInstance

      beforeEach(() => {
        consoleError = jest.spyOn(console, 'error').mockImplementation(() => undefined)
      })

      afterEach(() => consoleError.mockRestore())

      it('puts the display back, with what followed the message, and says why', async () => {
        const ref = makeChat()
        const before = shown(ref)
        http.post.mockReturnValueOnce(throwError(() => new HttpErrorResponse({ status: 409 })))

        await ref.instance['rerunMessage'](user('u1'), 'first question, edited')

        expect(ref.instance['pendingRerun']()).toBeNull()
        expect(shown(ref)).toEqual(before)
        expect(ref.instance['rerunErrorOf'](user('u1'))).toContain('run is in progress')
        expect(ref.instance['rerunErrorOf'](user('u2'))).toBeNull()
      })

      it('unlocks the composer again', async () => {
        const ref = makeChat()
        http.post.mockReturnValueOnce(throwError(() => new HttpErrorResponse({ status: 403 })))

        await ref.instance['rerunMessage'](user('u1'), 'edited')

        expect(ref.instance['isRunning']()).toBe(false)
        expect(ref.instance['rerunErrorOf'](user('u1'))).toContain('author')
      })

      it('keeps the case running when the log says that it runs', async () => {
        const ref = makeChat()
        ref.instance['events'].update((events) => [
          ...events,
          { ...toolRequest('x'), type: 'AgentRunningEvent' } as never,
        ])
        http.post.mockReturnValueOnce(throwError(() => new HttpErrorResponse({ status: 409 })))

        await ref.instance['rerunMessage'](user('u2'), 'edited')

        expect(ref.instance['isRunning']()).toBe(true)
      })

      it('says it too for a failure that is not an answer of the server', async () => {
        const ref = makeChat()
        http.post.mockReturnValueOnce(throwError(() => new Error('network down')))

        await ref.instance['rerunMessage'](user('u1'), 'edited')

        expect(ref.instance['rerunErrorOf'](user('u1'))).toContain('could not be sent')
      })

      it('forgets the error when the message is edited again', async () => {
        const ref = makeChat()
        http.post.mockReturnValueOnce(throwError(() => new HttpErrorResponse({ status: 400 })))
        await ref.instance['rerunMessage'](user('u1'), 'edited')

        ref.instance['startMessageEdit'](user('u1'))

        expect(ref.instance['rerunErrorOf'](user('u1'))).toBeNull()
      })
    })

    it('forgets the editor, the pending re-run and the error on a case switch', () => {
      const original = globalThis.EventSource
      globalThis.EventSource = jest.fn(() =>
        Object.assign(new EventTarget(), { close: jest.fn() })
      ) as unknown as typeof EventSource
      const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
      const ref = makeChat()
      try {
        http.post.mockReturnValueOnce(new Subject())
        void ref.instance['rerunMessage'](user('u2'), 'edited')
        ref.instance['rerunError'].set({ eventId: 'u1', message: 'nope' })

        ref.instance['reinitialise']()

        expect(ref.instance['pendingRerun']()).toBeNull()
        expect(ref.instance['rerunError']()).toBeNull()
        expect(ref.instance['activeEditId']()).toBeNull()
      } finally {
        ref.destroy()
        globalThis.EventSource = original
        log.mockRestore()
      }
    })
  })

  /**
   * Voice messages. The template is not rendered here (like the rest of this spec): the composer wiring is
   * exercised through the real component-scoped VoiceRecorderService on a fake media port, and the timeline
   * through the events the component ingests.
   */
  describe('voice messages', () => {
    const metadata = { id: '', created: '', modified: '', removed: false }
    const track = { stop: jest.fn() }
    let voiceApi: { postVoiceMessage: jest.Mock; capabilityVoiceMessage: jest.Mock }
    const flush = async () => {
      for (let i = 0; i < 20; i++) await Promise.resolve()
    }

    beforeEach(() => {
      track.stop.mockClear()
      voiceApi = {
        postVoiceMessage: jest.fn().mockReturnValue(of({ transcript: 'hello', path: 'voice-messages/v.webm' })),
        capabilityVoiceMessage: jest.fn().mockReturnValue(of({ available: true })),
      }
      // The recorder posts its form with HttpClient: the voice endpoint is routed to [voiceApi.postVoiceMessage],
      // called with the case id of the URL and the form; every other post keeps the default of the spec.
      const defaultPost = http.post.getMockImplementation()!
      http.post.mockImplementation((url: string, body: unknown) => {
        const caseId = /\/api\/cases\/([^/]+)\/voice-messages$/.exec(url)?.[1]
        return caseId ? voiceApi.postVoiceMessage(caseId, body) : defaultPost(url, body)
      })
      const media = {
        isTypeSupported: () => true,
        getUserMedia: () => Promise.resolve({ getTracks: () => [track] } as unknown as MediaStream),
        createRecorder: () => {
          const r = {
            state: 'inactive',
            ondataavailable: null as ((event: { data: Blob }) => void) | null,
            onstop: null as (() => void) | null,
            onerror: null as (() => void) | null,
            start: jest.fn(() => {
              r.state = 'recording'
            }),
            stop: jest.fn(() => {
              r.state = 'inactive'
              r.ondataavailable?.({ data: new Blob(['audio']) })
              r.onstop?.()
            }),
          }
          return r as unknown as MediaRecorder
        },
      }
      TestBed.configureTestingModule({
        providers: [
          { provide: VOICE_MEDIA_PORT, useValue: media },
          { provide: VoiceMessageControllerService, useValue: voiceApi },
        ],
      })
    })

    describe('mic availability', () => {
      it('is hidden until the capability endpoint says available: true', () => {
        const capability = TestBed.inject(VoiceCapabilityStateService)
        expect(capability.available()).toBe(false)

        capability.load()

        expect(capability.available()).toBe(true)
      })

      it('stays hidden when the capability is off or the call fails', () => {
        voiceApi.capabilityVoiceMessage.mockReturnValue(of({ available: false }))
        const capability = TestBed.inject(VoiceCapabilityStateService)
        capability.load()
        expect(capability.available()).toBe(false)
      })

      it('asks for the capability when the chat opens', () => {
        const original = globalThis.EventSource
        globalThis.EventSource = jest.fn(() =>
          Object.assign(new EventTarget(), { close: jest.fn() })
        ) as unknown as typeof EventSource
        const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
        const ref = makeComponent()
        try {
          ref.instance.ngOnInit()
          expect(voiceApi.capabilityVoiceMessage).toHaveBeenCalledTimes(1)
        } finally {
          ref.destroy()
          globalThis.EventSource = original
          log.mockRestore()
        }
      })
    })

    describe('canRecord', () => {
      it('is true on an idle, open case', () => {
        expect(makeComponent().instance['canRecord']).toBe(true)
      })

      it('is true in team chat too: voice is usable while the case is shared', () => {
        const ref = makeComponent()
        shareCase(ref)

        expect(ref.instance['teamChat']()).toBe(true)
        expect(ref.instance['canRecord']).toBe(true)
      })

      it('is false while the agent is running', () => {
        const ref = makeComponent()
        ref.instance['isRunning'].set(true)
        expect(ref.instance['canRecord']).toBe(false)
      })

      it('is false on a terminal case', () => {
        const ref = makeComponent()
        ref.instance['_sseStatus'].set('KILLED')
        expect(ref.instance['canRecord']).toBe(false)
      })

      it('is false while attachments upload or a submit is in flight', () => {
        const ref = makeComponent()
        attachments(ref).isUploading.set(true)
        expect(ref.instance['canRecord']).toBe(false)
        attachments(ref).isUploading.set(false)
        ref.instance['submitting'] = true
        expect(ref.instance['canRecord']).toBe(false)
      })

      it('is false while recording, and a recording also blocks send and file staging', async () => {
        const ref = makeComponent()
        ref.instance['inputValue'].set('typed text')
        expect(ref.instance['canSend']).toBe(true)

        ref.instance['startRecording']()
        await flush()

        expect(ref.instance['canRecord']).toBe(false)
        expect(ref.instance['canSend']).toBe(false)
        expect(ref.instance['canStageFiles']()).toBe(false)
      })
    })

    describe('recording a voice message', () => {
      it('posts the recording to the current case and marks the case running, like a normal send', async () => {
        const ref = makeComponent()
        ref.instance['startRecording']()
        await flush()
        expect(ref.instance['voice'].state()).toBe('recording')
        expect(ref.instance['isRunning']()).toBe(false)

        ref.instance['sendRecording']()
        await flush()

        expect(voiceApi.postVoiceMessage).toHaveBeenCalledTimes(1)
        expect(voiceApi.postVoiceMessage.mock.calls[0]![0]).toBe('c-1')
        expect(ref.instance['isRunning']()).toBe(true)
        expect(ref.instance['voice'].state()).toBe('idle')
        expect(track.stop).toHaveBeenCalled()
      })

      it('shows the case as running while the recording is uploaded and transcribed', async () => {
        const ref = makeComponent()
        ref.instance['streamingText'].set('stale')
        ref.instance['startRecording']()
        await flush()

        let runningDuringPost = false
        voiceApi.postVoiceMessage.mockImplementation(() => {
          runningDuringPost = ref.instance['isRunning']()
          return of({ transcript: 't', path: 'p' })
        })
        ref.instance['sendRecording']()
        await flush()

        expect(runningDuringPost).toBe(true)
        expect(ref.instance['streamingText']()).toBe('')
      })

      it('puts the case back to idle and shows the error when the post fails, the composer otherwise untouched', async () => {
        voiceApi.postVoiceMessage.mockReturnValue(throwError(() => ({ status: 422 })))
        const ref = makeComponent()
        ref.instance['inputValue'].set('draft')
        ref.instance['startRecording']()
        await flush()

        ref.instance['sendRecording']()
        await flush()

        expect(ref.instance['isRunning']()).toBe(false)
        expect(ref.instance['voice'].error()).toBe(VOICE_ERRORS.noSpeech)
        expect(ref.instance['inputValue']()).toBe('draft')
        expect(track.stop).toHaveBeenCalled()
      })

      it('cancelling discards the recording and does not post', async () => {
        const ref = makeComponent()
        ref.instance['startRecording']()
        await flush()

        ref.instance['cancelRecording']()

        expect(voiceApi.postVoiceMessage).not.toHaveBeenCalled()
        expect(track.stop).toHaveBeenCalled()
        expect(ref.instance['voice'].state()).toBe('idle')
        expect(ref.instance['isRunning']()).toBe(false)
      })

      it('does not start while the composer is not usable', async () => {
        const ref = makeComponent()
        ref.instance['isRunning'].set(true)
        ref.instance['startRecording']()
        await flush()
        expect(ref.instance['voice'].state()).toBe('idle')
      })
    })

    describe('releasing the microphone', () => {
      it('on a case switch (reinitialise)', async () => {
        const original = globalThis.EventSource
        globalThis.EventSource = jest.fn(() =>
          Object.assign(new EventTarget(), { close: jest.fn() })
        ) as unknown as typeof EventSource
        const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
        const ref = makeComponent()
        try {
          ref.instance['startRecording']()
          await flush()
          expect(track.stop).not.toHaveBeenCalled()

          ref.instance['reinitialise']()

          expect(track.stop).toHaveBeenCalled()
          expect(ref.instance['voice'].state()).toBe('idle')
        } finally {
          ref.destroy()
          globalThis.EventSource = original
          log.mockRestore()
        }
      })

      it('when the component is destroyed', async () => {
        const ref = makeComponent()
        ref.instance['startRecording']()
        await flush()

        ref.destroy()

        expect(track.stop).toHaveBeenCalled()
      })
    })

    describe('voice message in the timeline', () => {
      const audio = { type: 'Audio', path: 'voice-messages/v.webm', mimeType: 'audio/webm', durationMs: 4_000 }
      const userMessage = (id: string, content: unknown[]): CaseMessageEvent =>
        ({
          id,
          type: 'MessageEvent',
          caseId: 'c-1',
          namespaceId: 'ns-1',
          timestamp: '2026-01-01T10:00:00Z',
          metadata,
          actor: { id: 'u-1', role: ActorRoleEnum.USER, displayName: 'You' },
          content,
        }) as unknown as CaseMessageEvent

      it('finds the Audio part of a voice message, and none on a text message', () => {
        const ref = makeComponent()
        const voice = userMessage('m-1', [audio, { type: 'Text', content: 'hello there' }])
        const plain = userMessage('m-2', [{ type: 'Text', content: 'just text' }])

        expect(ref.instance['audioOf'](voice)).toEqual(audio)
        expect(ref.instance['audioOf'](plain)).toBeUndefined()
      })

      it('keeps the Audio part out of the text: the transcript is what is shown and copied', () => {
        const ref = makeComponent()
        const voice = userMessage('m-1', [audio, { type: 'Text', content: 'hello there' }])

        expect(ref.instance['extractText'](voice)).toBe('hello there')
        ref.instance['events'].set([voice])
        const item = ref.instance['timeline']()[0]!
        expect(item.kind).toBe('message')
        expect(item.kind === 'message' && ref.instance['messageText'](item)).toBe('hello there')
      })

      it('renders the transcript of a voice message through the usual markdown path', () => {
        const original = globalThis.EventSource
        const source = Object.assign(new EventTarget(), { close: jest.fn() })
        globalThis.EventSource = jest.fn(() => source) as unknown as typeof EventSource
        const log = jest.spyOn(console, 'log').mockImplementation(() => undefined)
        const ref = makeComponent()
        try {
          ref.instance['connectSse']()
          const voice = userMessage('m-1', [audio, { type: 'Text', content: 'hello **there**' }])
          source.dispatchEvent(new MessageEvent('MessageEvent', { data: JSON.stringify(voice) }))

          expect(ref.instance['messageHtmlCache'].has('m-1')).toBe(true)
          const item = ref.instance['timeline']()[0]!
          expect(item.kind === 'message' && ref.instance['audioOf'](item.event)).toEqual(audio)
        } finally {
          ref.destroy()
          globalThis.EventSource = original
          log.mockRestore()
        }
      })

      it('leaves a plain text message unchanged', () => {
        const ref = makeComponent()
        const plain = userMessage('m-2', [{ type: 'Text', content: 'just text' }])
        ref.instance['events'].set([plain])

        const item = ref.instance['timeline']()[0]!
        expect(item.kind === 'message' && ref.instance['audioOf'](item.event)).toBeFalsy()
        expect(item.kind === 'message' && ref.instance['messageText'](item)).toBe('just text')
      })
    })

    describe('keys and action bar while recording', () => {
      const keydown = (init: KeyboardEventInit = {}) => new KeyboardEvent('keydown', { cancelable: true, ...init })
      const shouldSend = () => TestBed.inject(USER_PREFERENCES_PORT).shouldSend as jest.Mock

      async function recording(): Promise<ComponentRef<CaseChatComponent>> {
        const ref = makeComponent()
        ref.instance['startRecording']()
        await flush()
        expect(ref.instance['voice'].state()).toBe('recording')
        return ref
      }

      it('the send button of the action bar sends the recording, not the typed text', async () => {
        const ref = await recording()
        const submit = jest.spyOn(ref.instance as never, 'submit')

        expect(ref.instance['canSendNow']).toBe(true)
        ref.instance['onSendClick']()
        await flush()

        expect(voiceApi.postVoiceMessage).toHaveBeenCalledTimes(1)
        expect(submit).not.toHaveBeenCalled()
        expect(http.post).not.toHaveBeenCalledWith('/api/cases/c-1/messages', expect.anything())
      })

      it('the cancel button of the action bar discards the recording', async () => {
        const ref = await recording()

        ref.instance['cancelRecording']()

        expect(voiceApi.postVoiceMessage).not.toHaveBeenCalled()
        expect(track.stop).toHaveBeenCalled()
        expect(ref.instance['voice'].state()).toBe('idle')
      })

      it('without a recording the send button sends the typed message, and only when there is one', async () => {
        const ref = makeComponent()
        expect(ref.instance['canSendNow']).toBe(false)

        ref.instance['inputValue'].set('typed')
        expect(ref.instance['canSendNow']).toBe(true)
        ref.instance['onSendClick']()
        await flush()

        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', { content: 'typed', userId: 'default-user' })
        expect(voiceApi.postVoiceMessage).not.toHaveBeenCalled()
      })

      it('Enter sends the recording when the preference says the key sends', async () => {
        shouldSend().mockReturnValue(true)
        const ref = await recording()
        const event = keydown({ key: 'Enter' })

        ref.instance['onRecordingKeydown'](event)
        await flush()

        expect(shouldSend()).toHaveBeenCalledWith(event)
        expect(event.defaultPrevented).toBe(true)
        expect(voiceApi.postVoiceMessage).toHaveBeenCalledTimes(1)
      })

      it('Enter does not send the recording when the preference says it is a new line (needs Ctrl/Cmd)', async () => {
        shouldSend().mockReturnValue(false)
        const ref = await recording()
        const event = keydown({ key: 'Enter' })

        ref.instance['onRecordingKeydown'](event)
        await flush()

        expect(event.defaultPrevented).toBe(false)
        expect(voiceApi.postVoiceMessage).not.toHaveBeenCalled()
        expect(ref.instance['voice'].state()).toBe('recording')
      })

      it('Escape discards the recording', async () => {
        const ref = await recording()
        const event = keydown({ key: 'Escape' })

        ref.instance['onRecordingKeydown'](event)

        expect(event.defaultPrevented).toBe(true)
        expect(voiceApi.postVoiceMessage).not.toHaveBeenCalled()
        expect(track.stop).toHaveBeenCalled()
        expect(ref.instance['voice'].state()).toBe('idle')
      })

      it('a second Enter while the recording is being sent does nothing', async () => {
        shouldSend().mockReturnValue(true)
        let respond!: (v: unknown) => void
        voiceApi.postVoiceMessage.mockReturnValue(
          new Observable((subscriber) => {
            respond = (v) => {
              subscriber.next(v)
              subscriber.complete()
            }
          })
        )
        const ref = await recording()

        ref.instance['onRecordingKeydown'](keydown({ key: 'Enter' }))
        await flush()
        expect(ref.instance['voice'].state()).toBe('sending')
        ref.instance['onRecordingKeydown'](keydown({ key: 'Enter' }))
        ref.instance['onRecordingKeydown'](keydown({ key: 'Escape' }))
        await flush()

        expect(voiceApi.postVoiceMessage).toHaveBeenCalledTimes(1)
        expect(ref.instance['voice'].state()).toBe('sending')
        respond({ transcript: 't', path: 'p' })
        await flush()
      })

      it('a held-down Enter (key repeat) does not send twice, nor does the auto-send racing with it', async () => {
        shouldSend().mockReturnValue(true)
        const ref = await recording()

        ref.instance['onRecordingKeydown'](keydown({ key: 'Enter', repeat: true }))
        await flush()
        expect(voiceApi.postVoiceMessage).not.toHaveBeenCalled()

        // The length limit sends first, then the user's Enter arrives: nothing more is posted.
        void ref.instance['voice'].stopAndSend()
        ref.instance['onRecordingKeydown'](keydown({ key: 'Enter' }))
        await flush()

        expect(voiceApi.postVoiceMessage).toHaveBeenCalledTimes(1)
      })

      it('keys do nothing when not recording: the textarea keeps its usual behaviour', () => {
        shouldSend().mockReturnValue(true)
        const ref = makeComponent()
        const enter = keydown({ key: 'Enter' })

        ref.instance['onRecordingKeydown'](enter)
        ref.instance['onRecordingKeydown'](keydown({ key: 'Escape' }))

        expect(enter.defaultPrevented).toBe(false)
        expect(voiceApi.postVoiceMessage).not.toHaveBeenCalled()
        expect(http.post).not.toHaveBeenCalled()
      })

      it('the textarea Enter still sends the typed message (unchanged behaviour)', async () => {
        shouldSend().mockReturnValue(true)
        const ref = makeComponent()
        ref.instance['inputValue'].set('typed')
        const event = keydown({ key: 'Enter' })

        ref.instance['onKeydown'](event)
        await flush()

        expect(event.defaultPrevented).toBe(true)
        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', { content: 'typed', userId: 'default-user' })
        expect(voiceApi.postVoiceMessage).not.toHaveBeenCalled()
      })

      it('names the key of the recording hint after the Enter preference', () => {
        const ref = makeComponent()
        const preferences = TestBed.inject(USER_PREFERENCES_PORT) as unknown as {
          enterKeyBehavior: WritableSignal<string>
        }
        expect(ref.instance['sendKeyLabel']).toBe('Enter')
        preferences.enterKeyBehavior.set('newline')
        expect(ref.instance['sendKeyLabel']).toBe('Ctrl/Cmd+Enter')
      })
    })

    it('component-scoped: each chat gets its own recorder', () => {
      const a = makeComponent()
      const b = makeComponent()
      expect(a.injector.get(VoiceRecorderService)).not.toBe(b.injector.get(VoiceRecorderService))
    })
  })

  describe('composer toolbar and status line (#2080)', () => {
    const invite = (ref: ComponentRef<CaseChatComponent>, ...names: string[]): void =>
      ref.instance['invitedAgents'].set(names.map((name) => ({ name, description: '' })))

    const beGuest = (ref: ComponentRef<CaseChatComponent>): void => {
      const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
      userState.currentUser.set({ id: 'u-0' } as User)
      ref.instance['memberDirectory'].set([{ id: 'u-0', role: 'MEMBER', guest: true } as MemberItem])
    }

    describe('placeholder', () => {
      it('is short in each mode', () => {
        const solo = makeComponent()
        expect(solo.instance['placeholder']()).toBe('Reply…')

        const room = makeComponent()
        invite(room, 'Architect')
        expect(room.instance['placeholder']()).toBe('Message the room…')

        const team = makeComponent()
        shareCase(team)
        expect(team.instance['placeholder']()).toBe('Message the team…')

        const guest = makeComponent()
        beGuest(guest)
        expect(guest.instance['placeholder']()).toBe('Message the people of this case…')
      })

      it('no longer carries the working hint while the agent runs', () => {
        const ref = makeComponent()
        ref.instance['isRunning'].set(true)
        expect(ref.instance['placeholder']()).toBe('Reply…')
      })
    })

    describe('the primary button', () => {
      it('is Send when idle', () => {
        const ref = makeComponent()
        expect(ref.instance['primaryAction']()).toBe('send')
        expect(ref.instance['primaryTitle']()).toBe('Send')
      })

      it('is Stop, titled Interrupt, while the agent runs outside a room', () => {
        const ref = makeComponent()
        ref.instance['isRunning'].set(true)
        ref.instance['inputValue'].set('typed')
        expect(ref.instance['primaryAction']()).toBe('stop')
        expect(ref.instance['primaryTitle']()).toBe('Interrupt')
      })

      it('interrupts the case when it is Stop', () => {
        const ref = makeComponent()
        ref.instance['isRunning'].set(true)

        ref.instance['onPrimaryAction']()

        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/interrupt', {})
      })

      it('in a room that runs is Stop with an empty composer and Send as soon as there is something to send', () => {
        const ref = makeComponent()
        invite(ref, 'Architect')
        ref.instance['isRunning'].set(true)
        expect(ref.instance['primaryAction']()).toBe('stop')

        ref.instance['inputValue'].set('hello room')
        expect(ref.instance['primaryAction']()).toBe('send')

        ref.instance['inputValue'].set('  ')
        expect(ref.instance['primaryAction']()).toBe('stop')
      })

      it('is never Stop for a guest', () => {
        const ref = makeComponent()
        beGuest(ref)
        ref.instance['isRunning'].set(true)
        expect(ref.instance['primaryAction']()).toBe('send')
      })

      it('sends the typed message when it is Send', async () => {
        const ref = makeComponent()
        ref.instance['inputValue'].set('typed')

        ref.instance['onPrimaryAction']()
        await Promise.resolve()

        expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', { content: 'typed', userId: 'default-user' })
      })
    })

    describe('the mic', () => {
      const withVoice = (): void => {
        // The public path: the capability endpoint answers available, and the state service loads it.
        const api = TestBed.inject(VoiceMessageControllerService) as unknown as { capabilityVoiceMessage: jest.Mock }
        api.capabilityVoiceMessage.mockReturnValue(of({ available: true }))
        TestBed.inject(VoiceCapabilityStateService).load()
      }

      it('is absent without voice capability and for a guest', () => {
        const ref = makeComponent()
        expect(ref.instance['micControl']()).toBeNull()

        withVoice()
        expect(ref.instance['micControl']()).toBe('record')

        beGuest(ref)
        expect(ref.instance['micControl']()).toBeNull()
      })

      it('becomes Cancel recording while recording, and cancels the recording', () => {
        withVoice()
        const ref = makeComponent()
        const cancel = jest.spyOn(ref.instance['voice'], 'cancel').mockImplementation(() => undefined)
        ref.instance['voice'].state.set('recording')

        expect(ref.instance['micControl']()).toBe('cancel')
        expect(ref.instance['primaryTitle']()).toBe('Send voice message')
        ref.instance['onMicAction']()

        expect(cancel).toHaveBeenCalledTimes(1)
      })

      it('makes Send available in a room that runs, as there is a recording to send', () => {
        const ref = makeComponent()
        invite(ref, 'Architect')
        ref.instance['isRunning'].set(true)
        ref.instance['voice'].state.set('recording')
        expect(ref.instance['primaryAction']()).toBe('send')
      })
    })

    describe('the status line', () => {
      let consoleError: jest.SpyInstance

      beforeEach(() => {
        consoleError = jest.spyOn(console, 'error').mockImplementation(() => undefined)
      })

      afterEach(() => consoleError.mockRestore())

      it('shows the agent activity with the /btw hint while the agent runs', () => {
        const ref = makeComponent()
        ref.instance['isRunning'].set(true)

        const status = ref.instance['composerStatus']()

        expect(status?.state?.kind).toBe('activity')
        expect(status?.hint?.parts[0]?.key).toBe('/btw')
      })

      it('shows no activity once the agent is done', () => {
        const ref = makeComponent()
        expect(ref.instance['composerStatus']()?.state?.kind ?? null).not.toBe('activity')
      })

      it('offers Retry for a failed send, and Retry posts the message again', async () => {
        const ref = makeComponent()
        ref.instance['inputValue'].set('typed')
        http.post.mockReturnValueOnce(throwError(() => new HttpErrorResponse({ status: 500 })))

        await ref.instance['submit']()

        const state = ref.instance['composerStatus']()?.state
        expect(state?.kind).toBe('error')
        expect(state?.text).toBe('The message was not sent. Please try again.')
        expect(state?.retry).toBe(true)
        // The text is kept, so that Retry has something to send.
        expect(ref.instance['inputValue']()).toBe('typed')

        ref.instance['onSendClick']()
        await Promise.resolve()

        expect(http.post).toHaveBeenCalledTimes(2)
      })

      it('offers no Retry for an error that is not a failed send', () => {
        const ref = makeComponent()
        ref.instance['sendError'].set('The hand could not be dismissed. Try again.')

        const state = ref.instance['composerStatus']()?.state

        expect(state?.kind).toBe('error')
        expect(state?.retry).toBe(false)
      })

      it('drops Retry when another error replaces the failed send', async () => {
        const ref = makeComponent()
        ref.instance['inputValue'].set('typed')
        http.post.mockReturnValueOnce(throwError(() => new HttpErrorResponse({ status: 500 })))
        await ref.instance['submit']()
        expect(ref.instance['composerStatus']()?.state?.retry).toBe(true)

        ref.instance['sendError'].set('The file could not be deleted.')

        expect(ref.instance['composerStatus']()?.state?.retry).toBe(false)
      })

      it('warns to wait when an invited agent is addressed while the agent runs, in a room', () => {
        const ref = makeComponent()
        invite(ref, 'Architect')
        ref.instance['inputValue'].set('@Architect hello')
        ref.instance['isRunning'].set(true)

        const state = ref.instance['composerStatus']()?.state

        expect(state?.kind).toBe('warning')
        expect(state?.text).toBe('Wait for the agent to finish')
      })

      it('hints at @agent in a room and at @ in a team, and says a guest is for people only', () => {
        const room = makeComponent()
        invite(room, 'Architect')
        expect(room.instance['composerStatus']()?.hint?.parts[0]?.key).toBe('@agent')

        const team = makeComponent()
        shareCase(team)
        expect(team.instance['composerStatus']()?.hint?.parts[0]?.key).toBe('@')

        const guest = makeComponent()
        beGuest(guest)
        expect(guest.instance['composerStatus']()?.state?.kind).toBe('guest')
      })

      it('names the first raised hand', () => {
        const ref = makeComponent()
        invite(ref, 'Architect')
        ref.instance['handRaises'].set([
          { agentName: 'Architect', reason: 'r', raisedAt: '2026-01-01T10:00:00Z' },
          { agentName: 'QA', reason: 'r', raisedAt: '2026-01-01T10:00:01Z' },
        ])
        expect(ref.instance['composerStatus']()?.state?.text).toBe('2 hands raised')

        ref.instance['handRaises'].set([{ agentName: 'Architect', reason: 'r', raisedAt: '2026-01-01T10:00:00Z' }])
        expect(ref.instance['composerStatus']()?.state?.text).toBe('Architect raised a hand')
      })

      describe('the @all broadcast notice', () => {
        /** A shared case of [count] members, the current user (u-0) included. */
        function shareWith(count: number): ComponentRef<CaseChatComponent> {
          const userState = TestBed.inject(UserStateService) as unknown as { currentUser: WritableSignal<User | null> }
          userState.currentUser.set({ id: 'u-0' } as User)
          const ref = makeComponent()
          ref.instance['memberDirectory'].set(
            Array.from({ length: count }, (_, i) => ({ id: `u-${i}`, email: `user${i}@example.com` }) as MemberItem)
          )
          shareCase(ref, count)
          return ref
        }

        it('warns that @all notifies a large number of people, and still lets the message be sent', async () => {
          const ref = shareWith(12)
          ref.instance['inputValue'].set('@all hi')

          const status = ref.instance['composerStatus']()

          expect(status?.state).toEqual({ kind: 'broadcast', text: '@all will notify a large number of people (11)' })
          expect(status?.hint?.parts[0]?.key).toBe('@')

          await ref.instance['submit']()

          expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/messages', {
            content: '@all hi',
            userId: 'default-user',
            mode: 'HUMAN',
          })
        })

        it('does not warn at ten people, nor without @all in the draft', () => {
          const ref = shareWith(11)
          ref.instance['inputValue'].set('@all hi')
          expect(ref.instance['composerStatus']()?.state).toBeNull()

          const large = shareWith(12)
          large.instance['inputValue'].set('hi @bob')
          expect(large.instance['composerStatus']()?.state).toBeNull()
        })

        it('goes away once @all is removed from the draft', () => {
          const ref = shareWith(12)
          ref.instance['inputValue'].set('@all hi')
          expect(ref.instance['composerStatus']()?.state?.kind).toBe('broadcast')

          ref.instance['inputValue'].set('hi')
          expect(ref.instance['composerStatus']()?.state).toBeNull()
        })

        it('gives way to an error', () => {
          const ref = shareWith(12)
          ref.instance['inputValue'].set('@all hi')
          ref.instance['sendError'].set('The message was not sent.')

          expect(ref.instance['composerStatus']()?.state?.kind).toBe('error')
        })
      })
    })
  })
})
