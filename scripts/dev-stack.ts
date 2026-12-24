/**
 * `pnpm dev:stack up|down` — run a full dev Coday stack (AgentOS, Factory, Express server serving the built Angular client
 * and Factory cockpit) of the repository the command is run from, in ONE tmux session, next to the stacks of other
 * prefixes. Meant for agents: it picks a free port block, waits until every service answers, prints ONE JSON line on
 * stdout and exits; the stack keeps running.
 *
 * No Angular dev server runs (no hot reload): Nx tracks a running continuous task such as `client:serve` per clone by
 * task id, so two stacks of the same clone cannot both run it (the second only prints `Waiting for client:serve:development
 * in another nx process` and nothing listens). Express serves the apps built by `up`, like a packaged coday-web; after a
 * front change, relaunch `up` with the same prefix (the Nx cache keeps the build fast). For hot reload, use the IntelliJ
 * compound or `pnpm web:serve:dev`, on the first dev block.
 *
 *   tsx scripts/dev-stack.ts up   [--prefix <name>] [--ttl <dur>] [--no-build] [--fresh] [--start-timeout <dur>]
 *                                   [--agentos-data-dir <dir>]
 *   tsx scripts/dev-stack.ts down [--prefix <name>]
 *
 * A stack is identified by its PREFIX only (session `dev-<prefix>`, data in `<clone>/.coday-dev/stacks/<prefix>`); the
 * default prefix is the current git branch. The code that runs is the clone that holds this script. `up` for a prefix
 * that already runs takes it over, whatever clone it ran, and uses the data of this clone.
 * See docs/dev-stack.md.
 *
 * Progress goes to stderr (`[dev-stack] ...`), stdout only gets the final JSON line. Durations: `1h`, `90m`, `30s`, a
 * bare number of seconds, `0`. Defaults: ttl 1h (0 = never stops by itself), start timeout 3m.
 *
 * `--agentos-data-dir <dir>` runs the stack on an existing AgentOS database (AGENTOS_PERSISTENCE_DATA_DIR) instead of the
 * one of the stack root; only the database moves, and `--fresh` never deletes it.
 *
 * How a block is claimed: the session starts with a `supervisor` window that listens on the MARKER port of a block (the
 * last port of the block, used by no service). The first block whose marker it can take and whose role ports are all
 * free is the stack's. Two launchers racing for the same block cannot both win, and when the ttl expires the same window
 * runs `down` (STOP_COMMAND_JSON), so an abandoned stack cleans itself up. The first dev block is never taken: it stays
 * free for the IntelliJ compound and `pnpm web:serve:dev`. Every service then gets its port explicitly and stays strict.
 *
 * State (data, plugins, logs) lives in `<clone>/.coday-dev/stacks/<prefix>` (gitignored). Logs:
 * `<clone>/.coday-dev/stacks/<prefix>/logs/<service>.log`.
 */

import { execFileSync, spawnSync } from 'child_process'
import * as fs from 'fs'
import * as path from 'path'
import { fileURLToPath } from 'url'
// Leaf module: a relative import is the only way for this tooling project to share it (see web-local.ts).
// eslint-disable-next-line @nx/enforce-module-boundaries
import { isPortFree } from '../apps/server/src/lib/find-available-port'
// Same rule as the packaged runtime (Coday users and dev stacks): one JDK detection, `JAVA_HOME` trap included.
// eslint-disable-next-line @nx/enforce-module-boundaries
import { inspectJava, javaBinary } from '../apps/server/src/lib/runtime/java'
import { discoverPlugins, findBuiltJar, findDevDatasetJar } from './utils/built-jars'
import {
  createDevDatasetKeyTransport,
  disposeOnProcessEnd,
  recoverStaleKeyTransports,
  removeLegacyDevDatasetKeyFile,
  type DevDatasetKeyTransport,
} from './utils/dev-dataset-key'
import {
  agentBlocks,
  buildCommand,
  datasetEnabled,
  datasetMessage,
  defaultPrefix,
  DEV_DATASET_TARGET,
  descendants,
  freshTargets,
  isStackSession,
  logFile,
  markerPort,
  missingFrontBuilds,
  panePids,
  parseArgs,
  parsePsTable,
  readyChecks,
  REQUESTY_KEY_VARIABLE,
  requestyKeyMessage,
  rolePorts,
  sanitisePrefix,
  serviceCommands,
  serviceWindowArgs,
  sessionName,
  shellCommand,
  stackLayout,
  STACK_MARKER,
  stopCommand,
  summary,
  supervisorScript,
  usesDefaultAgentosData,
  waitForReadiness,
  windowState,
  type CliOptions,
  type DevDatasetLaunch,
  type HealthReading,
  type ReadinessOutcome,
  type StackLayout,
  type WindowState,
} from './utils/dev-stack-helpers'

