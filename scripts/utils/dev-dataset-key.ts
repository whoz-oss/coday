/**
 * How the Requesty key of the dev dataset reaches AgentOS (#2292). Its own module: `dev-stack-helpers.ts` stays free of
 * side effects, and `built-jars.ts` is about JARs.
 *
 * Why a file: a service window is started by `tmux new-window '<shell string>'`, and everything in that string (the
 * environment given to `env -i`, the arguments) is visible in the tmux argv, in the shell's `-c` and in
 * `pane_start_command`, hence in `ps`. A value in the environment of a window is therefore not secret. The key goes to
 * a file instead, and the window only carries the PATH of that file, as a Spring Boot additional config location.
 *
 * The file lives for one startup only, and never in the checkout nor in the stack root:
 * - a private directory made by `mkdtemp` in the temporary directory (mode 0700, name `coday-dev-dataset-<pid>-<random>`),
 * - one properties file in it, created exclusively (`wx`) with mode 0600,
 * - removed once AgentOS has read it, and in every case the launcher ends (success, error, timeout, `process.exit`,
 *   SIGINT / SIGTERM / SIGHUP). SIGKILL and a crash cannot run any code: the next launch removes what is left, see
 *   {@link recoverStaleKeyTransports}.
 *
 * The key is in plaintext in that file for the duration of the startup, and in the Neo4j of the stack once the provider is
 * created (local mode runs with encryption NONE): a dev stack is a throwaway of the developer's machine, not a place for
 * a production key.
 */

import * as fs from 'fs'
import * as os from 'os'
import * as path from 'path'

/** The file the first version of the launcher kept in the stack root. It is no longer written, only removed. */
export const legacyDevDatasetKeyFile = (stackRoot: string): string =>
  path.join(stackRoot, 'agentos', 'dev-dataset.properties')

/** The property `DevDatasetProperties.requestyApiKey` binds (`agentos.dev-dataset.requesty-api-key`). */
const KEY_PROPERTY = 'agentos.dev-dataset.requesty-api-key'

/**
 * One line of a `.properties` file. The value is escaped as the format asks, so that what AgentOS reads is exactly the
 * key: the backslash, the control characters, every character outside printable ASCII (Spring Boot reads a properties
 * file as ISO-8859-1, `\uXXXX` is what carries the others) and a leading space (otherwise trimmed).
 */
export function devDatasetKeyFileContent(key: string): string {
  const named: Record<string, string> = { '\\': '\\\\', '\n': '\\n', '\r': '\\r', '\t': '\\t', '\f': '\\f' }
  const value = Array.from(key, (char, index) => {
    const code = char.charCodeAt(0)
    const mapped = named[char]
    if (mapped !== undefined) return mapped
    if (char === ' ' && index === 0) return '\\ '
    if (char.length > 1 || code < 0x20 || code > 0x7e) {
      // `char` may be a surrogate pair: every UTF-16 unit is written, as `\uXXXX`.
      return Array.from(
        { length: char.length },
        (_, i) => `\\u${char.charCodeAt(i).toString(16).padStart(4, '0')}`
      ).join('')
    }
    return char
  }).join('')
  return `${KEY_PROPERTY}=${value}\n`
}

/** What the window gets: the file as an additional config location, optional so that a missing file is no error. */
export const additionalConfigLocation = (file: string): string => `optional:file:${file}`

/** Removes the file of the first version of the launcher, whether or not a key is given now. True when one was there. */
export function removeLegacyDevDatasetKeyFile(stackRoot: string): boolean {
  const file = legacyDevDatasetKeyFile(stackRoot)
  let stat: fs.Stats
  try {
    stat = fs.lstatSync(file)
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code === 'ENOENT') return false
    throw error
  }
  if (stat.isDirectory()) return false
  fs.rmSync(file, { force: true })
  return true
}

// --- the per-startup transport ---------------------------------------------------------------------------------------

