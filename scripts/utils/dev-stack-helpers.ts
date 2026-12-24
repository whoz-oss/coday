/**
 * Pure helpers of the dev-stack launcher (scripts/dev-stack.ts). Kept free of `import.meta` and of any side effect so
 * they can be unit-tested (scripts specs are compiled as CommonJS, see web-local-helpers.ts).
 *
 * Every port is derived from the port scheme (apps/server/src/lib/runtime/port-scheme.json): no port number is written
 * here.
 */

import * as path from 'path'
import { additionalConfigLocation } from './dev-dataset-key'
// Leaf module (imports only port-scheme.json): a relative import is the only way for this tooling project to share it,
// hence the exception to the module boundaries rule.
// eslint-disable-next-line @nx/enforce-module-boundaries
import { candidateBases, PORT_BLOCK_SIZE, portsFor } from '../../apps/server/src/lib/runtime/port-scheme'

// Written as products: the port-literal guard (port-scheme-consistency.spec.ts) flags any 3xxx-5xxx number in code.
const SECONDS_PER_MINUTE = 60
const SECONDS_PER_HOUR = 60 * SECONDS_PER_MINUTE

export const DEFAULT_TTL_SECONDS = SECONDS_PER_HOUR
export const DEFAULT_START_TIMEOUT_SECONDS = 3 * SECONDS_PER_MINUTE

export const SESSION_PREFIX = 'dev-'
const FALLBACK_NAME = 'coday-dev'
const MAX_NAME_LENGTH = 40

/**
 * The prefix is the identity of a stack: its tmux session is `dev-<prefix>` and its data live in
 * `<repo>/.coday-dev/stacks/<prefix>`.
 * Reduced to what tmux, a shell command line and a directory name take without surprise (tmux also rewrites `.` and
 * `:` in session names; a `/` of a branch name becomes `-`). Idempotent: a sanitised prefix is returned unchanged, so
 * the prefix printed in the JSON, replayed by `stop`, names the same stack again.
 */
export function sanitisePrefix(raw: string): string {
  const sanitised = raw
    .toLowerCase()
    .replace(/[^a-z0-9_-]/g, '-')
    .replace(/-{2,}/g, '-')
    .replace(/^-+|-+$/g, '')
    .slice(0, MAX_NAME_LENGTH)
    .replace(/-+$/g, '')
  return sanitised || FALLBACK_NAME
}

/** tmux session of the stack of `prefix`. */
export const sessionName = (prefix: string): string => `${SESSION_PREFIX}${sanitisePrefix(prefix)}`

/**
 * Prefix to use when `--prefix` is absent: the current git branch, sanitised. Undefined when there is no usable branch
 * (no git, unborn branch, detached HEAD, which `git rev-parse --abbrev-ref HEAD` prints as `HEAD`): the caller then asks
 * for an explicit `--prefix`.
 */
export function defaultPrefix(branch: string | undefined): string | undefined {
  const name = branch?.trim()
  return name === undefined || name === '' || name === 'HEAD' ? undefined : sanitisePrefix(name)
}

/**
 * The blocks agents may take: the dev blocks minus the first one, which stays free for the IntelliJ compound and
 * `pnpm web:serve:dev` (their ports are written in config files that cannot follow a move).
 */
export function agentBlocks(): number[] {
  return candidateBases('dev').slice(1)
}

/**
 * Port a stack holds to reserve its block: the last port of the block, which no service uses. Whoever listens on it
 * owns the block, so two launchers racing for the same block cannot both win.
 */
export function markerPort(base: number): number {
  return base + PORT_BLOCK_SIZE - 1
}

/** Every port a service of the block listens on (the marker port is not one of them). */
export function rolePorts(base: number): number[] {
  return Object.values(portsFor(base))
}

/** Value of `name` in the output of `tmux show-environment` (`NAME=value`), undefined when unset or removed (`-NAME`). */
export function parseTmuxEnvironment(output: string, name: string): string | undefined {
  const prefix = `${name}=`
  const line = output.split('\n').find((l) => l.startsWith(prefix))
  return line === undefined ? undefined : line.slice(prefix.length).trim()
}

/**
 * tmux environment variable set on the session of a stack when its block is reserved. `up` and `down` only ever stop a
 * session that carries it: a `dev-*` session someone else created is left untouched.
 */
export const STACK_MARKER = 'CODAY_DEV_STACK'

/** True when the output of `tmux show-environment -t <session> CODAY_DEV_STACK` says the session is a dev stack. */
export const isStackSession = (showEnvironmentOutput: string): boolean =>
  parseTmuxEnvironment(showEnvironmentOutput, STACK_MARKER) === '1'

export interface CliOptions {
  command: 'up' | 'down' | 'help'
  prefix?: string
  ttlSeconds: number
  startTimeoutSeconds: number
  build: boolean
  fresh: boolean
  /** `--agentos-data-dir`, as typed: the caller resolves it to an absolute path. */
  agentosDataDir?: string
}