const log = (message: string) => console.error(`[dev-stack] ${message}`)

/** The repository the stack runs: the clone that holds this script, like web-local.ts. Symlinks resolved. */
const repo = fs.realpathSync(path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..'))

const HELP = `dev-stack — run a full dev Coday stack in one tmux session, identified by its prefix

USAGE
  tsx scripts/dev-stack.ts up   [--prefix <name>] [--ttl <dur>] [--no-build] [--fresh] [--start-timeout <dur>]
                                [--agentos-data-dir <dir>]
  tsx scripts/dev-stack.ts down [--prefix <name>]

OPTIONS
  --prefix <name>        identity of the stack: session dev-<name>, data in <clone>/.coday-dev/stacks/<name> (default:
                         the current git branch). The same prefix takes over the stack that already runs under it.
  --ttl <dur>            stop the stack after this long (default 1h, 0 = never). 1h, 90m, 30s or seconds
  --no-build             reuse the JARs and the front apps already built (default: build them, one Nx call:
                         pnpm nx run-many -t build-first-run-jars build build-dev-dataset -p web client factory-cockpit)
  --fresh                delete the data and logs of the prefix before starting (an AgentOS database given with
                         --agentos-data-dir is kept)
  --start-timeout <dur>  give up waiting for readiness after this long (default 3m)
  --agentos-data-dir <dir>  run on this AgentOS database (a copy, say) instead of the one of the stack. The database must
                         not be open by another AgentOS (Neo4j locks its store). Only the database: files stay in the stack.
                         The dev dataset is then off (nothing is added to an existing database).

ENVIRONMENT
  CODAY_DEV_REQUESTY_API_KEY  the Requesty key of the dev dataset, used only when the requesty provider has to be created
                         (an existing provider keeps its key). Not set: that creation is skipped. Never printed, never on a
                         command line: it goes through a private temporary file removed once AgentOS has read it.

OUTPUT
  stderr: progress lines prefixed [dev-stack]. stdout: ONE JSON line (url, cockpitUrl, ports, session, prefix, repo,
  dataDir, agentosData, dataset, windows, logs, expiresAt, stop). status is ready or failed (the session is then left running
  for diagnosis; the ttl cleans it).

NOTES
  No Angular dev server: Express serves the built apps (no hot reload). After a front change, run up again with the
  same prefix. Nx runs a continuous task once per clone, which is why two stacks could not both run client:serve.
`

const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms))

/**
 * The final JSON line is the ONLY thing written to stdout. Written synchronously: `process.exit` right after must not
 * cut a line a caller is reading from a pipe.
 */
function print(result: Record<string, unknown>): void {
  fs.writeSync(1, `${JSON.stringify(result)}\n`)
}

function failWith(error: string, extra: Record<string, unknown> = {}): never {
  log(`FAILED: ${error}`)
  print({ status: 'failed', ...extra, error })
  process.exit(1)
}

// --- tmux ------------------------------------------------------------------------------------------------------------

interface TmuxResult {
  ok: boolean
  stdout: string
}

