import type { ChildProcess } from 'child_process'
import { log } from './logger'

const { spawn, execFile } = require('child_process') as typeof import('child_process')

/** Processes that already received the stop signal (guards against double stop calls). */
const stoppedProcesses = new WeakSet<ChildProcess>()

export interface ServerConfig {
  /** Human-readable app name used in error messages */
  appName: string
  /** Fixed port to listen on */
  port: string
  /** Resolved path to the launcher binary (pnpm or npx) */
  command: string
  /** Arguments after the launcher itself (e.g. ['dlx', '@whoz-oss/coday-web@1.2.3']) */
  serverArgs: string[]
  /** Working directory for the launcher process (use app.getPath('temp')) */
  cwd: string
  /** Environment variables for the child process */
  env: NodeJS.ProcessEnv
  /** Target platform, only used to choose the spawn options (default: process.platform) */
  platform?: NodeJS.Platform
}

export interface SpawnSpec {
  command: string
  args: string[]
  options: { shell: boolean; detached: boolean; windowsHide: boolean }
}

/**
 * How to spawn the launcher on the given platform.
 *
 * POSIX: no shell, detached so the child leads its own process group (stopped as a group).
 * Windows: `pnpm` / `npx` are `.cmd` files, which Node refuses to spawn without a shell (EINVAL since
 * CVE-2024-27980), so a shell is used and the command is quoted because Node joins it unquoted into
 * `cmd.exe /d /s /c "..."` and `C:\Program Files\...` contains a space. The arguments are controlled by
 * the app (`dlx`, `--yes`, `@whoz-oss/coday-web@<version>`), no user input reaches the shell. Not
 * detached: a detached child gets its own console window on Windows.
 */
export function buildSpawnSpec(
  command: string,
  args: string[],
  platform: NodeJS.Platform = process.platform
): SpawnSpec {
  if (platform === 'win32') {
    return { command: `"${command}"`, args, options: { shell: true, detached: false, windowsHide: true } }
  }
  return { command, args, options: { shell: false, detached: true, windowsHide: true } }
}

/**
 * Spawn the Coday web server via pnpm dlx or npx.
 * On POSIX the process is started in its own process group, on Windows the whole tree is killed by pid,
 * so that the whole tree (launcher, server, AgentOS and Factory JVMs) can be stopped together by
 * {@link stopCodayServer}.
 * Resolves once the server prints its "Server is running on" line.
 * Rejects on process error, unexpected exit, or PORT_IN_USE.
 */
export async function startCodayServer(
  config: ServerConfig
): Promise<{ serverUrl: string; serverProcess: ChildProcess }> {
  const { appName, port, command, serverArgs, cwd, env: baseEnv, platform = process.platform } = config

  const env = { ...baseEnv, PORT: port }
  log('INFO', `Starting ${appName} server on port ${port}...`)
  log('INFO', 'Spawning:', command, serverArgs.join(' '))

  const spec = buildSpawnSpec(command, serverArgs, platform)
  const serverProcess = spawn(spec.command, spec.args, {
    stdio: ['ignore', 'pipe', 'pipe'],
    env,
    cwd,
    ...spec.options,
  })

  return new Promise<{ serverUrl: string; serverProcess: ChildProcess }>((resolve, reject) => {
    let serverReady = false
    let settled = false
    let detectedUrl = ''

    const settle = (fn: () => void) => {
      if (!settled) {
        settled = true
        fn()
      }
    }

    if (serverProcess.stdout) {
      serverProcess.stdout.on('data', (data: Buffer) => {
        const output = data.toString()
        log('INFO', '[Server]:', output)

        const match = output.match(/Server is running on (http:\/\/localhost:\d+)/)
        if (match) {
          detectedUrl = match[1]!
          log('INFO', 'Detected server URL:', detectedUrl)
          if (!serverReady) {
            serverReady = true
            // Give the server a moment to fully initialize
            setTimeout(() => settle(() => resolve({ serverUrl: detectedUrl, serverProcess })), 500)
          }
        }
      })
    }

    if (serverProcess.stderr) {
      serverProcess.stderr.on('data', (data: Buffer) => {
        const text = data.toString()
        log('ERROR', '[Server Error]:', text)

        if (text.includes('PORT_IN_USE:')) {
          const portMatch = text.match(/PORT_IN_USE:.*?(Port \d+ is already in use[^\n]*)/)
          const detail = portMatch ? portMatch[1] : `Port ${port} is already in use.`
          const portError: any = new Error(
            `${detail}\n\nPlease close any other application using this port and restart ${appName}.`
          )
          portError.userFacing = true
          settle(() => reject(portError))
        }
      })
    }

    serverProcess.on('error', (error: Error) => {
      log('ERROR', 'Failed to start server:', error)
      const wrappedError: any = new Error(`Failed to start ${appName} server: ${error.message}`)
      wrappedError.userFacing = true
      settle(() => reject(wrappedError))
    })

    serverProcess.on('exit', (code: number | null) => {
      log('INFO', 'Server process exited with code:', code)
      if (!serverReady) {
        const error: any = new Error(`Server process exited unexpectedly with code ${code}.\n\nCheck logs for details.`)
        error.userFacing = true
        settle(() => reject(error))
      }
    })
  })
}