/**
 * Arguments after the script name:
 * `up|down [--prefix n] [--ttl d] [--start-timeout d] [--no-build] [--fresh] [--agentos-data-dir dir]`.
 */
export function parseArgs(argv: string[]): CliOptions {
  const options: CliOptions = {
    command: 'help',
    ttlSeconds: DEFAULT_TTL_SECONDS,
    startTimeoutSeconds: DEFAULT_START_TIMEOUT_SECONDS,
    build: true,
    fresh: false,
  }
  const valueFlags = ['--prefix', '--ttl', '--start-timeout', '--agentos-data-dir']
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i] as string
    if (arg === '--help' || arg === '-h') return { ...options, command: 'help' }
    // `--flag=value` and `--flag value` are both accepted.
    const equals = arg.startsWith('--') ? arg.indexOf('=') : -1
    const flag = equals > 0 ? arg.slice(0, equals) : arg
    if (flag === '--no-build') {
      options.build = false
    } else if (flag === '--fresh') {
      options.fresh = true
    } else if (valueFlags.includes(flag)) {
      const value = equals > 0 ? arg.slice(equals + 1) : argv[++i]
      if (value === undefined || value === '') throw new Error(`${flag} needs a value`)
      if (flag === '--prefix') options.prefix = value
      else if (flag === '--agentos-data-dir') options.agentosDataDir = value
      else if (flag === '--ttl') options.ttlSeconds = parseDuration(value)
      else options.startTimeoutSeconds = parseDuration(value)
    } else if (arg.startsWith('-')) {
      throw new Error(`Unknown option '${arg}'`)
    } else if (options.command !== 'help') {
      throw new Error(`Unexpected argument '${arg}'`)
    } else if (arg === 'up' || arg === 'down') {
      options.command = arg
    } else {
      throw new Error(`Unknown command '${arg}' (expected up or down)`)
    }
  }
  return options
}

/** `2h`, `90m`, `30s`, `3600` (bare number = seconds), `0` -> seconds. */
export function parseDuration(value: string): number {
  const match = /^(\d+)([smh]?)$/.exec(value.trim())
  if (!match) {
    throw new Error(
      `Invalid duration '${value}': expected a number of seconds or a number followed by s, m or h (e.g. 90m, 2h, 0)`
    )
  }
  const unit = match[2]
  const factor = unit === 'h' ? SECONDS_PER_HOUR : unit === 'm' ? SECONDS_PER_MINUTE : 1
  return Number(match[1]) * factor
}

/** What a caller may point elsewhere than in the stack root. */
export interface StackLayoutOverrides {
  /** Absolute directory of the AgentOS database (`--agentos-data-dir`). The exchange stays in the stack root. */
  agentosData?: string
}

const defaultAgentosData = (root: string): string => path.join(root, 'agentos', 'data', 'database')

/** True when the AgentOS database is the one of the stack root, false when `--agentos-data-dir` targets another. */
export const usesDefaultAgentosData = (layout: StackLayout): boolean =>
  layout.agentosData === defaultAgentosData(layout.root)

export interface StackLayout {
  root: string
  agentosPlugins: string
  factoryPlugins: string
  agentosData: string
  agentosExchange: string
  factoryData: string
  logsDir: string
}

/**
 * Everything a stack writes lives under `<repo>/.coday-dev/stacks/<prefix>`: inside the clone that runs it (the
 * directory is gitignored, and goes away with the clone), one directory per prefix so two prefixes never share a Neo4j
 * store. The `stacks/` level keeps the stacks apart from what the IntelliJ compound writes directly in
 * `<repo>/.coday-dev` (agentos/data, factory/data, logs). It never touches `~/.coday`. The data directories are the
 * ones of apps/server/src/lib/runtime/paths.ts. The prefix is sanitised here too (a no-op for an already sanitised
 * one), so it can never escape `stacks/`.
 */
export function stackLayout(repo: string, prefix: string, overrides: StackLayoutOverrides = {}): StackLayout {
  const root = path.join(repo, '.coday-dev', 'stacks', sanitisePrefix(prefix))
  return {
    root,
    agentosPlugins: path.join(root, 'agentos', 'plugins'),
    factoryPlugins: path.join(root, 'factory', 'plugins'),
    agentosData: overrides.agentosData ?? defaultAgentosData(root),
    agentosExchange: path.join(root, 'agentos', 'data', 'exchange'),
    factoryData: path.join(root, 'factory', 'data', 'database'),
    logsDir: path.join(root, 'logs'),
  }
}

/**
 * What `--fresh` deletes: the data of both services and the logs. The plugins directories are rebuilt on every start.
 * An AgentOS database targeted with `--agentos-data-dir` is never deleted: only the exchange of the stack is, in its
 * place.
 */
