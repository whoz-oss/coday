import { TestBed } from '@angular/core/testing'
import { EVENT_SOURCE_FACTORY, SseInvalidation, SseService } from './sse.service'

type Listener = (event: MessageEvent) => void

/** Minimal in-memory `EventSource` double (jsdom has no implementation). */
class FakeEventSource {
  static instances: FakeEventSource[] = []

  onopen: ((event: Event) => void) | null = null
  onerror: ((event: Event) => void) | null = null
  closed = false
  private readonly listeners = new Map<string, Listener[]>()

  constructor(readonly url: string) {
    FakeEventSource.instances.push(this)
  }

  addEventListener(type: string, listener: Listener): void {
    const bucket = this.listeners.get(type) ?? []
    bucket.push(listener)
    this.listeners.set(type, bucket)
  }

  close(): void {
    this.closed = true
  }

  open(): void {
    this.onopen?.(new Event('open'))
  }

  fail(): void {
    this.onerror?.(new Event('error'))
  }

  emit(type: string, data: string): void {
    for (const listener of this.listeners.get(type) ?? []) {
      listener({ data } as MessageEvent)
    }
  }
}

describe('SseService', () => {
  let service: SseService

  beforeEach(() => {
    FakeEventSource.instances = []
    jest.useFakeTimers()
    TestBed.configureTestingModule({
      providers: [
        {
          provide: EVENT_SOURCE_FACTORY,
          useValue: (url: string) => new FakeEventSource(url) as unknown as EventSource,
        },
      ],
    })
    service = TestBed.inject(SseService)
  })

  afterEach(() => jest.useRealTimers())

  it('connects to the namespace-scoped stream and subscribes to every named event', () => {
    service.connect('ns-1')

    expect(FakeEventSource.instances).toHaveLength(1)
    const source = FakeEventSource.instances[0]
    expect(source.url).toBe('/api/factory/workflows/stream?namespaceId=ns-1')

    const received: SseInvalidation[] = []
    service.invalidations$.subscribe((event) => received.push(event))

    source.emit('workflow-projection-updated', JSON.stringify({ workflowId: 'wf-1', namespaceId: 'ns-1', revision: 3 }))
    source.emit('workflow-projection-removed', JSON.stringify({ workflowId: 'wf-2' }))
    source.emit('workflow-projection-restored', JSON.stringify({ workflowId: 'wf-3' }))
    source.emit('workflow-projection-purged', JSON.stringify({ workflowId: 'wf-4' }))

    expect(received.map((event) => event.type)).toEqual([
      'workflow-projection-updated',
      'workflow-projection-removed',
      'workflow-projection-restored',
      'workflow-projection-purged',
    ])
    expect(received[0]).toMatchObject({ workflowId: 'wf-1', namespaceId: 'ns-1', revision: 3 })
  })

  it('does not open an unscoped stream', () => {
    service.connect('   ')
    expect(FakeEventSource.instances).toHaveLength(0)
  })

  it('tolerates non-JSON payloads', () => {
    service.connect('ns-1')
    const received: SseInvalidation[] = []
    service.invalidations$.subscribe((event) => received.push(event))

    FakeEventSource.instances[0].emit('workflow-projection-purged', 'not-json')

    expect(received).toHaveLength(1)
    expect(received[0].data).toBe('not-json')
    expect(received[0].workflowId).toBeUndefined()
  })

  it('reconnects after a drop and emits reconnected only once the stream is back', () => {
    const reconnects: number[] = []
    service.reconnected$.subscribe(() => reconnects.push(1))

    service.connect('ns-1')
    const first = FakeEventSource.instances[0]
    first.open()
    expect(reconnects).toHaveLength(0)

    first.fail()
    expect(FakeEventSource.instances).toHaveLength(1)

    jest.advanceTimersByTime(2000)
    expect(FakeEventSource.instances).toHaveLength(2)

    FakeEventSource.instances[1].open()
    expect(reconnects).toHaveLength(1)
  })

  it('shards namespaces and reconnects only the failed stream', () => {
    const ids = Array.from({ length: 150 }, (_, i) => `ns-${i.toString().padStart(3, '0')}`)
    const reconnects = jest.fn()
    service.reconnected$.subscribe(reconnects)
    service.connect(ids)
    expect(FakeEventSource.instances).toHaveLength(2)
    expect(FakeEventSource.instances[0].url.match(/namespaceId=/g)).toHaveLength(100)
    expect(FakeEventSource.instances[1].url.match(/namespaceId=/g)).toHaveLength(50)
    service.connect([...ids].reverse())
    expect(FakeEventSource.instances).toHaveLength(2)
    FakeEventSource.instances[0].open()
    FakeEventSource.instances[1].open()
    FakeEventSource.instances[1].fail()
    jest.advanceTimersByTime(2000)
    expect(FakeEventSource.instances).toHaveLength(3)
    FakeEventSource.instances[2].open()
    expect(reconnects).toHaveBeenCalledTimes(1)
    service.close()
    expect(FakeEventSource.instances[0].closed).toBe(true)
    expect(FakeEventSource.instances[2].closed).toBe(true)
  })

  it('delivers finish events separately from invalidations', () => {
    const finished = jest.fn()
    const invalidations = jest.fn()
    service.runFinished$.subscribe(finished)
    service.invalidations$.subscribe(invalidations)
    service.connect(['b', 'a'])
    expect(FakeEventSource.instances[0].url).toBe('/api/factory/workflows/stream?namespaceId=a&namespaceId=b')
    FakeEventSource.instances[0].emit(
      'workflow-run-finished',
      JSON.stringify({ workflowId: 'wf', namespaceId: 'a', status: 'completed' })
    )
    expect(finished).toHaveBeenCalledWith(
      expect.objectContaining({ workflowId: 'wf', namespaceId: 'a', status: 'completed' })
    )
    expect(invalidations).not.toHaveBeenCalled()
  })

  it('ignores a finish event without workflow or namespace id', () => {
    const finished = jest.fn()
    service.runFinished$.subscribe(finished)
    service.connect('a')
    FakeEventSource.instances[0].emit('workflow-run-finished', JSON.stringify({ workflowId: 'wf' }))
    FakeEventSource.instances[0].emit('workflow-run-finished', 'not-json')
    expect(finished).not.toHaveBeenCalled()
  })

  it('does nothing when the requested set equals the connected one', () => {
    service.connect(['b', 'a'])
    service.connect(['a', 'b', ' a '])
    expect(FakeEventSource.instances).toHaveLength(1)
    expect(FakeEventSource.instances[0].closed).toBe(false)
  })

  it('opens a fresh connection for a changed set without emitting reconnected$', () => {
    const reconnects = jest.fn()
    service.reconnected$.subscribe(reconnects)
    service.connect(['a'])
    FakeEventSource.instances[0].open()
    service.connect(['a', 'b'])
    expect(FakeEventSource.instances).toHaveLength(2)
    expect(FakeEventSource.instances[0].closed).toBe(true)
    FakeEventSource.instances[1].open()
    expect(reconnects).not.toHaveBeenCalled()
  })

  it('cancels any pending reconnect on close', () => {
    service.connect('ns-1')
    FakeEventSource.instances[0].fail()

    service.close()
    jest.advanceTimersByTime(60_000)

    expect(FakeEventSource.instances).toHaveLength(1)
    expect(FakeEventSource.instances[0].closed).toBe(true)
  })
})