const TRANSPORT_PREFIX = 'coday-dev-dataset-'
/** `mkdtemp` appends six characters of `[A-Za-z0-9]`. The group is the pid of the launcher that made the directory. */
const TRANSPORT_NAME = /^coday-dev-dataset-(\d+)-[A-Za-z0-9]{6}$/

/** A key handed to AgentOS for one startup. */
export interface DevDatasetKeyTransport {
  /** The private directory that holds the file. */
  readonly dir: string
  /** The properties file: what `SPRING_CONFIG_ADDITIONAL_LOCATION` points at. */
  readonly file: string
  /**
   * Removes the file and its directory. Idempotent and never throws (it runs from `exit` handlers). True when nothing is
   * left, false when the removal failed: the caller says so, the next launch retries.
   */
  dispose(): boolean
}

export interface DevDatasetKeyTransportOptions {
  /** The checkout: the transport is refused when the temporary directory is inside it. */
  repo: string
  /** Where the private directory is made. Default: the temporary directory of the OS. */
  tmpRoot?: string
  /** The pid written in the directory name. Default: this process. */
  pid?: number
}

const isInside = (parent: string, child: string): boolean => {
  const relative = path.relative(parent, child)
  return relative === '' || (relative !== '..' && !relative.startsWith(`..${path.sep}`) && !path.isAbsolute(relative))
}

/** Throws unless the directory and the file belong to this user and nobody else can read them. */
function assertPrivate(dir: string, file: string): void {
  const uid = typeof process.getuid === 'function' ? process.getuid() : undefined
  for (const [what, target] of [
    ['directory', dir],
    ['file', file],
  ] as const) {
    const stat = fs.lstatSync(target)
    if ((stat.mode & 0o077) !== 0 || (uid !== undefined && stat.uid !== uid) || stat.isSymbolicLink()) {
      throw new Error(
        `the private key ${what} ${target} is not private to this user (mode ${(stat.mode & 0o777).toString(8)})`
      )
    }
  }
}

/**
 * Writes the key to a new private file for ONE startup. Nothing is shared with another launch: a fresh `mkdtemp` directory
 * and an exclusive create, so a concurrent start has its own file and cannot be disturbed.
 *
 * Throws (without the key in the message) when the temporary directory is inside the checkout, when its path would be
 * split by Spring Boot's location syntax (`,` or `;`), when the key holds `${` (Spring would resolve it as a placeholder
 * and bind another value), or when the file cannot be made private. Nothing is left behind.
 */
export function createDevDatasetKeyTransport(
  key: string,
  options: DevDatasetKeyTransportOptions
): DevDatasetKeyTransport {
  if (key.includes('${')) {
    throw new Error(
      "the Requesty key holds '${', which Spring Boot would read as a placeholder: it cannot be handed over"
    )
  }
  const root = fs.realpathSync(options.tmpRoot ?? os.tmpdir())
  if (isInside(fs.realpathSync(options.repo), root)) {
    throw new Error(`the temporary directory ${root} is inside the checkout: set TMPDIR to a directory outside it`)
  }
  if (/[,;]/.test(root)) {
    throw new Error(
      `the temporary directory ${root} holds a ',' or ';', which Spring Boot reads as a list of locations: set TMPDIR to another one`
    )
  }
  const dir = fs.mkdtempSync(path.join(root, `${TRANSPORT_PREFIX}${options.pid ?? process.pid}-`))
  const file = path.join(dir, 'requesty-key.properties')
  const remove = (): void => {
    fs.rmSync(file, { force: true })
    fs.rmdirSync(dir)
  }
  try {
    fs.chmodSync(dir, 0o700)
    fs.writeFileSync(file, devDatasetKeyFileContent(key), { flag: 'wx', mode: 0o600 })
    assertPrivate(dir, file)
  } catch (error) {
    try {
      remove()
    } catch {
      // the original error is the one to report
    }
    throw error
  }
  let gone = false
  return {
    dir,
    file,
    dispose: () => {
      if (gone) return true
      try {
        remove()
        gone = true
      } catch {
        // reported by the false result
      }
      return gone
    },
  }
}