export const freshTargets = (layout: StackLayout): string[] => [
  usesDefaultAgentosData(layout) ? path.join(layout.root, 'agentos', 'data') : layout.agentosExchange,
  path.join(layout.root, 'factory', 'data'),
  layout.logsDir,
]

export const logFile = (layout: StackLayout, service: string): string => path.join(layout.logsDir, `${service}.log`)

export interface ServiceCommand {
  window: string
  cwd: string
  env: Record<string, string>
  argv: string[]
}

export interface ServiceCommandsInput {
  /** The repository the stack runs: the clone that holds the `dev-stack` script. */
  repo: string
  base: number
  layout: StackLayout
  agentosJar: string
  factoryJar: string
  java: string
  /** The dev dataset to load next to the AgentOS boot JAR; absent when it is off. */
  dataset?: DevDatasetLaunch
}

export const WINDOWS = ['agentos', 'factory', 'server'] as const

/**
 * argv of the build step of `up` (cwd: the repository). ONE Nx invocation builds what a stack runs: the AgentOS and
 * Factory JARs (target `build-first-run-jars`, only the `web` project has it) and the two front apps (target `build`,
 * which `client` and `factory-cockpit` have and `web` has not), and, when the dev dataset is on, its JAR (target
 * `build-dev-dataset`, which `web` also has, as a noop that depends on the one of `agentos-service`: listing
 * `agentos-service` itself would run its inferred `build`, tests included). `run-many` skips a project that lacks a
 * target, so each project only runs the targets it owns.
 */
export const buildCommand = (dataset = true): string[] => [
  ...['pnpm', 'nx', 'run-many', '-t', 'build-first-run-jars', 'build', ...(dataset ? [DEV_DATASET_TARGET] : [])],
  ...['-p', 'web', 'client', 'factory-cockpit'],
]

/** The Nx target that builds the dev dataset JAR (see `agentos/agentos-service/project.json`). */
export const DEV_DATASET_TARGET = 'build-dev-dataset'

/** Name of the variable a caller sets to give the dev dataset its Requesty key. */
export const REQUESTY_KEY_VARIABLE = 'CODAY_DEV_REQUESTY_API_KEY'

/**
 * The ONE rule that activates the dev dataset (#2292): on by default, off as soon as an option targets an existing
 * database. The dataset only creates what is absent, but an existing database is someone's data: nothing is added to it.
 * Today the only such option is `--agentos-data-dir`.
 */
export const datasetEnabled = (options: Pick<CliOptions, 'agentosDataDir'>): boolean =>
  options.agentosDataDir === undefined

/** The line `up` prints about the dataset: whether it is on and, when it is not, why. */
export const datasetMessage = (options: Pick<CliOptions, 'agentosDataDir'>): string =>
  datasetEnabled(options)
    ? 'dev dataset: on (the Coday namespace on this repository, the requesty provider and its models)'
    : 'dev dataset: off (--agentos-data-dir targets an existing database, nothing is added to it)'

/**
 * What `up` says once about the key, never the key itself, nor where it is. The dataset is create-only: the key is only
 * used when the requesty provider does not exist yet, an existing provider keeps its own key.
 */
export const requestyKeyMessage = (keyIsSet: boolean): string =>
  keyIsSet
    ? `dev dataset: ${REQUESTY_KEY_VARIABLE} is set, it is used only if the requesty provider has to be created (an existing provider keeps its key); it travels in a private temporary file removed once AgentOS has read it`
    : `dev dataset: ${REQUESTY_KEY_VARIABLE} is not set, the creation of the requesty provider and its models is skipped (an existing provider is left as it is)`

/** The error `up` gives when the dataset failed: names the dataset, its reason and the log to read. */
export const datasetFailureMessage = (reason: string, logPath: string): string =>
  `dev dataset failed (${reason}): see the [DevDataset] lines of ${logPath}`

/** The error `up` gives when AgentOS is UP but does not report the dataset it was asked to load. */
export const datasetMissingMessage = (logPath: string): string =>
  `dev dataset missing: the health of AgentOS is UP without a devDataset component, the dataset was not loaded: see ${logPath}`

/** One answer of `GET /management/health`: whether its HTTP status is 2xx, and the raw body. */
export interface HealthReading {
  ok: boolean
  body: string
}

/** What ONE reading of the health of AgentOS says. */
export interface AgentosHealthVerdict {
  /** `ready`: every condition holds. `waiting`: not yet, a later reading may change that. `failed`: it never will. */
  state: 'ready' | 'waiting' | 'failed'
  /** Set when `failed`: the error `up` reports. */
  error?: string
  /** Set when `waiting`: what is missing, for the timeout message. */
  waitingFor?: string
  /** The dataset component reports UP in this reading: the dataset has been applied. */
  datasetApplied: boolean
  /**
   * Positive proof that AgentOS has bound its configuration (the key file included): the dataset component reports UP.
   * Only then is the private key file removed early; otherwise it waits for the end of the launcher.
   */
  configRead: boolean
}

