import { EventEmitter } from 'events'
import type { ChildProcess } from 'child_process'

jest.mock('./logger', () => ({ log: jest.fn() }))
jest.mock('child_process', () => ({ spawn: jest.fn() }))

import { spawn } from 'child_process'
import { startCodayServer, stopCodayServer } from './server-lifecycle'

function fakeProcess(pid: number | undefined): ChildProcess & { kill: jest.Mock } {
  const proc = new EventEmitter() as unknown as ChildProcess & { kill: jest.Mock }
  ;(proc as any).stdout = new EventEmitter()
  ;(proc as any).stderr = new EventEmitter()
  ;(proc as any).pid = pid
  ;(proc as any).exitCode = null
  ;(proc as any).killed = false
  proc.kill = jest.fn()
  return proc
}

describe('startCodayServer', () => {
  afterEach(() => {
    jest.useRealTimers()
    jest.clearAllMocks()
  })

  it('spawns detached with the given command, args, cwd and PORT, and resolves on the readiness line', async () => {
    jest.useFakeTimers()
    const proc = fakeProcess(4242)
    ;(spawn as jest.Mock).mockReturnValue(proc)

    const promise = startCodayServer({
      appName: 'Coday',
      port: '3000',
      command: '/opt/homebrew/bin/pnpm',
      serverArgs: ['dlx', '@whoz-oss/coday-web@1.0.0'],
      cwd: '/tmp',
      env: { PATH: '/usr/bin' },
    })

    expect(spawn).toHaveBeenCalledWith(
      '/opt/homebrew/bin/pnpm',
      ['dlx', '@whoz-oss/coday-web@1.0.0'],
      expect.objectContaining({
        detached: true,
        shell: false,
        cwd: '/tmp',
        env: { PATH: '/usr/bin', PORT: '3000' },
      })
    )
    ;(proc.stdout as unknown as EventEmitter).emit('data', Buffer.from('Server is running on http://localhost:3000\n'))
    jest.advanceTimersByTime(600)

    await expect(promise).resolves.toEqual({ serverUrl: 'http://localhost:3000', serverProcess: proc })
  })

  it('rejects with a user-facing error on PORT_IN_USE', async () => {
    const proc = fakeProcess(4242)
    ;(spawn as jest.Mock).mockReturnValue(proc)

    const promise = startCodayServer({
      appName: 'Coday',
      port: '3000',
      command: 'pnpm',
      serverArgs: [],
      cwd: '/tmp',
      env: {},
    })
    ;(proc.stderr as unknown as EventEmitter).emit('data', Buffer.from('PORT_IN_USE: Port 3000 is already in use\n'))

    await expect(promise).rejects.toMatchObject({ userFacing: true })
  })
})

describe('stopCodayServer', () => {
  let killSpy: jest.SpyInstance

  beforeEach(() => {
    killSpy = jest.spyOn(process, 'kill').mockImplementation(() => true)
  })

  afterEach(() => {
    killSpy.mockRestore()
  })

  it('sends SIGTERM to the whole process group', () => {
    const proc = fakeProcess(4242)
    stopCodayServer(proc)
    expect(killSpy).toHaveBeenCalledWith(-4242, 'SIGTERM')
    expect(proc.kill).not.toHaveBeenCalled()
  })

  it('is a no-op on a second call', () => {
    const proc = fakeProcess(4242)
    stopCodayServer(proc)
    stopCodayServer(proc)
    expect(killSpy).toHaveBeenCalledTimes(1)
  })

  it('swallows ESRCH when the group is already gone', () => {
    killSpy.mockImplementation(() => {
      throw Object.assign(new Error('no such process'), { code: 'ESRCH' })
    })
    const proc = fakeProcess(4242)
    expect(() => stopCodayServer(proc)).not.toThrow()
    expect(proc.kill).not.toHaveBeenCalled()
  })

  it('falls back to kill() when there is no pid', () => {
    const proc = fakeProcess(undefined)
    stopCodayServer(proc)
    expect(killSpy).not.toHaveBeenCalled()
    expect(proc.kill).toHaveBeenCalledTimes(1)
  })

  it('does nothing for null', () => {
    expect(() => stopCodayServer(null)).not.toThrow()
    expect(killSpy).not.toHaveBeenCalled()
  })
})
