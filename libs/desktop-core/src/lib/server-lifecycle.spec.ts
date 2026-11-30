import { EventEmitter } from 'events'
import type { ChildProcess } from 'child_process'

jest.mock('./logger', () => ({ log: jest.fn() }))
jest.mock('child_process', () => ({ spawn: jest.fn(), execFile: jest.fn() }))

import { spawn, execFile } from 'child_process'
import { buildSpawnSpec, startCodayServer, stopCodayServer } from './server-lifecycle'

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

describe('buildSpawnSpec', () => {
  it('spawns without shell and detached on darwin', () => {
    expect(buildSpawnSpec('/opt/homebrew/bin/pnpm', ['dlx', 'x'], 'darwin')).toEqual({
      command: '/opt/homebrew/bin/pnpm',
      args: ['dlx', 'x'],
      options: { shell: false, detached: true, windowsHide: true },
    })
  })

  it('spawns without shell and detached on linux', () => {
    expect(buildSpawnSpec('/usr/bin/pnpm', [], 'linux').options).toEqual({
      shell: false,
      detached: true,
      windowsHide: true,
    })
  })

  it('quotes the command and uses a hidden shell, not detached, on win32', () => {
    expect(buildSpawnSpec('C:\\Program Files\\nodejs\\pnpm.cmd', ['dlx', 'x'], 'win32')).toEqual({
      command: '"C:\\Program Files\\nodejs\\pnpm.cmd"',
      args: ['dlx', 'x'],
      options: { shell: true, detached: false, windowsHide: true },
    })
  })
})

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
      port: '3049',
      command: '/opt/homebrew/bin/pnpm',
      serverArgs: ['dlx', '@whoz-oss/coday-web@1.0.0'],
      cwd: '/tmp',
      env: { PATH: '/usr/bin' },
      platform: 'darwin',
    })

    expect(spawn).toHaveBeenCalledWith(
      '/opt/homebrew/bin/pnpm',
      ['dlx', '@whoz-oss/coday-web@1.0.0'],
      expect.objectContaining({
        detached: true,
        shell: false,
        cwd: '/tmp',
        env: { PATH: '/usr/bin', PORT: '3049' },
      })
    )
    ;(proc.stdout as unknown as EventEmitter).emit('data', Buffer.from('Server is running on http://localhost:3049\n'))
    jest.advanceTimersByTime(600)

    await expect(promise).resolves.toEqual({ serverUrl: 'http://localhost:3049', serverProcess: proc })
  })

  it('on win32 spawns the quoted command through a hidden, non-detached shell', () => {
    const proc = fakeProcess(4242)
    ;(spawn as jest.Mock).mockReturnValue(proc)

    void startCodayServer({
      appName: 'Coday',
      port: '3049',
      command: 'C:\\Program Files\\nodejs\\pnpm.cmd',
      serverArgs: ['dlx', '@whoz-oss/coday-web@1.0.0'],
      cwd: 'C:\\Temp',
      env: { PATH: 'C:\\Windows' },
      platform: 'win32',
    }).catch(() => undefined)

    expect(spawn).toHaveBeenCalledWith(
      '"C:\\Program Files\\nodejs\\pnpm.cmd"',
      ['dlx', '@whoz-oss/coday-web@1.0.0'],
      expect.objectContaining({
        shell: true,
        detached: false,
        windowsHide: true,
        cwd: 'C:\\Temp',
        env: { PATH: 'C:\\Windows', PORT: '3049' },
      })
    )
  })

  it('rejects with a user-facing error on PORT_IN_USE', async () => {
    const proc = fakeProcess(4242)
    ;(spawn as jest.Mock).mockReturnValue(proc)

    const promise = startCodayServer({
      appName: 'Coday',
      port: '3049',
      command: 'pnpm',
      serverArgs: [],
      cwd: '/tmp',
      env: {},
      platform: 'darwin',
    })
    ;(proc.stderr as unknown as EventEmitter).emit('data', Buffer.from('PORT_IN_USE: Port 3049 is already in use\n'))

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
    jest.clearAllMocks()
  })

  it('sends SIGTERM to the whole process group', () => {
    const proc = fakeProcess(4242)
    stopCodayServer(proc, 'darwin')
    expect(killSpy).toHaveBeenCalledWith(-4242, 'SIGTERM')
    expect(proc.kill).not.toHaveBeenCalled()
    expect(execFile).not.toHaveBeenCalled()
  })

  it('is a no-op on a second call', () => {
    const proc = fakeProcess(4242)
    stopCodayServer(proc, 'darwin')
    stopCodayServer(proc, 'darwin')
    expect(killSpy).toHaveBeenCalledTimes(1)
  })

  it('swallows ESRCH when the group is already gone', () => {
    killSpy.mockImplementation(() => {
      throw Object.assign(new Error('no such process'), { code: 'ESRCH' })
    })
    const proc = fakeProcess(4242)
    expect(() => stopCodayServer(proc, 'darwin')).not.toThrow()
    expect(proc.kill).not.toHaveBeenCalled()
  })

  it('falls back to kill() when there is no pid', () => {
    const proc = fakeProcess(undefined)
    stopCodayServer(proc, 'darwin')
    expect(killSpy).not.toHaveBeenCalled()
    expect(proc.kill).toHaveBeenCalledTimes(1)
  })

  it('does nothing for null', () => {
    expect(() => stopCodayServer(null)).not.toThrow()
    expect(killSpy).not.toHaveBeenCalled()
  })

  it('on win32 kills the whole tree with taskkill /T /F, never the process group', () => {
    const proc = fakeProcess(4242)
    stopCodayServer(proc, 'win32')
    expect(execFile).toHaveBeenCalledWith(
      'taskkill',
      ['/pid', '4242', '/T', '/F'],
      { windowsHide: true },
      expect.any(Function)
    )
    expect(killSpy).not.toHaveBeenCalled()
    expect(proc.kill).not.toHaveBeenCalled()
  })

  it('on win32 is a no-op on a second call', () => {
    const proc = fakeProcess(4242)
    stopCodayServer(proc, 'win32')
    stopCodayServer(proc, 'win32')
    expect(execFile).toHaveBeenCalledTimes(1)
  })

  it('on win32 never throws when taskkill reports an error', () => {
    ;(execFile as unknown as jest.Mock).mockImplementation((_cmd, _args, _opts, cb) => {
      cb(Object.assign(new Error('not found'), { code: 128 }))
    })
    const proc = fakeProcess(4242)
    expect(() => stopCodayServer(proc, 'win32')).not.toThrow()
  })

  it('on win32 falls back to kill() when there is no pid', () => {
    const proc = fakeProcess(undefined)
    stopCodayServer(proc, 'win32')
    expect(execFile).not.toHaveBeenCalled()
    expect(proc.kill).toHaveBeenCalledTimes(1)
  })
})