interface ParsedHealth {
  status?: string
  dataset?: { status?: string; reason: string }
}

function parseHealth(body: string): ParsedHealth | undefined {
  try {
    const json = JSON.parse(body) as {
      status?: unknown
      components?: { devDataset?: { status?: unknown; details?: { reason?: unknown } } | null }
    } | null
    if (json === null || typeof json !== 'object') return undefined
    const dataset = json.components?.devDataset
    return {
      ...(typeof json.status === 'string' ? { status: json.status } : {}),
      ...(dataset === undefined || dataset === null || typeof dataset !== 'object'
        ? {}
        : {
            dataset: {
              ...(typeof dataset.status === 'string' ? { status: dataset.status } : {}),
              reason: typeof dataset.details?.reason === 'string' ? dataset.details.reason : 'no reason given',
            },
          }),
    }
  } catch {
    return undefined
  }
}

const waiting = (
  waitingFor: string,
  flags: { datasetApplied?: boolean; configRead?: boolean } = {}
): AgentosHealthVerdict => ({
  state: 'waiting',
  waitingFor,
  datasetApplied: flags.datasetApplied ?? false,
  configRead: flags.configRead ?? false,
})

/**
 * Reads ONE answer of the health of AgentOS. Without the dataset, a 2xx is enough. With it, ALL of these must hold: the
 * health is UP (2xx) and `components.devDataset` is UP. Then:
 * - `devDataset` DOWN: `failed`, with its reason (it never comes back, waiting would only hide it);
 * - `devDataset` OUT_OF_SERVICE (not applied yet): `waiting`;
 * - no `devDataset` while the health is UP: `failed`, explicit (the dataset JAR was not loaded, or not this one);
 * - no `devDataset` while the health is not UP, or a body that is not JSON: `waiting` (still starting).
 * `reason` is the one of our own indicator (piece names, never a message).
 */
export function evaluateAgentosHealth(
  reading: HealthReading,
  datasetRequested: boolean,
  agentosLog: string
): AgentosHealthVerdict {
  if (!datasetRequested) {
    return reading.ok ? { state: 'ready', datasetApplied: false, configRead: false } : waiting('AgentOS health')
  }
  const health = parseHealth(reading.body)
  if (health === undefined) return waiting('a readable AgentOS health')
  const dataset = health.dataset
  if (dataset === undefined) {
    return reading.ok && health.status === 'UP'
      ? { state: 'failed', error: datasetMissingMessage(agentosLog), datasetApplied: false, configRead: false }
      : waiting(`AgentOS health ${health.status ?? 'unknown'}`)
  }
  switch (dataset.status) {
    case 'DOWN':
      return {
        state: 'failed',
        error: datasetFailureMessage(dataset.reason, agentosLog),
        datasetApplied: false,
        configRead: false,
      }
    case 'UP':
      return reading.ok && health.status === 'UP'
        ? { state: 'ready', datasetApplied: true, configRead: true }
        : waiting(`AgentOS health ${health.status ?? 'unknown'}`, { datasetApplied: true, configRead: true })
    case 'OUT_OF_SERVICE':
      return waiting('the dev dataset (OUT_OF_SERVICE)')
    default:
      return waiting(`the dev dataset (${dataset.status ?? 'unknown'})`)
  }
}

/** What a stack loads next to the AgentOS boot JAR when the dev dataset is on. */
export interface DevDatasetLaunch {
  /** The fixtures JAR (`loader.path` of the PropertiesLauncher). */
  jar: string
  /**
   * The private file that holds the Requesty key of the caller for this startup (see `dev-dataset-key.ts`), absent when
   * the caller has none. Only its PATH goes to the window: the key never appears in an argument or a variable of a command.
   */
  keyFile?: string
}

/** The PropertiesLauncher of Spring Boot 4: runs the boot JAR with extra JARs on its class path (`loader.path`). */
const PROPERTIES_LAUNCHER = 'org.springframework.boot.loader.launch.PropertiesLauncher'

export interface FrontDistPaths {
  /** Built Angular client, served by Express at `/`. */
  client: string
  /** Built Factory cockpit, served by Express at `/factory/`. */
  cockpit: string
}

/**
 * Where `nx build` leaves the two front apps (the `browser` directories), the same ones apps/web/index.js hands to a
 * packaged Express as CODAY_CLIENT_PATH and CODAY_FACTORY_COCKPIT_PATH.
 */
export function frontDistPaths(repo: string): FrontDistPaths {
  return {
    client: path.join(repo, 'apps', 'client', 'dist', 'browser'),
    cockpit: path.join(repo, 'apps', 'factory-cockpit', 'dist', 'browser'),
  }
}

/** The `index.html` of each front build that does not exist (`exists` is `fs.existsSync`), to fail `--no-build` clearly. */
export function missingFrontBuilds(repo: string, exists: (file: string) => boolean): string[] {
  return Object.values(frontDistPaths(repo))
    .map((dir) => path.join(dir, 'index.html'))
    .filter((file) => !exists(file))
}

