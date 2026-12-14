import { JsonPipe, NgTemplateOutlet } from '@angular/common'
import { HttpClient, HttpErrorResponse } from '@angular/common/http'
import { NO_ERRORS_SCHEMA, signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute, Params } from '@angular/router'
import {
  Case,
  CaseSteeringControllerService,
  Configuration,
  UsageConfigurationControllerService,
  User,
  VoiceMessageControllerService,
} from '@whoz-oss/agentos-api-client'
import { IconButtonComponent } from '@whoz-oss/design-system'
import { BehaviorSubject, Observable, of, Subject, throwError } from 'rxjs'
import { CostPipe } from '../../pipes/cost.pipe'
import { TokenCountPipe } from '../../pipes/token-count.pipe'
import { AiModelStateService } from '../../services/ai-model-state.service'
import { CaseAgentRoomStateService } from '../../services/case-agent-room-state.service'
import { CaseGitChangesStateService } from '../../services/case-git-changes-state.service'
import { CaseMemberStateService } from '../../services/case-member-state.service'
import { CaseRunCostStateService } from '../../services/case-run-cost-state.service'
import { CaseStateService } from '../../services/case-state.service'
import { ExchangeStateService } from '../../services/exchange-state.service'
import { PromptStateService } from '../../services/prompt-state.service'
import { SideQuestionApiService } from '../../services/side-question-api.service'
import { USER_PREFERENCES_PORT } from '../../services/user-preferences.service'
import { UserStateService } from '../../services/user-state.service'
import { ComposerStatusComponent } from '../composer-status/composer-status.component'
import { ComposerToolbarComponent } from '../composer-toolbar/composer-toolbar.component'
import { CaseChatComponent } from './case-chat.component'

const refusal = (status: number) => throwError(() => new HttpErrorResponse({ status }))

/**
 * Writing to the agent while it works (#1785): the REAL template and state on a fake event stream, the steering
 * endpoints mocked at the generated client. The heavy children are dropped, as unknown elements.
 */