/** `unset TMUX`: a nested call (from a Coday tool, itself in tmux) must still create a top-level session. */
function tmux(args: string[]): TmuxResult {
  const env = { ...process.env }
  delete env['TMUX']
  const result = spawnSync('tmux', args, { encoding: 'utf8', env, stdio: ['ignore', 'pipe', 'pipe'] })
  return { ok: result.status === 0, stdout: result.stdout ?? '' }
}

/** `=` asks tmux for an exact name: without it `dev-a` would match a session called `dev-ab`. */
const sessionExists = (session: string): boolean => tmux(['has-session', '-t', `=${session}`]).ok

/** True for a session this launcher created (it carries the marker set at block reservation). */
const isOurStack = (session: string): boolean =>
  isStackSession(tmux(['show-environment', '-t', `=${session}`, STACK_MARKER]).stdout)

/** Only for a session that holds nothing but its supervisor (block reservation): a stack goes through `stopSession`. */
const killSession = (session: string): void => void tmux(['kill-session', '-t', `=${session}`])

function paneState(session: string, window: string): WindowState {
  const panes = tmux(['list-panes', '-t', `${session}:${window}`, '-F', '#{pane_dead}'])
  return windowState(panes.ok, panes.stdout)
}

function isAlive(pid: number): boolean {
  try {
    process.kill(pid, 0)
    return true
  } catch (error) {
    // EPERM: the process exists but is not ours to signal.
    return (error as NodeJS.ErrnoException).code === 'EPERM'
  }
}

/** A process that vanished meanwhile (ESRCH), or that we may not signal, must not stop the others from being stopped. */
function signal(pid: number, name: NodeJS.Signals): void {
  try {
    process.kill(pid, name)
  } catch {
    // nothing to do: either already gone or not ours
  }
}

/**
 * Time the processes of a stack get to exit after SIGTERM before SIGKILL. Long on purpose: the embedded Neo4j can take
 * a while to close its store, and a SIGKILL during that shutdown risks damaging the database of the stack.
 */
const STOP_GRACE_MS = 30_000

/**
 * THE way to stop a stack (`down`, the ttl, the `stop` of the JSON). `tmux kill-session` alone only hangs up the pane
 * terminals: descendants in other process groups (JVMs, tsx child processes) survive and keep
 * their ports and the Neo4j store lock. So the process tree under every service pane is stopped first (SIGTERM, then
 * SIGKILL after STOP_GRACE_MS, 30 s), then the session, which also ends the supervisor.
 *
 * A process re-parented to init (e.g. the Nx daemon, shared on purpose between workspaces) is not a descendant any
 * more and is left alone.
 */
async function stopSession(session: string): Promise<void> {
  const panes = tmux(['list-panes', '-s', '-t', `=${session}`, '-F', '#{window_name} #{pane_pid}'])
  const ps = spawnSync('ps', ['-A', '-o', 'pid=,ppid='], { encoding: 'utf8' })
  // The supervisor is left to kill-session: it may be the parent of the very `down` that runs this (ttl).
  const roots = panePids(panes.stdout, 'supervisor')
  const pids = descendants(parsePsTable(ps.stdout ?? ''), roots).filter((pid) => pid !== process.pid)
  for (const pid of pids) signal(pid, 'SIGTERM')
  let survivors = pids.filter(isAlive)
  for (let waited = 0; survivors.length > 0 && waited < STOP_GRACE_MS; waited += 250) {
    await sleep(250)
    survivors = survivors.filter(isAlive)
  }
  for (const pid of survivors) signal(pid, 'SIGKILL')
  killSession(session)
  log(`${pids.length} process(es) stopped, ${survivors.length} needed SIGKILL`)
}

// --- preflight -------------------------------------------------------------------------------------------------------