/**
 * The three processes of a stack, in start order. Ports are passed explicitly to every one of them: each stays strict
 * (a taken port fails it) and the launcher alone decides the block. The services run from their built JAR, so a stack
 * does not depend on Gradle or on any other copy of the repository.
 *
 * No Angular dev server runs: Nx tracks a running continuous task (`client:serve`) per clone by task id, so a second
 * stack of the same clone would only print `Waiting for client:serve:development in another nx process` and nothing
 * would listen on its port. Express serves the BUILT apps instead, like a packaged coday-web (no BUILD_ENV, so it takes
 * its static branch). No hot reload: after a front change, relaunch `up` with the same prefix.
 */
export function serviceCommands(input: ServiceCommandsInput): ServiceCommand[] {
  const { repo, base, layout, agentosJar, factoryJar, java, dataset } = input
  const p = portsFor(base)
  const front = frontDistPaths(repo)
  return [
    {
      window: 'agentos',
      // The agentos directory, like bootRun: the repository agents/, aimodel/ and aiprovider/ YAML load from it.
      cwd: path.join(repo, 'agentos'),
      env: {
        // Local mode: every caller is the OS user (super-admin, personal namespace and Coday agent provisioned), no
        // identity header or gateway token needed. Requires the loopback bind below. Never inherited, always explicit.
        AGENTOS_SECURITY_MODE: 'local',
        AGENTOS_ENCRYPTION_KEY: 'NONE',
        AGENTOS_ENCRYPTION_SALT: 'NONE',
        SERVER_PORT: String(p.agentos),
        AGENTOS_PERSISTENCE_EMBEDDED_BOLT_PORT: String(p.bolt),
        SPRING_NEO4J_URI: `bolt://localhost:${p.bolt}`,
        AGENTOS_PERSISTENCE_DATA_DIR: layout.agentosData,
        AGENTOS_EXCHANGE_MOUNT_ROOT: layout.agentosExchange,
        AGENTOS_PLUGINS_DIR: layout.agentosPlugins,
        AGENTOS_OAUTH_REDIRECT_URI: `http://localhost:${p.server}/oauth/callback`,
        FACTORY_URL: `http://127.0.0.1:${p.factory}`,
        ...(dataset ? devDatasetEnv(repo, dataset) : {}),
      },
      argv: [
        ...(dataset
          ? [java, `-Dloader.path=${dataset.jar}`, '-cp', agentosJar, PROPERTIES_LAUNCHER]
          : [java, '-jar', agentosJar]),
        `--server.port=${p.agentos}`,
        '--server.address=127.0.0.1',
      ],
    },
    {
      window: 'factory',
      cwd: path.join(repo, 'factory'),
      env: {
        FACTORY_SECURITY_MODE: 'local',
        AGENTOS_URL: `http://127.0.0.1:${p.agentos}`,
        FACTORY_PERSISTENCE_DATA_DIR: layout.factoryData,
        FACTORY_PLUGINS_DIR: layout.factoryPlugins,
      },
      argv: [
        java,
        '--enable-native-access=ALL-UNNAMED',
        '-jar',
        factoryJar,
        `--server.port=${p.factory}`,
        '--server.address=127.0.0.1',
      ],
    },
    {
      window: 'server',
      cwd: repo,
      env: {
        AGENTOS_URL: `http://localhost:${p.agentos}`,
        FACTORY_URL: `http://localhost:${p.factory}`,
        PORT: String(p.server),
        CODAY_PORT_BASE: String(base),
        CODAY_CLIENT_PATH: front.client,
        CODAY_FACTORY_COCKPIT_PATH: front.cockpit,
        CODAY_NO_OPEN: '1',
      },
      // No `watch`: a change means relaunching `up` with the same prefix.
      argv: ['pnpm', 'exec', 'tsx', 'apps/server/src/server.ts', '--configDir', layout.root],
    },
  ]
}

/**
 * The settings of the dev dataset, as environment variables (relaxed binding of `agentos.dev-dataset.*`). The Requesty key
 * is NOT one of them: the window command line is visible in `ps`, so the key travels in a file (0600) that Spring Boot
 * reads as an additional config location.
 *
 * `spring.config.additional-location` and not `spring.config.import`: `application.yml` already sets `spring.config.import`
 * (the optional `../.env`), and how a second value of that same property combines with it depends on Spring Boot's import
 * rules, which is not worth depending on. An additional location is a source of its own and cannot interfere with it.
 * (`SPRING_CONFIG_IMPORT` is what `agentos/docs/chat-bridge.md` uses for a developer's own file.)
 */
function devDatasetEnv(repo: string, dataset: DevDatasetLaunch): Record<string, string> {
  return {
    AGENTOS_DEV_DATASET_ENABLED: 'true',
    AGENTOS_DEV_DATASET_REPO_PATH: repo,
    ...(dataset.keyFile ? { SPRING_CONFIG_ADDITIONAL_LOCATION: additionalConfigLocation(dataset.keyFile) } : {}),
  }
}