export interface StaleScanOptions {
  /** Whether a process is running (`process.kill(pid, 0)`). */
  isAlive: (pid: number) => boolean
  /** Where to look. Default: the temporary directory of the OS. */
  tmpRoot?: string
  /** Only directories of this user are touched. Default: the uid of this process (no check where there is none). */
  uid?: number
  /** A directory this old is stale even when its pid runs (pid reused). Default 24 h, far above any start timeout. */
  maxAgeMs?: number
  /** Epoch milliseconds, for tests. */
  now?: number
}

const STALE_AFTER_MS = 24 * 60 * 60 * 1000

/**
 * Removes the private directories that a launcher left behind (SIGKILL, crash, power loss). Run at the start of a launch.
 *
 * A directory is stale when it is a real directory (never a symlink) of this user, named like a transport, and its pid
 * does not run any more (or it is older than a day). A directory of a launcher that still runs, a concurrent start in
 * particular, is never touched. Anything else in the temporary directory is ignored.
 *
 * @returns the directories removed.
 */
export function recoverStaleKeyTransports(options: StaleScanOptions): string[] {
  const root = fs.realpathSync(options.tmpRoot ?? os.tmpdir())
  const uid = options.uid ?? (typeof process.getuid === 'function' ? process.getuid() : undefined)
  const now = options.now ?? Date.now()
  const removed: string[] = []
  for (const name of fs.readdirSync(root)) {
    const match = TRANSPORT_NAME.exec(name)
    if (match === null) continue
    const dir = path.join(root, name)
    try {
      const stat = fs.lstatSync(dir)
      if (!stat.isDirectory() || (uid !== undefined && stat.uid !== uid)) continue
      const running = options.isAlive(Number(match[1]))
      if (running && now - stat.mtimeMs <= (options.maxAgeMs ?? STALE_AFTER_MS)) continue
      fs.rmSync(path.join(dir, 'requesty-key.properties'), { force: true })
      fs.rmdirSync(dir)
      removed.push(dir)
    } catch {
      // removed by a concurrent launch, or not ours to remove: either way, nothing to report
    }
  }
  return removed
}

// --- the end of the launcher -----------------------------------------------------------------------------------------

/** What `disposeOnProcessEnd` needs of `process`: tests give an emitter. */
export type ProcessLike = Pick<NodeJS.Process, 'on' | 'off' | 'exit'>

const SIGNALS: ReadonlyArray<readonly [NodeJS.Signals, number]> = [
  ['SIGHUP', 1],
  ['SIGINT', 2],
  ['SIGTERM', 15],
]

/**
 * Makes sure `disposable` is disposed whenever the launcher ends: on `exit` (which every `process.exit`, an uncaught
 * exception and the end of the event loop go through) and on SIGHUP / SIGINT / SIGTERM, which then exit with the
 * conventional 128 + signal code. SIGKILL cannot be caught, see {@link recoverStaleKeyTransports}.
 *
 * @returns a function that removes the handlers, for when the launcher goes on after disposing.
 */
export function disposeOnProcessEnd(disposable: { dispose(): unknown }, proc: ProcessLike = process): () => void {
  const onExit = (): void => void disposable.dispose()
  const handlers = SIGNALS.map(([signal, code]) => {
    const handler = (): void => {
      disposable.dispose()
      proc.exit(128 + code)
    }
    return [signal, handler] as const
  })
  proc.on('exit', onExit)
  for (const [signal, handler] of handlers) proc.on(signal, handler)
  return () => {
    proc.off('exit', onExit)
    for (const [signal, handler] of handlers) proc.off(signal, handler)
  }
}