/** Output of `git <args>` run in `cwd`, undefined when git fails (not a repository, no git, unborn branch). */
function git(cwd: string, args: string[]): string | undefined {
  try {
    return execFileSync('git', args, { cwd, encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] }).trim()
  } catch {
    return undefined
  }
}

/** The identity of the stack: `--prefix`, else the current branch of `repo`. Says on stderr which one and why. */
function resolvePrefix(option: string | undefined): string {
  if (option !== undefined) {
    const prefix = sanitisePrefix(option)
    log(`prefix ${prefix} (from --prefix)`)
    return prefix
  }
  const branch = git(repo, ['rev-parse', '--abbrev-ref', 'HEAD'])
  const prefix = defaultPrefix(branch)
  if (prefix === undefined) {
    return failWith(
      'No prefix: no git branch to take it from (detached HEAD, or not a git repository). Pass --prefix <name>.'
    )
  }
  log(`prefix ${prefix} (no --prefix: current branch ${branch})`)
  return prefix
}

function requireTmux(): void {
  if (!tmux(['-V']).ok) failWith('tmux is required (not found or not working). Install it, e.g. `brew install tmux`.')
}

/**
 * The java binary to run AgentOS and Factory (25 or newer), detected by the same module as the packaged runtime.
 * `JAVA_HOME` often points at an older JDK on a dev machine while a JDK 25 is installed: the Gradle build finds it
 * through its toolchains whatever `JAVA_HOME` says, so the run must not be stricter than the build. When a usable JDK
 * hides behind `JAVA_HOME` (the PATH, or the macOS lookup) we use it and say so; we only fail when there is none.
 */
function requireJava(): string {
  const status = inspectJava()
  if (status.state === 'ok') return javaBinary(process.env)
  if (status.alternative) {
    const { home, version } = status.alternative
    const java = home ? path.join(home, 'bin', 'java') : 'java'
    log(`using ${version} (${java}): JAVA_HOME points at an older JDK`)
    return java
  }
  return failWith(status.hint)
}

/**
 * Take over the stack of this prefix, whatever clone it runs: stop it (the whole process tree). Only a session
 * that carries our marker is stopped: any other session of that name is left untouched.
 */
async function takeOver(session: string): Promise<void> {
  if (!sessionExists(session)) return
  if (!isOurStack(session)) {
    failWith(
      `tmux session ${session} exists but was not started by dev-stack: left untouched. Choose another --prefix.`
    )
  }
  log(`session ${session} already runs: taking it over, stopping it first`)
  await stopSession(session)
}

/** `--fresh`: the data of both services and the logs of the prefix, deleted and listed. A targeted AgentOS database is kept. */
function resetData(layout: StackLayout): void {
  if (!usesDefaultAgentosData(layout)) log(`--fresh: keeping the targeted AgentOS database ${layout.agentosData}`)
  for (const target of freshTargets(layout)) {
    log(`--fresh: deleting ${target}`)
    fs.rmSync(target, { recursive: true, force: true })
  }
}

// --- build and JARs --------------------------------------------------------------------------------------------------

function build(dataset: boolean): void {
  const argv = buildCommand(dataset)
  log(`building the JARs and the front apps: ${argv.join(' ')}`)
  const result = spawnSync(argv[0] as string, argv.slice(1), {
    cwd: repo,
    stdio: ['ignore', 2, 2],
  })
  if (result.status !== 0) {
    failWith(`build failed (exit ${result.status ?? 'unknown'}), see the output above.`, { failedService: 'build' })
  }
}

/** `--no-build` needs the front apps built before: Express serves them from their dist. */
function requireFrontBuilds(): void {
  const missing = missingFrontBuilds(repo, fs.existsSync)
  if (missing.length > 0) {
    failWith(
      `--no-build: front build missing (${missing.join(', ')}). Run without --no-build, or: pnpm nx run-many -t build -p client factory-cockpit`,
      { failedService: 'build' }
    )
  }
}

/**
 * The dev dataset JAR, or undefined when the dataset is off. `--no-build` cannot build it: it fails, naming the target.
 * The key is NOT handled here: see `openKeyTransport`.
 */