describe('CaseChatComponent — writing to the agent while it works (rendered)', () => {
  let fixture: ComponentFixture<CaseChatComponent>
  let http: { get: jest.Mock; post: jest.Mock }
  let api: { sendSteeringMessageCaseSteering: jest.Mock; takeBackSteeringMessageCaseSteering: jest.Mock }
  let sideQuestions: { ask: jest.Mock }
  let params: BehaviorSubject<Params>
  let paused: ReturnType<typeof signal<boolean>>
  let invited: { name: string }[]
  let source: EventTarget & { onerror: (() => void) | null; readyState: number }
  let originalEventSource: typeof EventSource
  let ids: number

  beforeEach(() => {
    localStorage.clear()
    jest.spyOn(console, 'error').mockImplementation(() => undefined)
    ids = 0
    paused = signal(false)
    invited = []
    params = new BehaviorSubject<Params>({ case: 'c-1', ns: 'ns-1' })
    http = { get: jest.fn(() => of({})), post: jest.fn(() => of({})) }
    sideQuestions = { ask: jest.fn(() => new Subject()) }
    api = {
      sendSteeringMessageCaseSteering: jest.fn(() => of({ id: `s-${++ids}` })),
      takeBackSteeringMessageCaseSteering: jest.fn(() => of(null)),
    }
    originalEventSource = globalThis.EventSource
    globalThis.EventSource = jest.fn(
      () => (source = Object.assign(new EventTarget(), { close: jest.fn(), onerror: null, readyState: 0 }))
    ) as unknown as typeof EventSource

    TestBed.configureTestingModule({
      providers: [
        { provide: HttpClient, useValue: http },
        { provide: Configuration, useValue: { basePath: '' } },
        {
          provide: ActivatedRoute,
          useValue: {
            get snapshot() {
              return { queryParams: params.value }
            },
            queryParams: params,
          },
        },
        { provide: CaseSteeringControllerService, useValue: api },
        { provide: SideQuestionApiService, useValue: sideQuestions },
        {
          provide: ExchangeStateService,
          useValue: {
            canWriteCase: signal(true),
            canWriteNamespace: signal(false),
            fileCount: signal(0),
            refreshManifest: jest.fn(),
            refreshCase: jest.fn(),
          },
        },
        {
          provide: CaseStateService,
          useValue: { cases: signal<Case[]>([]), updateCaseStatus: jest.fn(), notifyAgentMessageEvent: jest.fn() },
        },
        { provide: PromptStateService, useValue: { listEffective: jest.fn(() => of([])) } },
        {
          provide: AiModelStateService,
          useValue: { listAvailable: jest.fn(() => of([])), listProvidersOf: jest.fn(() => of([])) },
        },
        { provide: CaseMemberStateService, useValue: { listMembers: jest.fn(() => of([])) } },
        { provide: CaseAgentRoomStateService, useValue: { listAgents: jest.fn(() => of(invited)) } },
        { provide: UserStateService, useValue: { currentUser: signal({ id: 'u-me' } as User) } },
        {
          provide: USER_PREFERENCES_PORT,
          useValue: {
            shouldSend: (event: KeyboardEvent) => event.key === 'Enter',
            showTechnical: signal(false),
            showUsage: signal(false),
            enterKeyBehavior: signal('send'),
          },
        },
        {
          provide: VoiceMessageControllerService,
          useValue: { capabilityVoiceMessage: jest.fn(() => of({ available: false })) },
        },
        {
          provide: UsageConfigurationControllerService,
          useValue: { getUsageConfiguration: jest.fn(() => of({ enabled: true })) },
        },
      ],
    })
    TestBed.overrideComponent(CaseChatComponent, {
      remove: { providers: [CaseGitChangesStateService, CaseRunCostStateService] },
      add: {
        providers: [
          { provide: CaseGitChangesStateService, useValue: { count: signal(null), bind: jest.fn() } },
          { provide: CaseRunCostStateService, useValue: { paused, bind: jest.fn() } },
        ],
      },
    })
    TestBed.overrideComponent(CaseChatComponent, {
      set: {
        imports: [
          NgTemplateOutlet,
          JsonPipe,
          CostPipe,
          TokenCountPipe,
          IconButtonComponent,
          ComposerToolbarComponent,
          ComposerStatusComponent,
        ],
        schemas: [NO_ERRORS_SCHEMA],
      },
    })
  })

  afterEach(() => {
    TestBed.resetTestingModule()
    globalThis.EventSource = originalEventSource
    jest.restoreAllMocks()
  })

  async function settle(): Promise<void> {
    for (let pass = 0; pass < 3; pass++) {
      fixture.detectChanges()
      await fixture.whenStable()
    }
  }

  /** The stream tells [events], in order: `status:IDLE`, `user:<id>`, `agent:<text>`, or the type of an event. */
  async function tell(...events: string[]): Promise<void> {
    for (const name of events) {
      const [kind, value = ''] = name.split(':')
      const message = (role: string, text: string) => ({
        type: 'MessageEvent',
        actor: { id: role === 'USER' ? 'u-me' : 'a-1', role, displayName: role },
        content: [{ type: 'Text', content: text }],
        startsAgentTurn: false,
      })
      const fields =
        kind === 'status'
          ? { type: 'CaseStatusEvent', status: value }
          : kind === 'user'
            ? { ...message('USER', 'read'), id: value }
            : kind === 'agent'
              ? message('AGENT', value)
              : { type: kind, chunk: 'working', question: '?', message: 'failed' }
      const data = JSON.stringify({ id: `e-${++ids}`, caseId: 'c-1', timestamp: '2026-01-01T00:00:00Z', ...fields })
      source.dispatchEvent(new MessageEvent('case-event', { data }))
    }
    await settle()
  }

  async function open(...events: string[]): Promise<void> {
    fixture = TestBed.createComponent(CaseChatComponent)
    await settle()
    await tell(...events)
  }

  const root = () => fixture.nativeElement as HTMLElement
  const textarea = () => root().querySelector<HTMLTextAreaElement>('.case-chat__composer textarea')!
  const button = (title: string) => root().querySelector<HTMLButtonElement>(`button[title="${title}"]`)
  const waiting = () =>
    Array.from(root().querySelectorAll('.case-chat__steering .case-chat__bubble')).map((bubble) => bubble.textContent)
  const plainPosts = () =>
    http.post.mock.calls.filter(([url]) => url.endsWith('/messages')).map(([url, body]) => `${url} ${body.content}`)

  function type(text: string): void {
    textarea().value = text
    textarea().dispatchEvent(new Event('input'))
    fixture.detectChanges()
  }

  async function write(...texts: string[]): Promise<void> {
    for (const text of texts) {
      type(text)
      textarea().dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter' }))
      await settle()
    }
  }

  async function click(title: string, last = false): Promise<void> {
    const found = Array.from(root().querySelectorAll<HTMLButtonElement>(`button[title="${title}"]`))
    found.at(last ? -1 : 0)!.click()
    await settle()
  }

  async function goTo(caseId: string): Promise<void> {
    params.next({ case: caseId, ns: 'ns-1' })
    await settle()
  }

  /** The endpoint answers when the test says so. */
  function held<T>(mock: jest.Mock): { answer: (value: Observable<T>) => Promise<void> } {
    const answer = new Subject<Observable<T>>()
    mock.mockReturnValueOnce(
      new Observable<T>((subscriber) => answer.subscribe((value) => value.subscribe(subscriber)))
    )
    return {
      answer: async (value) => {
        answer.next(value)
        await settle()
      },
    }
  }

  describe('sending', () => {
    it('sends with Enter, shows the message dimmed below the live answer, and leaves the run alone', async () => {
      await open('status:RUNNING', 'TextChunkEvent')
      expect(textarea().placeholder).toBe('Message the agent…')

      await write('  first  ', 'second')

      expect(api.sendSteeringMessageCaseSteering.mock.calls).toEqual([
        ['c-1', { content: 'first' }],
        ['c-1', { content: 'second' }],
      ])
      expect(http.post).not.toHaveBeenCalled()
      expect(waiting()).toEqual(['first', 'second'])
      const turns = Array.from(root().querySelectorAll('.case-chat__turn')).map((turn) => turn.className)
      expect(turns[0]).toContain('case-chat__turn--streaming')
      expect(root().querySelectorAll('.case-chat__steering .case-chat__turn--pending')).toHaveLength(2)
      expect(textarea().value).toBe('')
    })

    it('sends with the button, gives the focus back to the composer, and keeps Stop next to it', async () => {
      await open('status:RUNNING')
      expect(button('Send')!.disabled).toBe(true)
      type('hello')
      button('Send')!.focus()

      await click('Send')

      expect(waiting()).toEqual(['hello'])
      expect(document.activeElement).toBe(textarea())
      await click('Interrupt')
      expect(http.post).toHaveBeenCalledWith('/api/cases/c-1/interrupt', {})
    })

    it('sends once for two quick Enter, and keeps what is typed meanwhile', async () => {
      await open('status:RUNNING')
      const request = held(api.sendSteeringMessageCaseSteering)
      await write('once', 'once and more')

      await request.answer(of({ id: 's-1' }))

      expect(api.sendSteeringMessageCaseSteering).toHaveBeenCalledTimes(1)
      expect(waiting()).toEqual(['once'])
      expect(textarea().value).toBe('and more')
    })

    it('keeps the text on a failure, and Retry sends it again', async () => {
      api.sendSteeringMessageCaseSteering.mockReturnValueOnce(refusal(500))
      await open('status:RUNNING')

      await write('hello')

      expect(textarea().value).toBe('hello')
      expect(root().querySelector('[role="alert"]')?.textContent).toContain('The message was not sent')
      root().querySelector<HTMLButtonElement>('.composer-status__retry')!.click()
      await settle()
      expect(waiting()).toEqual(['hello'])
    })

    it.each<[string, string, () => void]>([
      ['a /command', '/fix the tests', () => undefined],
      ['an addressed agent', '@Other do it', () => fixture.componentInstance['selectedTeamAgent'].set('Other')],
      [
        'a comment on a passage',
        'and this',
        () =>
          fixture.componentInstance['annotations'].set([
            { id: 'n-1', eventId: 'm-1', quote: 'q', comment: 'c', from: -1, to: -1 },
          ] as never),
      ],
    ])('does not hand the agent %s: the text stays', async (_, text, prepare) => {
      await open('status:RUNNING')
      prepare()

      await write(text)

      expect(api.sendSteeringMessageCaseSteering).not.toHaveBeenCalled()
      expect(http.post).not.toHaveBeenCalled()
      expect(textarea().value).toBe(text)
      expect(button('Send')!.disabled).toBe(true)
    })

    it('takes a path for text, and /btw for a side question', async () => {
      await open('status:RUNNING')

      await write('/usr/bin is missing', '/btw how long?')

      expect(waiting()).toEqual(['/usr/bin is missing'])
      expect(sideQuestions.ask).toHaveBeenCalledWith('c-1', 'how long?')
    })

    it('leaves an idle case and a room as they are', async () => {
      await open()
      await write('starts a run')
      expect(plainPosts()).toEqual(['/api/cases/c-1/messages starts a run'])

      invited = [{ name: 'Architect' }]
      await open('status:RUNNING')
      await write('to the room')
      expect(http.post).toHaveBeenLastCalledWith(
        '/api/cases/c-1/messages',
        expect.objectContaining({ content: 'to the room', mode: 'HUMAN' })
      )
      expect(api.sendSteeringMessageCaseSteering).not.toHaveBeenCalled()
    })
  })

  it('replaces the waiting message with the real one, which looks like the other messages of the user', async () => {
    await open('status:RUNNING', 'TextChunkEvent')
    await write('change of plan')

    await tell('agent:working', `user:s-${ids}`)

    expect(waiting()).toEqual([])
    // The streamed text is stored: it shows once.
    expect(root().querySelector('.case-chat__turn--streaming')).toBeNull()
    expect(root().querySelector('.case-chat__turn--user')).not.toBeNull()
    expect(root().querySelector('.case-chat__turn--team')).toBeNull()
    await tell('status:IDLE')
    expect(textarea().value).toBe('')
  })

  it('leaves nothing waiting when the event comes before the answer of the request', async () => {
    await open('status:RUNNING')
    const request = held(api.sendSteeringMessageCaseSteering)
    await write('quick')
    await tell('user:s-9')

    await request.answer(of({ id: 's-9' }))

    expect(waiting()).toEqual([])
    expect(textarea().value).toBe('')
  })

  describe('taking a message back', () => {
    it('puts one message back in the composer, before the draft', async () => {
      await open('status:RUNNING')
      await write('first', 'second')
      type('draft')

      await click('Take back and edit', true)

      expect(api.takeBackSteeringMessageCaseSteering).toHaveBeenCalledWith('c-1', expect.stringMatching(/^s-/))
      expect(waiting()).toEqual(['first'])
      expect(textarea().value).toBe('second\n\ndraft')
    })

    it.each([
      [409, false],
      [500, true],
    ])('leaves it where it is on a %s', async (status, says) => {
      api.takeBackSteeringMessageCaseSteering.mockReturnValue(refusal(status))
      await open('status:RUNNING')
      await write('first')

      await click('Take back and edit')

      expect(waiting()).toEqual(['first'])
      expect(textarea().value).toBe('')
      expect(root().querySelector('[role="alert"]') !== null).toBe(says)
    })

    it('puts it in the draft of its case when the chat moved on meanwhile', async () => {
      await open('status:RUNNING')
      await write('first')
      const request = held(api.takeBackSteeringMessageCaseSteering)
      await click('Take back and edit')
      await goTo('c-2')

      await request.answer(of(null))

      expect(textarea().value).toBe('')
      await goTo('c-1')
      expect(waiting()).toEqual([])
      expect(textarea().value).toBe('first')
    })
  })

  describe('when the run ends without reading it', () => {
    it.each([
      ['normally', ['AgentFinishedEvent', 'status:IDLE']],
      ['in an error', ['ErrorEvent', 'status:ERROR']],
      ['on a question', ['QuestionEvent', 'AgentFinishedEvent', 'status:IDLE']],
    ])('puts the texts back in the composer, in order, before the draft: %s', async (_, end) => {
      await open('status:RUNNING')
      await write('one', 'two')
      type('draft')

      await tell(...end)

      expect(textarea().value).toBe('one\n\ntwo\n\ndraft')
      expect(waiting()).toEqual([])
      expect(plainPosts()).toEqual([])
    })

    it('puts it back once when the run ended while it was on its way', async () => {
      await open('status:RUNNING')
      const request = held(api.sendSteeringMessageCaseSteering)
      await write('late')
      await tell('status:IDLE')

      await request.answer(of({ id: 's-1' }))

      expect(textarea().value).toBe('late')
      expect(waiting()).toEqual([])
    })

    it('gives each text back once, in order, when the last one was still on its way', async () => {
      await open('status:RUNNING')
      await write('one')
      const request = held(api.sendSteeringMessageCaseSteering)
      await write('two')
      await tell('status:IDLE')

      await request.answer(of({ id: 's-2' }))

      expect(textarea().value).toBe('one\n\ntwo')
    })

    it('waits for the stream to tell when the connection drops', async () => {
      await open('status:RUNNING')
      await write('one')

      source.onerror!()
      await settle()
      expect(waiting()).toEqual(['one'])

      await tell('status:IDLE')
      expect(textarea().value).toBe('one')
    })
  })

  describe('when the run takes no message (409)', () => {
    beforeEach(() => api.sendSteeringMessageCaseSteering.mockReturnValue(refusal(409)))

    it('keeps it waiting like the others, then sends all as one message once the run has ended well', async () => {
      await open('status:RUNNING')
      await write('one', 'two')
      expect(waiting()).toEqual(['one', 'two'])
      expect(root().querySelector('[role="alert"]')).toBeNull()
      type('draft')

      await tell('AgentFinishedEvent')
      expect(plainPosts()).toEqual([])
      await tell('status:IDLE')
      await tell('status:RUNNING', 'status:IDLE')

      expect(plainPosts()).toEqual(['/api/cases/c-1/messages one\n\ntwo'])
      expect(waiting()).toEqual([])
      expect(textarea().value).toBe('draft')
      expect(localStorage.getItem('agentos.composer-draft.c-1')).toBe('draft')
    })

    it('sends it at once when the run was just ending', async () => {
      await open('status:RUNNING')
      const request = held(api.sendSteeringMessageCaseSteering)
      await write('late')
      await tell('status:IDLE')

      await request.answer(refusal(409))

      expect(plainPosts()).toEqual(['/api/cases/c-1/messages late'])
      expect(textarea().value).toBe('')
    })

    it.each<[string, () => Promise<void>, string[]]>([
      ['Stop', () => click('Interrupt'), ['status:IDLE']],
      ['an error', settle, ['ErrorEvent', 'status:IDLE']],
      ['a killed case', settle, ['status:KILLED']],
      ['a question', settle, ['QuestionEvent', 'status:IDLE']],
      ['a reload', () => (fixture.destroy(), open('status:CREATED')), []],
      ['another case shown meanwhile', async () => (await goTo('c-2'), await goTo('c-1')), []],
    ])('puts it back in the composer instead after %s', async (_, before, end) => {
      await open('status:RUNNING')
      const start = `e-${ids}`
      await write('one')
      await before()
      if (end.length === 0) await replayedEnd(start)
      await tell(...end)

      expect(plainPosts()).toEqual([])
      expect(waiting()).toEqual([])
      expect(textarea().value).toBe('one')
    })

    it('does not send what Stop overtook on its way', async () => {
      await open('status:RUNNING')
      const request = held(api.sendSteeringMessageCaseSteering)
      await write('one')
      await click('Interrupt')
      await request.answer(refusal(409))

      await tell('status:IDLE')

      expect(plainPosts()).toEqual([])
      expect(textarea().value).toBe('one')
    })

    it('is taken back without asking the server', async () => {
      await open('status:RUNNING')
      await write('one')

      await click('Take back and edit')

      expect(api.takeBackSteeringMessageCaseSteering).not.toHaveBeenCalled()
      expect(textarea().value).toBe('one')
      await tell('status:IDLE')
      expect(plainPosts()).toEqual([])
    })

    it('puts it back in the composer when the send at the end of the run fails', async () => {
      await open('status:RUNNING')
      await write('one')
      http.post.mockReturnValueOnce(refusal(500))

      await tell('status:IDLE')

      expect(textarea().value).toBe('one')
      expect(waiting()).toEqual([])
    })
  })

  it('"Interrupt and send now" stops the agent, then sends what waits as the next message', async () => {
    await open('status:RUNNING')
    await write('one', 'two')
    expect(root().querySelectorAll('button[title="Interrupt and send now"]')).toHaveLength(1)

    await click('Interrupt and send now')
    expect(http.post.mock.calls.map(([url]) => url)).toEqual(['/api/cases/c-1/interrupt'])
    await tell('AgentFinishedEvent', 'status:IDLE')

    expect(plainPosts()).toEqual(['/api/cases/c-1/messages one\n\ntwo'])
    expect(waiting()).toEqual([])
    expect(textarea().value).toBe('')
  })

  describe('when the page is reloaded or another case shown', () => {
    it('shows the message again, and follows the end of its own run, not of an earlier one', async () => {
      await open('status:RUNNING')
      const start = `e-${ids}`
      await tell('TextChunkEvent')
      await write('keep me')
      fixture.destroy()

      await open('status:RUNNING', 'status:IDLE')
      expect(waiting()).toEqual(['keep me'])

      await replayedEnd(start)
      expect(waiting()).toEqual([])
      expect(textarea().value).toBe('keep me')
    })

    it('keeps the messages of two cases apart, also when the answer comes after the switch', async () => {
      await open('status:RUNNING')
      const request = held(api.sendSteeringMessageCaseSteering)
      await write('for c-1')
      await goTo('c-2')

      await request.answer(of({ id: 's-1' }))
      expect(waiting()).toEqual([])

      await goTo('c-1')
      expect(waiting()).toEqual(['for c-1'])
      expect(textarea().value).toBe('')
    })
  })

  describe('while the run is paused on its cost', () => {
    it('can be written to below the decision, without resuming', async () => {
      await open('status:RUNNING')
      paused.set(true)
      await settle()
      expect(root().querySelector('.case-chat__composer agentos-cost-pause-card')).not.toBeNull()
      // The card has its own Stop.
      expect(button('Interrupt')).toBeNull()

      await write('cheaper please')

      expect(waiting()).toEqual(['cheaper please'])
      expect(http.post).not.toHaveBeenCalled()
    })

    it('puts a message the run did not take back in the composer when the card stops the run', async () => {
      api.sendSteeringMessageCaseSteering.mockReturnValue(refusal(409))
      await open('status:RUNNING')
      paused.set(true)
      await settle()
      await write('one')

      root().querySelector('agentos-cost-pause-card')!.dispatchEvent(new Event('stopRequested'))
      await tell('status:IDLE')

      expect(plainPosts()).toEqual([])
      paused.set(false)
      await settle()
      expect(textarea().value).toBe('one')
    })
  })

  /** The stream replays the status [id] that started the run, then its end. */
  async function replayedEnd(id: string): Promise<void> {
    for (const [eventId, status] of [
      [id, 'RUNNING'],
      [`${id}-end`, 'IDLE'],
    ]) {
      const data = JSON.stringify({ type: 'CaseStatusEvent', id: eventId, caseId: 'c-1', status })
      source.dispatchEvent(new MessageEvent('case-event', { data }))
    }
    await settle()
  }
})
