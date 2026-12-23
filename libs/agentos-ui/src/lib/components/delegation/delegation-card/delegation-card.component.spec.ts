import { provideHttpClient } from '@angular/common/http'
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { Router } from '@angular/router'
import { Configuration } from '@whoz-oss/agentos-api-client'
import { DelegationPresentation, DelegationStatus } from '../models/delegation.models'
import { DelegationCardComponent } from './delegation-card.component'

class MockEventSource {
  static instances: MockEventSource[] = []
  readonly close = jest.fn()
  onopen: (() => void) | null = null
  private listener?: (message: { data: string }) => void

  constructor(readonly url: string) {
    MockEventSource.instances.push(this)
  }
  open(): void {
    this.onopen?.()
  }
  addEventListener(_type: string, listener: (message: { data: string }) => void): void {
    this.listener = listener
  }
  emit(event: Record<string, unknown>): void {
    this.raw(JSON.stringify(event))
  }
  raw(data: string): void {
    this.listener?.({ data })
  }
}

const delegation: DelegationPresentation = {
  delegationId: 'd-1',
  toolRequestId: 't-1',
  subCaseId: 'c-1',
  agentName: 'Research',
  task: 'Find facts',
  resumed: false,
  status: 'WORKING',
}

describe('DelegationCardComponent', () => {
  const originalEventSource = globalThis.EventSource
  let fixture: ComponentFixture<DelegationCardComponent>

  beforeEach(() => {
    MockEventSource.instances = []
    globalThis.EventSource = MockEventSource as unknown as typeof EventSource
    TestBed.configureTestingModule({
      imports: [DelegationCardComponent],
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: Router, useValue: { navigate: jest.fn() } },
        { provide: Configuration, useValue: { basePath: '/backend' } },
      ],
    })
    fixture = TestBed.createComponent(DelegationCardComponent)
    fixture.componentRef.setInput('namespaceId', 'ns-1')
  })

  afterEach(() => {
    TestBed.inject(HttpTestingController).verify()
    fixture.destroy()
    globalThis.EventSource = originalEventSource
  })

  function update(changes: Partial<DelegationPresentation> = {}): void {
    fixture.componentRef.setInput('delegation', { ...delegation, ...changes })
    fixture.detectChanges()
  }
  function line(): Element | null {
    return (fixture.nativeElement as HTMLElement).querySelector('.delegation-card__last-event')
  }
  function activity(): NodeListOf<Element> {
    return (fixture.nativeElement as HTMLElement).querySelectorAll('.delegation-card__activity li')
  }
  function toggle(): void {
    const button = (fixture.nativeElement as HTMLElement).querySelector<HTMLButtonElement>('.delegation-card__toggle')
    button!.click()
    fixture.detectChanges()
  }

  it('shows the status as a ds-status pill with the tone of the delegation status', () => {
    update({ status: 'WAITING_USER' })

    const pill = (fixture.nativeElement as HTMLElement).querySelector('.delegation-card__status')
    expect(pill?.classList.contains('ds-status--waiting')).toBe(true)
    expect(pill?.textContent?.trim()).toBe('WAITING USER')
  })

  it('streams only while the card is expanded', () => {
    update()

    // Collapsed: no connection at all. The connection budget is shared by every tab (#1616),
    // and the card still says what the delegation is doing from the parent's own events.
    expect(MockEventSource.instances).toHaveLength(0)
    expect(line()?.textContent?.trim()).toBe('Thinking')

    toggle()
    const source = MockEventSource.instances[0]!
    expect(source.url).toBe('/backend/api/cases/c-1/events?includePreviousEvents=false')
    expect(activity()).toHaveLength(1)

    // Changes unrelated to the stream identity must not reconnect it.
    update({ task: 'Updated task' })
    expect(MockEventSource.instances).toHaveLength(1)
    expect(source.close).not.toHaveBeenCalled()

    toggle()
    expect(source.close).toHaveBeenCalledTimes(1)

    toggle()
    expect(MockEventSource.instances).toHaveLength(2)
  })

  it('shows what a blocked sub-case waits on from its history, without any live event', () => {
    const http = TestBed.inject(HttpTestingController)
    update()
    toggle()
    MockEventSource.instances[0]!.open()
    http
      .expectOne('/backend/api/case-events/by-parentId/c-1')
      .flush([{ id: 'q', type: 'QuestionEvent', question: 'Which branch?' }])
    fixture.detectChanges()

    expect(line()?.textContent?.trim()).toBe('Question: Which branch?')
    expect(line()?.classList.contains('delegation-card__last-event--waiting')).toBe(true)
  })

  it('fetches the sub-case history on every open and deduplicates it with live events', () => {
    const http = TestBed.inject(HttpTestingController)
    update()
    toggle()
    const source = MockEventSource.instances[0]!
    http.expectNone('/backend/api/case-events/by-parentId/c-1')

    // A live event arrives while the history request is in flight.
    source.open()
    const request = http.expectOne('/backend/api/case-events/by-parentId/c-1')
    expect(request.request.method).toBe('GET')
    const read = (id: string, filePath: string) => ({
      id,
      type: 'ToolRequestEvent',
      toolName: 'FILES__readFile',
      args: JSON.stringify({ filePath }),
    })
    source.emit(read('live', 'a.ts'))
    request.flush([read('early', 'b.ts'), read('live', 'a.ts')])
    fixture.detectChanges()

    // The event shared by the stream and the history is counted once.
    expect(line()?.textContent?.trim()).toBe('Reading b.ts')
    expect(activity()).toHaveLength(2)

    // A reconnection fetches again and only adds what is missing.
    source.open()
    http
      .expectOne('/backend/api/case-events/by-parentId/c-1')
      .flush([read('early', 'b.ts'), read('live', 'a.ts'), { id: 'text', type: 'TextChunkEvent', chunk: 'Hi' }])
    fixture.detectChanges()
    expect(line()?.textContent?.trim()).toBe('Writing the answer')
    expect(activity()).toHaveLength(3)
  })

  it('keeps the stream when the history fetch fails, and cancels a pending fetch on disconnection', () => {
    const http = TestBed.inject(HttpTestingController)
    update()
    toggle()
    const source = MockEventSource.instances[0]!
    source.open()
    http
      .expectOne('/backend/api/case-events/by-parentId/c-1')
      .flush('down', { status: 500, statusText: 'Server Error' })
    expect(source.close).not.toHaveBeenCalled()
    source.emit({ id: 'q', type: 'QuestionEvent', question: 'Live?' })
    fixture.detectChanges()
    expect(line()?.textContent).toContain('Live?')

    // Collapsing cancels the in-flight fetch: nothing comes back to the reset card.
    source.open()
    const pending = http.expectOne('/backend/api/case-events/by-parentId/c-1')
    toggle()
    expect(pending.cancelled).toBe(true)
  })

  it.each(['WAITING_USER', 'SUCCESS', 'ERROR', 'TIMEOUT', 'KILLED'] as const)(
    'disconnects automatically on %s',
    (status) => {
      update()
      toggle()
      const source = MockEventSource.instances[0]!

      update({ status })

      expect(source.close).toHaveBeenCalledTimes(1)
      if (status !== 'WAITING_USER') expect(line()).toBeNull()
      update()
      expect(MockEventSource.instances).toHaveLength(2)
    }
  )

  it('does not connect without a sub-case ID, nor for a delegation that is not working', () => {
    update({ subCaseId: '' })
    toggle()
    expect(MockEventSource.instances).toHaveLength(0)

    for (const status of ['WAITING_USER', 'SUCCESS', 'ERROR', 'TIMEOUT', 'KILLED'] as DelegationStatus[]) {
      update({ status })
    }
    expect(MockEventSource.instances).toHaveLength(0)
  })

  it('switches streams and clears activity when the sub-case changes, ignoring late events', () => {
    update()
    toggle()
    const old = MockEventSource.instances[0]!
    old.emit({ id: 'q', type: 'QuestionEvent', question: 'Old question?' })
    fixture.detectChanges()
    expect(line()?.textContent).toContain('Old question?')

    update({ subCaseId: 'c-2' })

    expect(old.close).toHaveBeenCalledTimes(1)
    expect(MockEventSource.instances[1]!.url).toBe('/backend/api/cases/c-2/events?includePreviousEvents=false')
    old.emit({ id: 'late', type: 'QuestionEvent', question: 'Late question?' })
    fixture.detectChanges()
    expect(line()?.textContent?.trim()).toBe('Thinking')
    expect(activity()).toHaveLength(1)
  })

  it('shows rich activity, deduplicates replay and consecutive labels, and keeps the last six steps', () => {
    update()
    toggle()
    const source = MockEventSource.instances[0]!
    source.raw('{bad json')
    const read = { id: 'read', type: 'ToolRequestEvent', toolName: 'FILES__readFile', args: '{"filePath":"README.md"}' }
    source.emit(read)
    source.emit({ ...read, id: 'same-label' })
    fixture.detectChanges()
    expect(line()?.textContent?.trim()).toBe('Reading README.md')
    source.emit({ id: 'text', type: 'TextChunkEvent', chunk: 'Hello' })
    source.emit(read)
    fixture.detectChanges()
    expect(line()?.textContent?.trim()).toBe('Writing the answer')
    expect(activity()).toHaveLength(2)
    for (let i = 0; i < 8; i++) {
      source.emit({ ...read, id: `step-${i}`, args: JSON.stringify({ filePath: `${i % 2}.ts` }) })
    }
    fixture.detectChanges()
    const entries = activity()
    expect(entries).toHaveLength(6)
    expect(entries[0]?.textContent?.trim()).toBe('Reading 0.ts')
    expect(entries[5]?.textContent?.trim()).toBe('Reading 1.ts')
  })

  it('shows the streamed question even before WAITING_USER, and preserves it after disconnect', () => {
    update()
    toggle()
    MockEventSource.instances[0]!.emit({ id: 'q', type: 'QuestionEvent', question: 'Which branch?' })
    fixture.detectChanges()
    expect(line()?.textContent?.trim()).toBe('Question: Which branch?')
    expect(line()?.classList.contains('delegation-card__last-event--waiting')).toBe(true)
    update({ status: 'WAITING_USER' })
    expect(line()?.textContent?.trim()).toBe('Question: Which branch?')
    expect((fixture.nativeElement as HTMLElement).querySelector('.delegation-card--waiting')).not.toBeNull()
  })

  it('drops what it saw when collapsed, so a confirmation cannot linger unresolved', () => {
    update()
    toggle()
    const source = MockEventSource.instances[0]!
    source.emit({ id: 'p', type: 'PendingConfirmationEvent', toolName: 'GIT__git_push', inputJson: '{}' })
    fixture.detectChanges()
    expect(line()?.textContent?.trim()).toBe('Confirmation needed: Pushing the branch')

    toggle()

    // The stream is gone with the card, so the resolution would never arrive: the label must
    // stop claiming the sub-case is blocked and fall back to the parent's own view of it.
    expect(line()?.textContent?.trim()).toBe('Thinking')
    expect(line()?.classList.contains('delegation-card__last-event--waiting')).toBe(false)
  })

  it('shows the parent result question without needing a stream', () => {
    update({
      status: 'WAITING_USER',
      result: {
        delegationId: 'd-1',
        toolRequestId: 't-1',
        pendingQuestion: 'Which project?',
      },
    })
    expect(line()?.textContent?.trim()).toBe('Question: Which project?')
    expect(MockEventSource.instances).toHaveLength(0)
  })

  it('surfaces pending confirmations and clears the highlight when resolved', () => {
    update()
    toggle()
    const source = MockEventSource.instances[0]!
    source.emit({ id: 'p', type: 'PendingConfirmationEvent', toolName: 'GIT__git_push', inputJson: '{}' })
    fixture.detectChanges()
    expect(line()?.textContent?.trim()).toBe('Confirmation needed: Pushing the branch')
    expect(line()?.classList.contains('delegation-card__last-event--waiting')).toBe(true)
    source.emit({ id: 'resolved', type: 'ConfirmationResolvedEvent', pendingEventId: 'p' })
    fixture.detectChanges()
    expect(line()?.textContent?.trim()).toBe('Thinking')
    expect(line()?.classList.contains('delegation-card__last-event--waiting')).toBe(false)
  })
})