function resolveDataset(options: CliOptions): { jar: string } | undefined {
  log(datasetMessage(options))
  if (!datasetEnabled(options)) return undefined
  const jar = findDevDatasetJar(repo)
  if (jar === undefined) {
    return failWith(`dev dataset JAR missing. Run without --no-build, or: pnpm nx run web:${DEV_DATASET_TARGET}`, {
      failedService: 'build',
    })
  }
  return { jar }
}

/**
 * Hands the Requesty key of the caller to AgentOS for ONE startup, announced (set or not) and never printed: a private
 * temporary directory outside the checkout and a file in it (see dev-dataset-key.ts), whose PATH alone reaches the window.
 * Stale directories of launchers that were killed are recovered first; a launcher that still runs is left alone.
 * The transport is removed when this launcher ends, by whatever path (`exit`, SIGINT / SIGTERM / SIGHUP), and as soon as
 * AgentOS has read it (see `up`). Undefined when the caller has no key.
 */
function openKeyTransport(): { transport: DevDatasetKeyTransport; release: () => void } | undefined {
  try {
    const recovered = recoverStaleKeyTransports({ isAlive })
    if (recovered.length > 0) log(`removed ${recovered.length} key file(s) left by an earlier launch that was killed`)
  } catch (error) {
    log(`could not look for stale key files (${error instanceof Error ? error.message : String(error)})`)
  }
  const key = process.env[REQUESTY_KEY_VARIABLE]?.trim()
  log(requestyKeyMessage(key !== undefined && key !== ''))
  if (key === undefined || key === '') return undefined
  try {
    const transport = createDevDatasetKeyTransport(key, { repo })
    return { transport, release: disposeOnProcessEnd(transport) }
  } catch (error) {
    // The message never holds the key (see createDevDatasetKeyTransport).
    const reason = error instanceof Error ? error.message : String(error)
    return failWith(`cannot hand the Requesty key to AgentOS safely: ${reason}`)
  }
}

/** The plugins directories only hold what was just built: emptied, then filled with the JARs under their own name. */
function placePlugins(layout: StackLayout): void {
  for (const [kind, dir] of [
    ['agentos', layout.agentosPlugins],
    ['factory', layout.factoryPlugins],
  ] as const) {
    fs.rmSync(dir, { recursive: true, force: true })
    fs.mkdirSync(dir, { recursive: true })
    const plugins = discoverPlugins(repo, kind)
    for (const artifactId of plugins) {
      const jar = findBuiltJar(repo, kind, artifactId)
      fs.copyFileSync(jar, path.join(dir, path.basename(jar)))
    }
    log(`${kind}: ${plugins.length} plugin JAR(s) placed in ${dir}`)
  }
}

// --- block reservation -----------------------------------------------------------------------------------------------

/** Wait (up to ~5 s) for the supervisor of `session` to say `reserved`; false when it died, i.e. the marker is taken. */
async function supervisorReserved(session: string): Promise<boolean> {
  for (let i = 0; i < 50; i++) {
    if (tmux(['capture-pane', '-p', '-t', `${session}:supervisor`]).stdout.includes('reserved')) return true
    if (!sessionExists(session) || paneState(session, 'supervisor') !== 'alive') return false
    await sleep(100)
  }
  return false
}

/**
 * Reserve the first usable block and leave the session created, with the supervisor as its first window. `stop` is the
 * argv the supervisor runs when the ttl expires.
 */
