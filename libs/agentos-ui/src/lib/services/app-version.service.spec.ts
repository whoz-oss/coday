import { DOCUMENT } from '@angular/common'
import { TestBed } from '@angular/core/testing'
import {
  APP_VERSION_CHECK_ENABLED,
  APP_VERSION_CHECK_INTERVAL_MS,
  AppVersion,
  AppVersionService,
} from './app-version.service'

describe('AppVersionService', () => {
  const original = global.fetch
  let fetchMock: jest.Mock
  let service: AppVersionService
  let reload: jest.SpyInstance

  const answer = (body: unknown, ok = true) => fetchMock.mockResolvedValueOnce({ ok, json: async () => body })
  const version = (build: string, v = '3.56.0'): AppVersion => ({ version: v, build })

  function create(enabled = true): void {
    TestBed.configureTestingModule({ providers: [{ provide: APP_VERSION_CHECK_ENABLED, useValue: enabled }] })
    service = TestBed.inject(AppVersionService)
    reload = jest.spyOn(service, 'reload').mockImplementation(() => undefined)
  }

  beforeEach(() => {
    jest.useFakeTimers()
    fetchMock = jest.fn()
    global.fetch = fetchMock as unknown as typeof fetch
  })

  afterEach(() => {
    jest.restoreAllMocks()
    TestBed.resetTestingModule()
    jest.useRealTimers()
    global.fetch = original
  })

  it('does nothing when the check is disabled (dev mode)', async () => {
    create(false)
    service.start()
    await jest.advanceTimersByTimeAsync(APP_VERSION_CHECK_INTERVAL_MS)
    expect(fetchMock).not.toHaveBeenCalled()
    expect(service.updateAvailable()).toBe(false)
  })

  it('takes the first read as the running build, without update', async () => {
    create()
    answer(version('3.56.0+aaa'))
    service.start()
    await jest.advanceTimersByTimeAsync(0)
    expect(fetchMock).toHaveBeenCalledWith('/version.json', { cache: 'no-store' })
    expect(service.running()).toEqual(version('3.56.0+aaa'))
    expect(service.updateAvailable()).toBe(false)
  })

  it('reports no update when the build is unchanged', async () => {
    create()
    answer(version('3.56.0+aaa'))
    answer(version('3.56.0+aaa'))
    service.start()
    await jest.advanceTimersByTimeAsync(APP_VERSION_CHECK_INTERVAL_MS)
    expect(fetchMock).toHaveBeenCalledTimes(2)
    expect(service.updateAvailable()).toBe(false)
  })

  it('reports an update when the build changes although the version is the same', async () => {
    create()
    answer(version('3.56.0+aaa'))
    answer(version('3.56.0+bbb'))
    service.start()
    await jest.advanceTimersByTimeAsync(APP_VERSION_CHECK_INTERVAL_MS)
    expect(service.updateAvailable()).toBe(true)
    expect(service.latest()).toEqual(version('3.56.0+bbb'))
  })

  it('rechecks when the tab becomes visible again', async () => {
    create()
    answer(version('3.56.0+aaa'))
    answer(version('3.57.0+ccc', '3.57.0'))
    service.start()
    await jest.advanceTimersByTimeAsync(0)
    const doc = TestBed.inject(DOCUMENT)
    jest.spyOn(doc, 'visibilityState', 'get').mockReturnValue('visible')
    doc.dispatchEvent(new Event('visibilitychange'))
    await jest.advanceTimersByTimeAsync(0)
    expect(fetchMock).toHaveBeenCalledTimes(2)
    expect(service.updateAvailable()).toBe(true)
  })

  it('does not check when the tab becomes hidden', async () => {
    create()
    answer(version('3.56.0+aaa'))
    service.start()
    await jest.advanceTimersByTimeAsync(0)
    const doc = TestBed.inject(DOCUMENT)
    jest.spyOn(doc, 'visibilityState', 'get').mockReturnValue('hidden')
    doc.dispatchEvent(new Event('visibilitychange'))
    await jest.advanceTimersByTimeAsync(0)
    expect(fetchMock).toHaveBeenCalledTimes(1)
  })

  it('stays silent when the read fails or is malformed', async () => {
    create()
    answer(version('3.56.0+aaa'))
    fetchMock.mockRejectedValueOnce(new Error('offline'))
    answer(null, false)
    answer({ version: '3.57.0' })
    service.start()
    await jest.advanceTimersByTimeAsync(3 * APP_VERSION_CHECK_INTERVAL_MS)
    expect(fetchMock).toHaveBeenCalledTimes(4)
    expect(service.updateAvailable()).toBe(false)
    expect(service.latest()).toBeNull()
  })

  it('wires one interval however many times it is started', async () => {
    create()
    answer(version('3.56.0+aaa'))
    service.start()
    service.start()
    await jest.advanceTimersByTimeAsync(0)
    expect(fetchMock).toHaveBeenCalledTimes(1)
    answer(version('3.56.0+aaa'))
    await jest.advanceTimersByTimeAsync(APP_VERSION_CHECK_INTERVAL_MS)
    expect(fetchMock).toHaveBeenCalledTimes(2)
  })

  it('never reloads by itself, even when an update is available', async () => {
    create()
    answer(version('3.56.0+aaa'))
    answer(version('3.56.0+bbb'))
    service.start()
    await jest.advanceTimersByTimeAsync(APP_VERSION_CHECK_INTERVAL_MS)
    expect(service.updateAvailable()).toBe(true)
    expect(reload).not.toHaveBeenCalled()
  })
})