/** POSIX single-quoting: safe for any value, a quote included (`it's` -> `'it'\''s'`). */
export const shellQuote = (value: string): string => `'${value.replace(/'/g, `'\\''`)}'`

/** Environment as `process.env` gives it: values may be undefined. */
export type BaseEnvironment = Readonly<Record<string, string | undefined>>

/**
 * The only variables a stack inherits from the launcher: what a process needs to find its tools, its home and its
 * locale, and the proxy settings. Everything else is dropped on purpose. A window command otherwise inherits the
 * environment of the tmux server, i.e. of whoever started it first, which may be a running Coday AgentOS exporting
 * `AGENTOS_SECURITY_MODE=auth`, a gateway token or an encryption key: the stack would then depend on a foreign process
 * instead of on what the launcher decides.
 */
export const INHERITED_ENV_ALLOWLIST: readonly string[] = [
  ...['PATH', 'HOME', 'USER', 'LOGNAME', 'SHELL', 'TMPDIR', 'LANG', 'LC_ALL', 'LC_CTYPE', 'TERM'],
  ...['HTTP_PROXY', 'HTTPS_PROXY', 'NO_PROXY', 'http_proxy', 'https_proxy', 'no_proxy'],
]

/**
 * The complete environment of a command: the allowlisted variables of `baseEnv` that are set and non-empty, then the
 * explicit `env` of the command, which wins.
 */
export function cleanEnvironment(baseEnv: BaseEnvironment, env: Record<string, string>): Record<string, string> {
  const inherited = INHERITED_ENV_ALLOWLIST.flatMap((name) => {
    const value = baseEnv[name]
    return value === undefined || value === '' ? [] : [[name, value] as const]
  })
  return { ...Object.fromEntries(inherited), ...env }
}

/**
 * One shell string for tmux: `cd '<cwd>' && env -i K='v' ... <quoted argv>`. `env -i` starts the command from an empty
 * environment: it receives only the allowlisted variables of `baseEnv` (the launcher's `process.env`, see
 * INHERITED_ENV_ALLOWLIST) and the explicit `command.env`.
 */
export function shellCommand(command: Pick<ServiceCommand, 'cwd' | 'env' | 'argv'>, baseEnv: BaseEnvironment): string {
  const environment = cleanEnvironment(baseEnv, command.env)
  const env = Object.entries(environment).map(([key, value]) => `${key}=${shellQuote(value)}`)
  const run = [...env, ...command.argv.map(shellQuote)].join(' ')
  return `cd ${shellQuote(command.cwd)} && env -i ${run}`
}

/**
 * argv of the ONE tmux invocation that creates a service window: the window, `remain-on-exit` and the log pipe are
 * chained with tmux's own `;` separator (a separate argv element). Done in separate invocations, a command dying
 * in between would lose its window (remain-on-exit is off by default) and its output.
 */
export function serviceWindowArgs(
  session: string,
  command: ServiceCommand,
  logPath: string,
  baseEnv: BaseEnvironment
): string[] {
  const target = `${session}:${command.window}`
  return [
    ...['new-window', '-d', '-t', `${session}:`, '-n', command.window, shellCommand(command, baseEnv)],
    ';',
    ...['set-option', '-w', '-t', target, 'remain-on-exit', 'on'],
    ';',
    ...['pipe-pane', '-o', '-t', target, `cat >> ${shellQuote(logPath)}`],
  ]
}

export type WindowState = 'alive' | 'dead' | 'missing'

/**
 * State of a service window from `tmux list-panes -t <session>:<window> -F '#{pane_dead}'`: a failing call means the
 * window (or the session) is gone, `1` a pane kept by remain-on-exit after its command died.
 */
export function windowState(listPanesOk: boolean, paneDeadOutput: string): WindowState {
  return !listPanesOk ? 'missing' : paneDeadOutput.trim() === '1' ? 'dead' : 'alive'
}

export interface ReadyCheck {
  /** What is polled: a service, or one of the two apps Express serves (`client`, `cockpit`). Named in the error. */
  service: 'agentos' | 'factory' | 'server' | 'client' | 'cockpit'
  /** The window that runs it: its pane is tested for death, and it is the `failedService` (it has the log). */
  window: (typeof WINDOWS)[number]
  /** Must answer 2xx. */
  url: string
}

/**
 * What to poll to call a stack ready. `client` and `cockpit` are the built apps served by Express: they fail (500) when
 * the dist of the app is missing, so a stack is only ready when it can really be opened.
 */
export function readyChecks(base: number): ReadyCheck[] {
  const p = portsFor(base)
  return [
    { service: 'agentos', window: 'agentos', url: `http://127.0.0.1:${p.agentos}/management/health` },
    { service: 'factory', window: 'factory', url: `http://127.0.0.1:${p.factory}/actuator/health` },
    { service: 'server', window: 'server', url: `http://127.0.0.1:${p.server}/api/setup/status` },
    { service: 'client', window: 'server', url: `http://127.0.0.1:${p.server}/` },
    { service: 'cockpit', window: 'server', url: `http://127.0.0.1:${p.server}/factory/` },
  ]
}