async function reserveBlock(session: string, ttlSeconds: number, stop: string[]): Promise<number> {
  for (const base of agentBlocks()) {
    const command = shellCommand(
      {
        cwd: repo,
        env: {
          MARKER_PORT: String(markerPort(base)),
          TTL_SECONDS: String(ttlSeconds),
          STOP_COMMAND_JSON: JSON.stringify(stop),
          STOP_CWD: repo,
        },
        argv: [process.execPath, '-e', supervisorScript()],
      },
      process.env
    )
    const created = tmux(['new-session', '-d', '-s', session, '-n', 'supervisor', '-x', '200', '-y', '50', command])
    if (!created.ok) failWith(`could not create the tmux session ${session}.`)
    if (!(await supervisorReserved(session))) {
      log(`block ${base}: marker port ${markerPort(base)} is taken, trying the next one`)
      killSession(session)
      continue
    }
    const taken: number[] = []
    for (const port of rolePorts(base)) if (!(await isPortFree(port))) taken.push(port)
    if (taken.length > 0) {
      log(`block ${base}: port(s) ${taken.join(', ')} taken, trying the next one`)
      killSession(session)
      continue
    }
    tmux(['set-environment', '-t', session, STACK_MARKER, '1'])
    tmux(['set-environment', '-t', session, 'CODAY_DEV_BLOCK', String(base)])
    return base
  }
  return failWith(`no free port block among ${agentBlocks().join(', ')}: stop another dev stack first.`)
}

// --- readiness -------------------------------------------------------------------------------------------------------

async function isUp(url: string): Promise<boolean> {
  try {
    const res = await fetch(url, { signal: AbortSignal.timeout(1500) })
    void res.body?.cancel()
    return res.ok
  } catch {
    return false
  }
}

/** ONE request to the health of AgentOS: its 2xx status and its body, undefined when it does not answer. */
async function readHealth(url: string): Promise<HealthReading | undefined> {
  try {
    const res = await fetch(url, { signal: AbortSignal.timeout(1500) })
    return { ok: res.ok, body: await res.text() }
  } catch {
    return undefined
  }
}

/**
 * The loop is `waitForReadiness` (dev-stack-helpers.ts, tested with injected effects): a ready stack answers on every
 * check and, with the dataset, AgentOS is UP with `devDataset` UP. `onAgentosConfigRead` fires once AgentOS reports its
 * dataset component, i.e. once its configuration (the key file) has been read.
 */
function waitReady(
  session: string,
  base: number,
  timeoutSeconds: number,
  datasetRequested: boolean,
  agentosLog: string,
  onAgentosConfigRead: () => void
): Promise<ReadinessOutcome> {
  return waitForReadiness(
    {
      checks: readyChecks(base),
      isUp,
      readHealth,
      windowAlive: (window) => paneState(session, window) === 'alive',
      sleep,
      now: Date.now,
      log,
      onAgentosConfigRead,
    },
    { timeoutSeconds, datasetRequested, agentosLog }
  )
}

// --- commands --------------------------------------------------------------------------------------------------------