/**
 * Stop the server process and everything it started.
 *
 * `pnpm dlx` / `npx` start the real node server as a child, which itself spawns the AgentOS and
 * Factory JVMs: killing only the direct child would orphan them. The server was spawned in its own
 * process group on POSIX, so SIGTERM is sent to the whole group (the server stops its JVMs on SIGTERM).
 * On Windows there are no process groups: `taskkill /T /F` kills the whole tree (launcher, node, JVMs).
 * No-op when the process is null or already stopped.
 */
export function stopCodayServer(
  serverProcess: ChildProcess | null,
  platform: NodeJS.Platform = process.platform
): void {
  if (!serverProcess) return
  if (serverProcess.exitCode !== null || serverProcess.killed || stoppedProcesses.has(serverProcess)) return

  log('INFO', 'Stopping server...')
  const pid = serverProcess.pid
  if (pid !== undefined && platform === 'win32') {
    stoppedProcesses.add(serverProcess)
    try {
      execFile('taskkill', ['/pid', String(pid), '/T', '/F'], { windowsHide: true }, (error) => {
        // Exit code 128: the process is already gone, which is fine
        if (error && (error as { code?: unknown }).code !== 128) {
          log('ERROR', 'Failed to stop server process tree:', error)
        }
      })
    } catch (error) {
      log('ERROR', 'Failed to run taskkill:', error)
      serverProcess.kill()
    }
    return
  }
  if (pid !== undefined) {
    try {
      process.kill(-pid, 'SIGTERM')
      // A second call (before-quit + window-all-closed) must be a no-op
      stoppedProcesses.add(serverProcess)
    } catch (error) {
      if ((error as NodeJS.ErrnoException).code !== 'ESRCH') {
        log('ERROR', 'Failed to stop server process group:', error)
        serverProcess.kill()
      }
    }
    return
  }
  serverProcess.kill()
}

/**
 * Check whether the server at the given URL is responding on /api/health.
 */
export async function isServerResponsive(serverUrl: string | null): Promise<boolean> {
  if (!serverUrl) return false
  try {
    const http = require('http') as typeof import('http')
    const url = new URL(serverUrl)
    return new Promise<boolean>((resolve) => {
      const req = http.get({ hostname: url.hostname, port: url.port, path: '/api/health', timeout: 2000 }, (res) => {
        resolve(res.statusCode === 200 || res.statusCode === 404)
      })
      req.on('error', () => resolve(false))
      req.on('timeout', () => {
        req.destroy()
        resolve(false)
      })
    })
  } catch (error) {
    log('ERROR', 'Error checking server responsiveness:', error)
    return false
  }
}