/** What `waitForReadiness` needs from the outside: every effect is injected, so the loop is testable without tmux. */
export interface ReadinessDeps {
  checks: ReadyCheck[]
  /** True when `url` answers 2xx. */
  isUp(url: string): Promise<boolean>
  /** ONE request to the health of AgentOS; undefined when it does not answer. */
  readHealth(url: string): Promise<HealthReading | undefined>
  /** False when the window of the service is dead or gone. */
  windowAlive(window: string): boolean
  sleep(ms: number): Promise<void>
  now(): number
  log(message: string): void
  /** Called once, the first time AgentOS shows it has read its configuration (the dataset component exists). */
  onAgentosConfigRead?(): void
}

export interface ReadinessOptions {
  timeoutSeconds: number
  /** The dev dataset is part of what must be up. */
  datasetRequested: boolean
  /** The log named in the dataset errors. */
  agentosLog: string
}

export interface ReadinessOutcome {
  failedService?: string
  error?: string
  /** The dataset was SEEN applied (UP) by a reading, whatever failed afterwards. Never set when it was not requested. */
  datasetApplied: boolean
}

/**
 * Polls every 2 s until all checks answer 2xx. A check whose window is dead (crashed, kept by remain-on-exit) or gone fails
 * at once, the first unready one on timeout; the error names the check, `failedService` is the window to read.
 *
 * AgentOS is read with ONE request per poll (`readHealth`), which decides readiness, the dataset failure and the dataset
 * tracking alike (see `evaluateAgentosHealth`). `datasetApplied` stays true once seen, so the summary says the truth even
 * when another service fails afterwards.
 */
export async function waitForReadiness(deps: ReadinessDeps, options: ReadinessOptions): Promise<ReadinessOutcome> {
  const ready = new Set<string>()
  const deadline = deps.now() + options.timeoutSeconds * 1000
  let datasetApplied = false
  let configRead = false
  let agentosWaitingFor: string | undefined
  const outcome = (rest: Omit<ReadinessOutcome, 'datasetApplied'> = {}): ReadinessOutcome => ({
    ...rest,
    datasetApplied,
  })
  for (;;) {
    for (const check of deps.checks) {
      if (ready.has(check.service)) continue
      if (check.service === 'agentos') {
        const reading = await deps.readHealth(check.url)
        const verdict: AgentosHealthVerdict =
          reading === undefined
            ? waiting('AgentOS to answer')
            : evaluateAgentosHealth(reading, options.datasetRequested, options.agentosLog)
        if (options.datasetRequested && verdict.datasetApplied) datasetApplied = true
        if (verdict.configRead && !configRead) {
          configRead = true
          deps.onAgentosConfigRead?.()
        }
        if (verdict.state === 'failed') {
          return outcome({ failedService: check.window, ...(verdict.error ? { error: verdict.error } : {}) })
        }
        if (verdict.state === 'ready') {
          ready.add(check.service)
          deps.log(`${check.service} is up`)
          continue
        }
        agentosWaitingFor = verdict.waitingFor
      } else if (await deps.isUp(check.url)) {
        ready.add(check.service)
        deps.log(`${check.service} is up`)
        continue
      }
      if (!deps.windowAlive(check.window)) {
        return outcome({
          failedService: check.window,
          error: `${check.service}: ${check.window} exited before it was ready`,
        })
      }
    }
    if (ready.size === deps.checks.length) return outcome()
    if (deps.now() >= deadline) {
      const first = deps.checks.find((c) => !ready.has(c.service))!
      const detail = first.service === 'agentos' && agentosWaitingFor ? `, waiting for ${agentosWaitingFor}` : ''
      return outcome({
        failedService: first.window,
        error: `${first.service} not ready after ${options.timeoutSeconds}s (${first.url})${detail}`,
      })
    }
    await deps.sleep(2000)
  }
}

export interface ProcessEntry {
  pid: number
  ppid: number
}

/** Output of `ps -A -o pid=,ppid=`: one `<pid> <ppid>` pair per line, any other line is ignored. */
export function parsePsTable(output: string): ProcessEntry[] {
  return output.split('\n').flatMap((line) => {
    const fields = line.trim().split(/\s+/)
    const [pid, ppid] = fields.map(Number) as [number, number]
    return fields.length === 2 && Number.isInteger(pid) && Number.isInteger(ppid) ? [{ pid, ppid }] : []
  })
}