async function up(options: CliOptions): Promise<void> {
  requireTmux()
  const java = requireJava()
  const prefix = resolvePrefix(options.prefix)
  const session = sessionName(prefix)
  const agentosData = options.agentosDataDir === undefined ? undefined : path.resolve(options.agentosDataDir)
  const layout = stackLayout(repo, prefix, { agentosData })
  log(`repository ${repo}, session ${session}, data ${layout.root}`)
  if (agentosData !== undefined) log(`AgentOS database: ${agentosData} (--agentos-data-dir)`)

  await takeOver(session)
  if (options.fresh) resetData(layout)
  // The file an earlier version of the launcher kept in the stack root: removed whether or not the dataset is on.
  try {
    if (removeLegacyDevDatasetKeyFile(layout.root))
      log('removed the key file an earlier launcher left in the stack root')
  } catch (error) {
    const reason = error instanceof Error ? error.message : String(error)
    log(`WARNING: could not remove the legacy key file of the stack root (${reason}): remove it by hand`)
  }
  const dataset = datasetEnabled(options)
  if (options.build) build(dataset)
  else {
    log('--no-build: using the JARs and the front apps already built')
    requireFrontBuilds()
  }

  let agentosJar: string
  let factoryJar: string
  try {
    agentosJar = findBuiltJar(repo, 'agentos', 'agentos-service')
    factoryJar = findBuiltJar(repo, 'factory', 'factory-service')
    placePlugins(layout)
  } catch (error) {
    return failWith(error instanceof Error ? error.message : String(error), { failedService: 'build' })
  }
  const datasetJar = resolveDataset(options)

  // From here the key (if any) exists on disk: whatever ends this launcher, the `finally` below, the exit handlers and
  // the signal handlers remove it. Only a SIGKILL or a crash leaves it, to be recovered by the next launch.
  const keyTransport = datasetJar === undefined ? undefined : openKeyTransport()
  let outcome: ReadinessOutcome
  let base: number
  try {
    base = await reserveBlock(session, options.ttlSeconds, stopCommand(prefix))
    log(`block ${base} reserved (marker port ${markerPort(base)})`)

    const datasetLaunch: DevDatasetLaunch | undefined =
      datasetJar === undefined
        ? undefined
        : { ...datasetJar, ...(keyTransport ? { keyFile: keyTransport.transport.file } : {}) }
    fs.mkdirSync(layout.logsDir, { recursive: true })
    for (const command of serviceCommands({
      repo,
      base,
      layout,
      agentosJar,
      factoryJar,
      java,
      dataset: datasetLaunch,
    })) {
      const file = logFile(layout, command.window)
      fs.writeFileSync(file, '')
      // One tmux call creates the window, keeps its pane on exit and pipes its output to the log: a service that dies
      // at once still leaves its window, with its last output, for diagnosis.
      tmux(serviceWindowArgs(session, command, file, process.env))
      log(`${command.window} started`)
    }

    outcome = await waitReady(
      session,
      base,
      options.startTimeoutSeconds,
      datasetLaunch !== undefined,
      logFile(layout, 'agentos'),
      () => {
        if (keyTransport?.transport.dispose())
          log('AgentOS has read its configuration: the temporary key file is removed')
      }
    )
  } finally {
    if (keyTransport !== undefined) {
      if (!keyTransport.transport.dispose()) {
        log(`could not remove the temporary key directory ${keyTransport.transport.dir}: remove it by hand`)
      }
      keyTransport.release()
    }
  }
  const failed = outcome.failedService !== undefined
  print(
    summary({
      status: failed ? 'failed' : 'ready',
      base,
      session,
      prefix,
      repo,
      layout,
      // Applied, as AgentOS said it: not merely requested. Kept when another service failed afterwards.
      dataset: outcome.datasetApplied,
      ttlSeconds: options.ttlSeconds,
      now: new Date(),
      ...(outcome.failedService === undefined ? {} : { failedService: outcome.failedService }),
      ...(outcome.error === undefined ? {} : { error: outcome.error }),
    })
  )
  if (failed) {
    log(
      `FAILED: ${outcome.error}. The session is left running: tmux capture-pane -p -t ${session}:${outcome.failedService}`
    )
    process.exit(1)
  }
  log('stack ready')
}

async function down(options: CliOptions): Promise<void> {
  requireTmux()
  const prefix = resolvePrefix(options.prefix)
  const session = sessionName(prefix)
  if (!sessionExists(session)) {
    print({ status: 'absent', session, prefix })
    return
  }
  if (!isOurStack(session)) {
    failWith(`tmux session ${session} was not started by dev-stack: not stopped.`)
  }
  await stopSession(session)
  log(`session ${session} stopped`)
  print({ status: 'stopped', session, prefix })
}

async function main(): Promise<void> {
  let options: CliOptions
  try {
    options = parseArgs(process.argv.slice(2))
  } catch (error) {
    console.error(HELP)
    return failWith(error instanceof Error ? error.message : String(error))
  }
  if (options.command === 'help') console.error(HELP)
  else if (options.command === 'up') await up(options)
  else await down(options)
}

main().catch((error) => failWith(error instanceof Error ? error.message : String(error)))