/** The roots and all their transitive children, each pid once (a cycle in the table cannot loop). */
export function descendants(table: ProcessEntry[], roots: number[]): number[] {
  const children = new Map<number, number[]>()
  for (const { pid, ppid } of table) {
    const siblings = children.get(ppid)
    if (siblings) siblings.push(pid)
    else children.set(ppid, [pid])
  }
  const seen = new Set<number>(roots)
  const queue = [...seen]
  for (let i = 0; i < queue.length; i++) {
    for (const child of children.get(queue[i] as number) ?? []) {
      if (!seen.has(child)) {
        seen.add(child)
        queue.push(child)
      }
    }
  }
  return queue
}

/** Pane pids of `tmux list-panes -s -F '#{window_name} #{pane_pid}'`, the pane of `excludedWindow` left out. */
export function panePids(output: string, excludedWindow: string): number[] {
  return output.split('\n').flatMap((line) => {
    const [window, pid] = line.trim().split(/\s+/)
    const value = Number(pid)
    return window !== excludedWindow && Number.isInteger(value) && value > 0 ? [value] : []
  })
}

/**
 * argv the ttl runs to stop a stack: the same `down` a user types, so there is one way to stop it. Run with the
 * repository of the stack as cwd (that is where `scripts/dev-stack.ts` is).
 */
export const stopCommand = (prefix: string): string[] => [
  ...['pnpm', 'exec', 'tsx', 'scripts/dev-stack.ts', 'down', '--prefix', prefix],
]

export interface SummaryInput {
  status: 'ready' | 'failed'
  base: number
  session: string
  /** The sanitised prefix: the identity of the stack, repeated by `stop`. */
  prefix: string
  /** The repository the stack runs. */
  repo: string
  layout: StackLayout
  /** Whether the dev dataset is loaded in this stack. */
  dataset: boolean
  /** Seconds, 0 = never expires. */
  ttlSeconds: number
  now: Date
  failedService?: string
  error?: string
}

/** The single JSON line `up` prints on stdout: what an agent needs to use, inspect and stop the stack. */
export function summary(input: SummaryInput): Record<string, unknown> {
  const { base, layout, session, prefix, repo } = input
  // To run from the repository of the stack.
  const stop = ['pnpm', 'dev:stack', 'down', '--prefix', shellQuote(prefix)].join(' ')
  const p = portsFor(base)
  const root = `http://localhost:${p.server}`
  return {
    status: input.status,
    url: `${root}/`,
    cockpitUrl: `${root}/factory/`,
    block: base,
    ports: {
      server: p.server,
      agentos: p.agentos,
      factory: p.factory,
      bolt: p.bolt,
      marker: markerPort(base),
    },
    session,
    windows: [...WINDOWS],
    prefix,
    repo,
    dataDir: layout.root,
    agentosData: layout.agentosData,
    // Whether the dev dataset (Coday namespace, requesty provider and models) was loaded: off on an existing database.
    dataset: input.dataset,
    logs: layout.logsDir,
    // Both services run in local mode: the caller is the OS user (see docs/dev-stack.md, Identity and environment).
    security: 'local',
    expiresAt: input.ttlSeconds > 0 ? new Date(input.now.getTime() + input.ttlSeconds * 1000).toISOString() : null,
    // `down`, not `tmux kill-session`: a bare kill-session leaves the JVMs and other detached descendants running.
    stop,
    ...(input.failedService ? { failedService: input.failedService, log: logFile(layout, input.failedService) } : {}),
    ...(input.error ? { error: input.error } : {}),
  }
}

/**
 * Source of the `node -e` program of the `supervisor` window. It holds the marker port for as long as the stack lives
 * (exit 2 when the port is taken, so the launcher tries the next block) and, with a TTL, runs the stop command given in
 * `STOP_COMMAND_JSON` (a JSON argv, cwd `STOP_CWD`) when it expires: an abandoned stack of an agent cleans itself up.
 * The command is detached, so it outlives this window, and ends this process through kill-session; the final timer
 * only exits if it never came.
 */
export function supervisorScript(): string {
  return [
    "const net = require('net')",
    "const { spawn } = require('child_process')",
    'const ttl = Number(process.env.TTL_SECONDS || 0)',
    'const server = net.createServer()',
    "server.on('error', () => process.exit(2))",
    "server.listen(Number(process.env.MARKER_PORT), '127.0.0.1', () => {",
    "  console.log('reserved')",
    '  if (ttl > 0) {',
    '    setTimeout(() => {',
    '      try {',
    "        const argv = JSON.parse(process.env.STOP_COMMAND_JSON || '[]')",
    "        const options = { cwd: process.env.STOP_CWD, detached: true, stdio: 'ignore' }",
    '        const child = spawn(argv[0], argv.slice(1), options)',
    "        child.on('error', () => {})",
    '        child.unref()',
    '      } catch {}',
    '      setTimeout(() => process.exit(0), 60000)',
    '    }, ttl * 1000)',
    '  }',
    '})',
  ].join('\n')
}
