import { execFileSync, spawn, spawnSync } from 'child_process'
import * as fs from 'fs'
import * as net from 'net'
import * as os from 'os'
import * as path from 'path'
import vm from 'vm'
// eslint-disable-next-line @nx/enforce-module-boundaries
import { candidateBases, PORT_BLOCK_SIZE, portsFor } from '../apps/server/src/lib/runtime/port-scheme'
import {
  agentBlocks,
  buildCommand,
  cleanEnvironment,
  datasetEnabled,
  datasetFailure,
  datasetFailureMessage,
  datasetMessage,
  DEFAULT_TTL_SECONDS,
  defaultPrefix,
  DEV_DATASET_TARGET,
  descendants,
  freshTargets,
  frontDistPaths,
  INHERITED_ENV_ALLOWLIST,
  isStackSession,
  logFile,
  markerPort,
  missingFrontBuilds,
  panePids,
  parseArgs,
  parseDuration,
  parsePsTable,
  parseTmuxEnvironment,
  readyChecks,
  REQUESTY_KEY_VARIABLE,
  requestyKeyMessage,
  sanitisePrefix,
  type ServiceCommand,
  serviceCommands,
  serviceWindowArgs,
  sessionName,
  shellCommand,
  shellQuote,
  stackLayout,
  STACK_MARKER,
  stopCommand,
  summary,
  supervisorScript,
  usesDefaultAgentosData,
  windowState,
  WINDOWS,
} from './utils/dev-stack-helpers'
import { devDatasetJarPath, findBuiltJar, findDevDatasetJar } from './utils/built-jars'
import {
  additionalConfigLocation,
  devDatasetKeyFile,
  devDatasetKeyFileContent,
  syncDevDatasetKeyFile,
} from './utils/dev-dataset-key'

describe('sanitisePrefix / sessionName', () => {
  it('prefixes the sanitised prefix with dev-', () => {
    expect(sessionName('Coday-2')).toBe('dev-coday-2')
    expect(sessionName('forge')).toBe('dev-forge')
  })

  it('turns the slashes of a branch into dashes', () => {
    expect(sanitisePrefix('work/forge/issue-2236-dev-stack-launcher')).toBe('work-forge-issue-2236-dev-stack-launcher')
  })

  it('replaces characters tmux dislikes, collapses repeats and trims dashes', () => {
    expect(sessionName('My Feature.v2:x')).toBe('dev-my-feature-v2-x')
    expect(sessionName('--a   b--')).toBe('dev-a-b')
    expect(sessionName('a_b-c')).toBe('dev-a_b-c')
  })

  it('caps the name at 40 characters without leaving a trailing dash', () => {
    const name = sessionName(`${'a'.repeat(39)}.${'b'.repeat(10)}`)
    expect(name).toBe(`dev-${'a'.repeat(39)}`)
    expect(sessionName('x'.repeat(100))).toBe(`dev-${'x'.repeat(40)}`)
  })

  it('falls back to coday-dev when nothing is left', () => {
    expect(sessionName('...')).toBe('dev-coday-dev')
    expect(sessionName('')).toBe('dev-coday-dev')
  })

  it.each([
    'work/forge/issue-2236',
    'My Feature.v2:x',
    '--a   b--',
    `${'a'.repeat(39)}.${'b'.repeat(10)}`,
    'x'.repeat(100),
    '...',
    '',
    'a-/-b',
  ])('is idempotent for %p', (raw) => {
    expect(sanitisePrefix(sanitisePrefix(raw))).toBe(sanitisePrefix(raw))
  })
})

describe('defaultPrefix', () => {
  it('is the current branch, sanitised', () => {
    expect(defaultPrefix('work/forge/issue-2236-dev-stack-launcher')).toBe('work-forge-issue-2236-dev-stack-launcher')
    expect(defaultPrefix('master\n')).toBe('master')
  })

  it('is undefined without a usable branch: no git, empty, detached HEAD', () => {
    expect(defaultPrefix(undefined)).toBeUndefined()
    expect(defaultPrefix('')).toBeUndefined()
    expect(defaultPrefix('  ')).toBeUndefined()
    expect(defaultPrefix('HEAD')).toBeUndefined()
  })
})

describe('blocks and marker port', () => {
  it('leaves the first dev block to the IDE and web:serve:dev', () => {
    const dev = candidateBases('dev')
    expect(agentBlocks()).toEqual(dev.slice(1))
    expect(agentBlocks()).not.toContain(dev[0])
    expect(agentBlocks().length).toBeGreaterThan(0)
  })

  it('holds the last port of the block, which no service uses', () => {
    for (const base of agentBlocks()) {
      expect(markerPort(base)).toBe(base + PORT_BLOCK_SIZE - 1)
      expect(Object.values(portsFor(base))).not.toContain(markerPort(base))
    }
  })
})

describe('parseDuration', () => {
  it.each([
    ['2h', 7200],
    ['90m', 5400],
    ['30s', 30],
    ['3600', 3600],
    ['0', 0],
    [' 5m ', 300],
  ])('%s -> %i seconds', (value, seconds) => {
    expect(parseDuration(value)).toBe(seconds)
  })

  it.each(['', 'abc', '-5', '1.5h', '2d', 'h'])('rejects %p with a clear message', (value) => {
    expect(() => parseDuration(value)).toThrow(/Invalid duration/)
  })
})

describe('parseArgs', () => {
  it('defaults to a 1h ttl, a 3m start timeout, a build and no reset', () => {
    expect(DEFAULT_TTL_SECONDS).toBe(3600)
    expect(parseArgs(['up'])).toEqual({
      command: 'up',
      ttlSeconds: 3600,
      startTimeoutSeconds: 180,
      build: true,
      fresh: false,
    })
  })

  it('reads every option, with a space or an equals sign', () => {
    expect(
      parseArgs(['up', '--prefix=agent-1', '--ttl', '90m', '--no-build', '--fresh', '--start-timeout=30s'])
    ).toEqual({
      command: 'up',
      prefix: 'agent-1',
      ttlSeconds: 5400,
      startTimeoutSeconds: 30,
      build: false,
      fresh: true,
    })
    expect(parseArgs(['down', '--prefix', 'x']).command).toBe('down')
  })

  it('reads --agentos-data-dir as typed, with a space or an equals sign', () => {
    expect(parseArgs(['up', '--agentos-data-dir', '../db copy']).agentosDataDir).toBe('../db copy')
    expect(parseArgs(['up', '--agentos-data-dir=/db']).agentosDataDir).toBe('/db')
    expect(parseArgs(['up']).agentosDataDir).toBeUndefined()
    expect(() => parseArgs(['up', '--agentos-data-dir'])).toThrow(/needs a value/)
  })

  it('no longer knows --worktree', () => {
    expect(() => parseArgs(['up', '--worktree', '/w'])).toThrow(/Unknown option/)
  })

  it('no longer knows --repo: the stack runs the clone that holds the script', () => {
    expect(() => parseArgs(['up', '--repo', '/r'])).toThrow(/Unknown option/)
    expect(() => parseArgs(['up', '--repo=/r'])).toThrow(/Unknown option/)
  })

  it('shows the help without a command or with --help', () => {
    expect(parseArgs([]).command).toBe('help')
    expect(parseArgs(['up', '--help']).command).toBe('help')
  })

  it('refuses unknown commands and options, a missing value and a bad duration', () => {
    expect(() => parseArgs(['restart'])).toThrow(/Unknown command/)
    expect(() => parseArgs(['up', '--nope'])).toThrow(/Unknown option/)
    expect(() => parseArgs(['up', '--ttl'])).toThrow(/needs a value/)
    expect(() => parseArgs(['up', '--ttl', 'soon'])).toThrow(/Invalid duration/)
    expect(() => parseArgs(['up', 'down'])).toThrow(/Unexpected argument/)
  })
})

describe('parseTmuxEnvironment / isStackSession', () => {
  it('reads NAME=value, and nothing for an unset or removed variable', () => {
    expect(parseTmuxEnvironment('CODAY_DEV_BLOCK=7\n', 'CODAY_DEV_BLOCK')).toBe('7')
    expect(parseTmuxEnvironment('-CODAY_DEV_BLOCK\n', 'CODAY_DEV_BLOCK')).toBeUndefined()
    expect(parseTmuxEnvironment('', 'CODAY_DEV_BLOCK')).toBeUndefined()
  })

  it('recognises a session by its marker only', () => {
    expect(STACK_MARKER).toBe('CODAY_DEV_STACK')
    expect(isStackSession('CODAY_DEV_STACK=1\n')).toBe(true)
    expect(isStackSession('-CODAY_DEV_STACK\n')).toBe(false)
    expect(isStackSession('')).toBe(false)
  })
})

describe('stackLayout', () => {
  const data = path.join('/repo', '.coday-dev', 'stacks', 'p')

  it('keeps everything under <repo>/.coday-dev/stacks/<prefix>, with the data directories of runtime/paths.ts', () => {
    const layout = stackLayout('/repo', 'p')
    expect(layout).toEqual({
      root: data,
      agentosPlugins: path.join(data, 'agentos', 'plugins'),
      factoryPlugins: path.join(data, 'factory', 'plugins'),
      agentosData: path.join(data, 'agentos', 'data', 'database'),
      agentosExchange: path.join(data, 'agentos', 'data', 'exchange'),
      factoryData: path.join(data, 'factory', 'data', 'database'),
      logsDir: path.join(data, 'logs'),
    })
    expect(logFile(layout, 'agentos')).toBe(path.join(data, 'logs', 'agentos.log'))
  })

  it('gives two prefixes two separate roots, and the same prefix the same one', () => {
    expect(stackLayout('/repo', 'a').root).not.toBe(stackLayout('/repo', 'b').root)
    expect(stackLayout('/repo', 'a')).toEqual(stackLayout('/repo', 'a'))
  })

  it('cannot leave <repo>/.coday-dev/stacks, whatever the prefix', () => {
    const stacks = path.join('/repo', '.coday-dev', 'stacks')
    expect(stackLayout('/repo', '../x').root).toBe(path.join(stacks, 'x'))
    expect(stackLayout('/repo', '../../etc').root).toBe(path.join(stacks, 'etc'))
    // A prefix named like what the IntelliJ compound writes in .coday-dev stays one level down.
    expect(stackLayout('/repo', 'agentos').root).toBe(path.join(stacks, 'agentos'))
    expect(stackLayout('/repo', 'logs').root).toBe(path.join(stacks, 'logs'))
  })

  it('--fresh targets the data of both services and the logs, never the plugins', () => {
    expect(freshTargets(stackLayout('/repo', 'p'))).toEqual([
      path.join(data, 'agentos', 'data'),
      path.join(data, 'factory', 'data'),
      path.join(data, 'logs'),
    ])
  })

  it('takes the AgentOS database from the override, the exchange staying in the stack root', () => {
    const layout = stackLayout('/repo', 'p', { agentosData: '/elsewhere/db' })
    expect(layout.agentosData).toBe('/elsewhere/db')
    expect(layout.agentosExchange).toBe(path.join(data, 'agentos', 'data', 'exchange'))
    expect(layout.root).toBe(data)
    expect(usesDefaultAgentosData(layout)).toBe(false)
    expect(usesDefaultAgentosData(stackLayout('/repo', 'p'))).toBe(true)
    expect(stackLayout('/repo', 'p', {})).toEqual(stackLayout('/repo', 'p'))
  })

  it('--fresh never deletes a targeted AgentOS database: it deletes the exchange instead', () => {
    const sameAsDefault = stackLayout('/repo', 'p', { agentosData: path.join(data, 'agentos', 'data', 'database') })
    // The override equal to the default is the default: the whole data directory goes.
    expect(freshTargets(sameAsDefault)[0]).toBe(path.join(data, 'agentos', 'data'))

    expect(freshTargets(stackLayout('/repo', 'p', { agentosData: '/elsewhere/db' }))).toEqual([
      path.join(data, 'agentos', 'data', 'exchange'),
      path.join(data, 'factory', 'data'),
      path.join(data, 'logs'),
    ])
  })
})

describe('buildCommand', () => {
  it('builds the JARs, the front apps and the dev dataset JAR in ONE Nx call (run-many skips a project without the target)', () => {
    expect(buildCommand()).toEqual([
      ...['pnpm', 'nx', 'run-many', '-t', 'build-first-run-jars', 'build', 'build-dev-dataset'],
      ...['-p', 'web', 'client', 'factory-cockpit'],
    ])
    expect(DEV_DATASET_TARGET).toBe('build-dev-dataset')
  })

  it('does not build the dev dataset JAR when the dataset is off', () => {
    expect(buildCommand(false)).toEqual([
      ...['pnpm', 'nx', 'run-many', '-t', 'build-first-run-jars', 'build'],
      ...['-p', 'web', 'client', 'factory-cockpit'],
    ])
  })
})

describe('the dev dataset targets', () => {
  const read = (file: string) => JSON.parse(fs.readFileSync(path.join(__dirname, '..', file), 'utf8'))

  it('has its own Nx target on agentos-service, building the fixtures JAR only, not cached (Gradle is incremental)', () => {
    const target = read('agentos/agentos-service/project.json').targets['build-dev-dataset']
    expect(target.options.command).toBe('./gradlew :agentos-service:testFixturesJar')
    expect(target.options.cwd).toBe('agentos')
    // Not cached: the inputs of the fixtures JAR include the SDK and agentos-git, which an Nx cache key would miss, so a
    // restore could serve a stale JAR. Gradle knows what changed.
    expect(target.cache).toBe(false)
  })

  it('is reachable from the web project, without being a dependency of build-first-run-jars (which is packaged)', () => {
    const targets = read('apps/web/project.json').targets
    expect(targets['build-dev-dataset'].dependsOn).toEqual([
      { target: 'build-dev-dataset', projects: ['agentos-service'] },
    ])
    const packaged = JSON.stringify(targets['build-first-run-jars'].dependsOn)
    expect(packaged).not.toContain('build-dev-dataset')
    expect(packaged).not.toContain('testFixtures')
  })
})

describe('findBuiltJar / findDevDatasetJar', () => {
  let workspace: string
  let libs: string
  const touch = (name: string, ageSeconds: number) => {
    const file = path.join(libs, name)
    fs.writeFileSync(file, '')
    const when = new Date(Date.now() - ageSeconds * 1000)
    fs.utimesSync(file, when, when)
  }

  beforeEach(() => {
    workspace = fs.mkdtempSync(path.join(os.tmpdir(), 'built-jars-'))
    libs = path.join(workspace, 'agentos', 'agentos-service', 'build', 'libs')
    fs.mkdirSync(libs, { recursive: true })
  })
  afterEach(() => fs.rmSync(workspace, { recursive: true, force: true }))

  it('still yields the boot JAR when a NEWER test fixtures JAR sits next to it (the regression of #2292)', () => {
    touch('agentos-service.jar', 100)
    touch('agentos-service-plain.jar', 50)
    touch('agentos-service-sources.jar', 40)
    touch('agentos-service-test-fixtures.jar', 0)
    touch('agentos-service-3.52.0-test-fixtures.jar', 0)
    expect(findBuiltJar(workspace, 'agentos', 'agentos-service')).toBe(path.join(libs, 'agentos-service.jar'))
  })

  it('keeps picking the newest runnable JAR (plugins carry their version in the name)', () => {
    touch('agentos-service-3.40.1.jar', 100)
    touch('agentos-service-3.52.0.jar', 10)
    expect(findBuiltJar(workspace, 'agentos', 'agentos-service')).toBe(path.join(libs, 'agentos-service-3.52.0.jar'))
  })

  it('fails with a clear message when only the fixtures JAR is there', () => {
    touch('agentos-service-test-fixtures.jar', 0)
    expect(() => findBuiltJar(workspace, 'agentos', 'agentos-service')).toThrow(/No built JAR for agentos-service/)
  })

  it('finds the dev dataset JAR by its stable name, and nothing when it is not built', () => {
    expect(findDevDatasetJar(workspace)).toBeUndefined()
    touch('agentos-service-test-fixtures.jar', 0)
    expect(findDevDatasetJar(workspace)).toBe(path.join(libs, 'agentos-service-test-fixtures.jar'))
    expect(devDatasetJarPath(workspace)).toBe(path.join(libs, 'agentos-service-test-fixtures.jar'))
  })
})

describe('datasetEnabled', () => {
  it('is on by default', () => {
    expect(datasetEnabled(parseArgs(['up']))).toBe(true)
    expect(datasetEnabled(parseArgs(['up', '--fresh', '--no-build', '--prefix', 'x']))).toBe(true)
  })

  it('is off as soon as an option targets an existing database', () => {
    expect(datasetEnabled(parseArgs(['up', '--agentos-data-dir', '/db']))).toBe(false)
    expect(datasetEnabled(parseArgs(['up', '--agentos-data-dir=/db', '--fresh']))).toBe(false)
  })

  it('says on one line whether it is on and, when off, why', () => {
    expect(datasetMessage(parseArgs(['up']))).toMatch(/dev dataset: on/)
    expect(datasetMessage(parseArgs(['up', '--agentos-data-dir', '/db']))).toMatch(
      /dev dataset: off.*--agentos-data-dir/
    )
  })

  it('says once whether the Requesty key is set, without ever naming a value', () => {
    expect(requestyKeyMessage(true)).toContain(REQUESTY_KEY_VARIABLE)
    expect(requestyKeyMessage(true)).toMatch(/is set/)
    expect(requestyKeyMessage(false)).toMatch(/is not set.*skipped/)
  })
})

describe('frontDistPaths / missingFrontBuilds', () => {
  it('points at the browser directories Express serves, like apps/web/index.js', () => {
    expect(frontDistPaths('/w')).toEqual({
      client: path.join('/w', 'apps', 'client', 'dist', 'browser'),
      cockpit: path.join('/w', 'apps', 'factory-cockpit', 'dist', 'browser'),
    })
  })

  it('lists the index.html of each front build that is missing, none when both exist', () => {
    const { client, cockpit } = frontDistPaths('/w')
    expect(missingFrontBuilds('/w', () => true)).toEqual([])
    expect(missingFrontBuilds('/w', () => false)).toEqual([
      path.join(client, 'index.html'),
      path.join(cockpit, 'index.html'),
    ])
    expect(missingFrontBuilds('/w', (file) => file.startsWith(client))).toEqual([path.join(cockpit, 'index.html')])
  })
})

describe('serviceCommands', () => {
  const base = agentBlocks()[0] as number
  const p = portsFor(base)
  const layout = stackLayout('/w', 'p')
  const commands = serviceCommands({
    repo: '/w',
    base,
    layout,
    agentosJar: '/jars/agentos-service.jar',
    factoryJar: '/jars/factory-service.jar',
    java: '/jdk/bin/java',
  })
  const byWindow = (window: string) => commands.find((c) => c.window === window)!

  it('lists the three windows in start order', () => {
    expect(commands.map((c) => c.window)).toEqual([...WINDOWS])
    expect(commands.map((c) => c.window)).toEqual(['agentos', 'factory', 'server'])
  })

  it('runs AgentOS from the agentos directory, on its own ports and data', () => {
    const agentos = byWindow('agentos')
    expect(agentos.cwd).toBe(path.join('/w', 'agentos'))
    expect(agentos.argv).toEqual([
      '/jdk/bin/java',
      '-jar',
      '/jars/agentos-service.jar',
      `--server.port=${p.agentos}`,
      '--server.address=127.0.0.1',
    ])
    expect(agentos.env).toEqual({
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
    })
  })

  it('runs the dev dataset JAR next to the boot JAR through the PropertiesLauncher, the key file as a config location', () => {
    const [agentos] = serviceCommands({
      repo: '/w',
      base,
      layout,
      agentosJar: '/jars/agentos-service.jar',
      factoryJar: '/jars/factory-service.jar',
      java: '/jdk/bin/java',
      dataset: { jar: '/jars/agentos-service-test-fixtures.jar', keyFile: '/w/key file.properties' },
    })
    expect(agentos?.argv).toEqual([
      '/jdk/bin/java',
      '-Dloader.path=/jars/agentos-service-test-fixtures.jar',
      '-cp',
      '/jars/agentos-service.jar',
      'org.springframework.boot.loader.launch.PropertiesLauncher',
      `--server.port=${p.agentos}`,
      '--server.address=127.0.0.1',
    ])
    expect(agentos?.env).toMatchObject({
      AGENTOS_DEV_DATASET_ENABLED: 'true',
      AGENTOS_DEV_DATASET_REPO_PATH: '/w',
      // An additional location, not an import: application.yml already sets spring.config.import (the optional ../.env).
      SPRING_CONFIG_ADDITIONAL_LOCATION: 'optional:file:/w/key file.properties',
      AGENTOS_SECURITY_MODE: 'local',
    })
    expect(agentos?.env).not.toHaveProperty('SPRING_CONFIG_IMPORT')
  })

  it('gives no key location to the dataset when the caller has none: nothing is set, not even empty', () => {
    const [agentos] = serviceCommands({
      repo: '/w',
      base,
      layout,
      agentosJar: '/jars/agentos-service.jar',
      factoryJar: '/jars/factory-service.jar',
      java: '/jdk/bin/java',
      dataset: { jar: '/jars/agentos-service-test-fixtures.jar' },
    })
    expect(agentos?.env['AGENTOS_DEV_DATASET_ENABLED']).toBe('true')
    expect(agentos?.env).not.toHaveProperty('SPRING_CONFIG_ADDITIONAL_LOCATION')
    expect(agentos?.env).not.toHaveProperty('SPRING_CONFIG_IMPORT')
    expect(agentos?.env).not.toHaveProperty('AGENTOS_DEV_DATASET_REQUESTY_API_KEY')
  })

  it('is unchanged without the dataset: `java -jar` and no dataset variable', () => {
    expect(byWindow('agentos').argv.slice(0, 3)).toEqual(['/jdk/bin/java', '-jar', '/jars/agentos-service.jar'])
    expect(Object.keys(byWindow('agentos').env).filter((k) => k.startsWith('AGENTOS_DEV_DATASET'))).toEqual([])
    expect(commands.flatMap((c) => c.argv).join(' ')).not.toMatch(/PropertiesLauncher|loader\.path/)
  })

  it('points AgentOS at the targeted database only, its exchange staying in the stack root', () => {
    const targeted = stackLayout('/w', 'p', { agentosData: '/elsewhere/db' })
    const [agentos] = serviceCommands({
      repo: '/w',
      base,
      layout: targeted,
      agentosJar: '/jars/agentos-service.jar',
      factoryJar: '/jars/factory-service.jar',
      java: '/jdk/bin/java',
    })
    expect(agentos?.env['AGENTOS_PERSISTENCE_DATA_DIR']).toBe('/elsewhere/db')
    expect(agentos?.env['AGENTOS_EXCHANGE_MOUNT_ROOT']).toBe(layout.agentosExchange)
    expect(byWindow('agentos').env['AGENTOS_PERSISTENCE_DATA_DIR']).toBe(layout.agentosData)
  })

  it('runs Factory against the AgentOS of the block', () => {
    const factory = byWindow('factory')
    expect(factory.cwd).toBe(path.join('/w', 'factory'))
    expect(factory.argv).toEqual([
      '/jdk/bin/java',
      '--enable-native-access=ALL-UNNAMED',
      '-jar',
      '/jars/factory-service.jar',
      `--server.port=${p.factory}`,
      '--server.address=127.0.0.1',
    ])
    expect(factory.env).toEqual({
      FACTORY_SECURITY_MODE: 'local',
      AGENTOS_URL: `http://127.0.0.1:${p.agentos}`,
      FACTORY_PERSISTENCE_DATA_DIR: layout.factoryData,
      FACTORY_PLUGINS_DIR: layout.factoryPlugins,
    })
  })

  it('runs Express strict on its port, serving the built apps, the block pinned, the browser left closed', () => {
    const server = byWindow('server')
    const front = frontDistPaths('/w')
    expect(server.cwd).toBe('/w')
    expect(server.argv).toEqual(['pnpm', 'exec', 'tsx', 'apps/server/src/server.ts', '--configDir', layout.root])
    expect(server.argv).not.toContain('watch')
    expect(server.env).toEqual({
      AGENTOS_URL: `http://localhost:${p.agentos}`,
      FACTORY_URL: `http://localhost:${p.factory}`,
      PORT: String(p.server),
      CODAY_PORT_BASE: String(base),
      CODAY_CLIENT_PATH: front.client,
      CODAY_FACTORY_COCKPIT_PATH: front.cockpit,
      CODAY_NO_OPEN: '1',
    })
  })

  it('runs no Angular dev server: no BUILD_ENV, no dev server port, no client or cockpit window', () => {
    expect(byWindow('server').env).not.toHaveProperty('BUILD_ENV')
    expect(byWindow('server').env).not.toHaveProperty('ANGULAR_CLIENT_PORT')
    expect(byWindow('server').env).not.toHaveProperty('FACTORY_COCKPIT_PORT')
    expect(commands.flatMap((c) => c.argv).join(' ')).not.toMatch(/:serve/)
  })
})

describe('the Requesty key of the dataset', () => {
  // A key with characters a properties file and a shell both care about.
  const secret = "sk-do'not print\\and$HOME"
  const base = agentBlocks()[0] as number
  let root: string
  let file: string
  const input = (keyFile?: string) => ({
    repo: '/w',
    base,
    layout: stackLayout('/w', 'p'),
    agentosJar: '/a.jar',
    factoryJar: '/f.jar',
    java: '/java',
    dataset: { jar: '/d.jar', ...(keyFile ? { keyFile } : {}) },
  })

  beforeEach(() => {
    root = fs.mkdtempSync(path.join(os.tmpdir(), 'dev-dataset-key-'))
    file = devDatasetKeyFile(root)
  })
  afterEach(() => fs.rmSync(root, { recursive: true, force: true }))

  it('goes to a file of the stack root, mode 600, one property line', () => {
    expect(syncDevDatasetKeyFile(file, secret)).toBe(file)

    expect(file).toBe(path.join(root, 'agentos', 'dev-dataset.properties'))
    expect(fs.statSync(file).mode & 0o777).toBe(0o600)
    expect(fs.readFileSync(file, 'utf8')).toBe(devDatasetKeyFileContent(secret))
    expect(fs.readFileSync(file, 'utf8').split('\n').filter(Boolean)).toHaveLength(1)
    expect(fs.readFileSync(file, 'utf8')).toMatch(
      /^agentos\.dev-dataset\.requesty-api-key=sk-do'not print\\\\and\$HOME\n$/
    )
  })

  it('escapes what a properties file would read otherwise: a backslash, a line break, a leading space', () => {
    expect(devDatasetKeyFileContent('a\\b')).toBe('agentos.dev-dataset.requesty-api-key=a\\\\b\n')
    expect(devDatasetKeyFileContent('a\nb')).toBe('agentos.dev-dataset.requesty-api-key=a\\nb\n')
    expect(devDatasetKeyFileContent(' a')).toBe('agentos.dev-dataset.requesty-api-key=\\ a\n')
  })

  it('tightens a file that already exists with looser rights, whatever its content, and rewrites it', () => {
    fs.mkdirSync(path.dirname(file), { recursive: true })
    fs.writeFileSync(file, 'old\n', { mode: 0o644 })
    fs.chmodSync(file, 0o644)

    syncDevDatasetKeyFile(file, secret)

    expect(fs.statSync(file).mode & 0o777).toBe(0o600)
    expect(fs.readFileSync(file, 'utf8')).toBe(devDatasetKeyFileContent(secret))
  })

  it('with no key, writes nothing and deletes a stale file', () => {
    expect(syncDevDatasetKeyFile(file, undefined)).toBeUndefined()
    expect(fs.existsSync(file)).toBe(false)

    syncDevDatasetKeyFile(file, secret)
    expect(fs.existsSync(file)).toBe(true)
    expect(syncDevDatasetKeyFile(file, undefined)).toBeUndefined()
    expect(fs.existsSync(file)).toBe(false)
    syncDevDatasetKeyFile(file, secret)
    expect(syncDevDatasetKeyFile(file, '')).toBeUndefined()
    expect(fs.existsSync(file)).toBe(false)
  })

  it('is nowhere in the tmux command that starts a window, in the env or argv of any window, nor in the JSON', () => {
    syncDevDatasetKeyFile(file, secret)
    const baseEnv = { PATH: '/bin', [REQUESTY_KEY_VARIABLE]: secret }
    const commands = serviceCommands(input(file))

    for (const command of commands) {
      // The full tmux argv (new-window, remain-on-exit, pipe-pane): what `ps` shows of the launcher.
      const tmuxArgv = serviceWindowArgs('dev-p', command, '/logs/x.log', baseEnv)
      expect(JSON.stringify(tmuxArgv)).not.toContain(secret)
      expect(JSON.stringify(tmuxArgv)).not.toContain('sk-do')
      // What the window itself receives, clean environment included.
      expect(JSON.stringify(cleanEnvironment(baseEnv, command.env))).not.toContain(secret)
      expect(JSON.stringify(command.argv)).not.toContain(secret)
      expect(Object.keys(cleanEnvironment(baseEnv, command.env))).not.toContain(REQUESTY_KEY_VARIABLE)
    }
    // The window of AgentOS only carries the location of the file.
    const agentosLine = shellCommand(commands[0] as ServiceCommand, baseEnv)
    expect(agentosLine).toContain(`SPRING_CONFIG_ADDITIONAL_LOCATION='optional:file:${file}'`)
    expect(agentosLine).not.toContain(secret)
    expect(
      JSON.stringify(
        summary({
          base,
          layout: stackLayout('/w', 'p'),
          session: 'dev-p',
          prefix: 'p',
          repo: '/w',
          now: new Date(),
          ttlSeconds: 0,
          status: 'ready',
          dataset: true,
        })
      )
    ).not.toContain(secret)
    expect(requestyKeyMessage(true)).not.toContain(secret)
  })

  it('is not in the allowlist under its own name, and no window inherits it', () => {
    expect(INHERITED_ENV_ALLOWLIST).not.toContain(REQUESTY_KEY_VARIABLE)
    for (const command of serviceCommands(input())) {
      const environment = cleanEnvironment({ PATH: '/bin', [REQUESTY_KEY_VARIABLE]: secret }, command.env)
      expect(Object.values(environment)).not.toContain(secret)
    }
  })

  it('is in the commands of no window when the caller has none: no file, no location', () => {
    expect(syncDevDatasetKeyFile(file, undefined)).toBeUndefined()
    const [agentos] = serviceCommands(input())
    expect(agentos?.env).not.toHaveProperty('SPRING_CONFIG_ADDITIONAL_LOCATION')
    expect(fs.existsSync(file)).toBe(false)
  })

  it('reads the location as Spring Boot gives it: optional, of a file', () => {
    expect(additionalConfigLocation('/a b/c.properties')).toBe('optional:file:/a b/c.properties')
  })
})

describe('datasetFailure / datasetFailureMessage', () => {
  const health = (dataset: Record<string, unknown>) =>
    JSON.stringify({ status: 'DOWN', components: { devDataset: dataset } })

  it('reads the reason of a dataset that is DOWN in the health of AgentOS', () => {
    expect(datasetFailure(health({ status: 'DOWN', details: { reason: 'failed: namespace' } }))).toBe(
      'failed: namespace'
    )
    expect(datasetFailure(health({ status: 'DOWN' }))).toBe('no reason given')
  })

  it('keeps waiting for a dataset that is not applied yet (OUT_OF_SERVICE) or is fine (UP)', () => {
    expect(datasetFailure(health({ status: 'OUT_OF_SERVICE', details: { reason: 'not applied yet' } }))).toBeUndefined()
    expect(datasetFailure(health({ status: 'UP' }))).toBeUndefined()
  })

  it('says nothing for a health without the dataset, or that is not JSON (a stack with the dataset off, a starting AgentOS)', () => {
    expect(
      datasetFailure(JSON.stringify({ status: 'DOWN', components: { neo4j: { status: 'DOWN' } } }))
    ).toBeUndefined()
    expect(datasetFailure('<html>starting</html>')).toBeUndefined()
    expect(datasetFailure('')).toBeUndefined()
  })

  it('names the dataset, the reason and the log to read', () => {
    expect(datasetFailureMessage('failed: namespace', '/s/logs/agentos.log')).toBe(
      'dev dataset failed (failed: namespace): see the [DevDataset] lines of /s/logs/agentos.log'
    )
  })
})

describe('serviceWindowArgs', () => {
  const command = { window: 'agentos', cwd: '/w', env: { A: 'b' }, argv: ['echo', 'hi'] }
  const baseEnv = { PATH: '/bin' }

  it('chains new-window, remain-on-exit and pipe-pane in ONE tmux call, with `;` as separate elements', () => {
    const args = serviceWindowArgs('dev-w', command, '/logs/agentos.log', baseEnv)
    expect(args).toEqual([
      ...['new-window', '-d', '-t', 'dev-w:', '-n', 'agentos', shellCommand(command, baseEnv)],
      ';',
      ...['set-option', '-w', '-t', 'dev-w:agentos', 'remain-on-exit', 'on'],
      ';',
      ...['pipe-pane', '-o', '-t', 'dev-w:agentos', "cat >> '/logs/agentos.log'"],
    ])
    expect(args.filter((a) => a === ';')).toHaveLength(2)
  })

  it('quotes a log path holding a space and a quote', () => {
    const args = serviceWindowArgs('dev-w', command, "/my logs/it's.log", baseEnv)
    expect(args[args.length - 1]).toBe("cat >> '/my logs/it'\\''s.log'")
  })
})

describe('windowState', () => {
  it('is missing when tmux cannot find the window', () => {
    expect(windowState(false, '')).toBe('missing')
    expect(windowState(false, '1')).toBe('missing')
  })

  it('is dead for a pane kept by remain-on-exit, alive otherwise', () => {
    expect(windowState(true, '1\n')).toBe('dead')
    expect(windowState(true, '0\n')).toBe('alive')
  })
})

describe('parsePsTable', () => {
  it('reads whitespace separated pid/ppid pairs and ignores the other lines', () => {
    const output = '    1     0\n  200   1\nbad line\n\n 300 abc\n  4 5 6\n 400   200  \n'
    expect(parsePsTable(output)).toEqual([
      { pid: 1, ppid: 0 },
      { pid: 200, ppid: 1 },
      { pid: 400, ppid: 200 },
    ])
  })
})

describe('descendants', () => {
  const table = [
    { pid: 1, ppid: 0 },
    { pid: 10, ppid: 1 },
    { pid: 11, ppid: 10 },
    { pid: 12, ppid: 11 },
    { pid: 20, ppid: 1 },
    { pid: 30, ppid: 99 },
  ]

  it('returns the roots and all their transitive children, and nothing else', () => {
    expect(descendants(table, [10]).sort((a, b) => a - b)).toEqual([10, 11, 12])
    expect(descendants(table, [10, 30]).sort((a, b) => a - b)).toEqual([10, 11, 12, 30])
  })

  it('keeps a root that is not in the table, and returns nothing for no root', () => {
    expect(descendants(table, [777])).toEqual([777])
    expect(descendants(table, [])).toEqual([])
  })

  it('has no duplicates, even for overlapping roots', () => {
    const result = descendants(table, [10, 11, 10])
    expect(new Set(result).size).toBe(result.length)
  })

  it('survives a cycle', () => {
    const cycle = [
      { pid: 5, ppid: 6 },
      { pid: 6, ppid: 5 },
    ]
    expect(descendants(cycle, [5]).sort((a, b) => a - b)).toEqual([5, 6])
  })
})

describe('panePids', () => {
  it('lists the pane pids of every window but the excluded one', () => {
    const output = 'supervisor 100\nagentos 200\nserver 300\nbroken\n'
    expect(panePids(output, 'supervisor')).toEqual([200, 300])
  })
})

describe('stopCommand', () => {
  it('replays `down` for the prefix, to run from the repository', () => {
    expect(stopCommand('p')).toEqual(['pnpm', 'exec', 'tsx', 'scripts/dev-stack.ts', 'down', '--prefix', 'p'])
  })

  it('is parsed back by parseArgs into the same session', () => {
    const prefix = sanitisePrefix('My Agent.1')
    const options = parseArgs(stopCommand(prefix).slice(4))
    expect(options).toMatchObject({ command: 'down', prefix })
    expect(sessionName(options.prefix as string)).toBe(sessionName('My Agent.1'))
  })
})

describe('shellQuote / shellCommand', () => {
  it('single-quotes and escapes embedded quotes', () => {
    expect(shellQuote('plain')).toBe("'plain'")
    expect(shellQuote("it's")).toBe("'it'\\''s'")
  })

  it('builds cd && env -i K=v argv with a path holding a space and a quote', () => {
    const command = shellCommand(
      {
        cwd: "/my work/it's here",
        env: { A: 'x y', B: "o'k" },
        argv: ['echo', 'a b', "c'd"],
      },
      {}
    )
    expect(command).toBe("cd '/my work/it'\\''s here' && env -i A='x y' B='o'\\''k' 'echo' 'a b' 'c'\\''d'")
  })

  it('is understood by a real shell: the values come back unchanged', () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "dev stack's "))
    try {
      const out = execFileSync(
        'sh',
        [
          '-c',
          shellCommand(
            {
              cwd: dir,
              env: { V: "a 'b' $HOME" },
              // pwd -P: tmpdir may sit behind a symlink (/var -> /private/var on macOS).
              argv: ['sh', '-c', 'printf "%s|%s" "$V" "$(pwd -P)"'],
            },
            { PATH: process.env['PATH'] }
          ),
        ],
        { encoding: 'utf8' }
      )
      expect(out).toBe(`a 'b' $HOME|${fs.realpathSync(dir)}`)
    } finally {
      fs.rmSync(dir, { recursive: true, force: true })
    }
  })

  it('starts from an empty environment: a real shell sees only the allowlist and the explicit env', () => {
    const out = execFileSync(
      'sh',
      [
        '-c',
        shellCommand(
          { cwd: os.tmpdir(), env: { X: '1' }, argv: ['sh', '-c', 'printf "%s|%s|%s" "$X" "$PATH" "${LEAK-unset}"'] },
          { PATH: process.env['PATH'], LEAK: 'secret' }
        ),
      ],
      { encoding: 'utf8' }
    )
    expect(out).toBe(`1|${process.env['PATH']}|unset`)
  })
})

describe('cleanEnvironment', () => {
  const inherited = {
    PATH: '/bin',
    HOME: '/home/u',
    AGENTOS_SECURITY_MODE: 'auth',
    AGENTOS_ENCRYPTION_KEY: 'k',
    AGENTOS_SECURITY_GATEWAY_TOKEN: 't',
    FACTORY_SECURITY_MODE: 'auth',
    SPRING_PROFILES_ACTIVE: 'x',
  }

  it('keeps the allowlisted variables of the base environment and drops every other one', () => {
    expect(cleanEnvironment(inherited, {})).toEqual({ PATH: '/bin', HOME: '/home/u' })
  })

  it('does not let an inherited AGENTOS_SECURITY_MODE or AGENTOS_ENCRYPTION_KEY reach a command, PATH does', () => {
    const command = { cwd: '/w', env: { A: 'b' }, argv: ['echo'] }
    const line = shellCommand(command, inherited)
    expect(line).toContain("PATH='/bin'")
    expect(line).not.toMatch(/AGENTOS_SECURITY_MODE|AGENTOS_ENCRYPTION_KEY|GATEWAY_TOKEN|FACTORY_SECURITY_MODE|SPRING_/)
    const input = {
      repo: '/w',
      base: agentBlocks()[0] as number,
      layout: stackLayout('/w', 'p'),
      agentosJar: '/a.jar',
      factoryJar: '/f.jar',
      java: '/java',
    }
    const all = serviceCommands(input)
    for (const window of all) {
      const env = cleanEnvironment(inherited, window.env)
      expect(env['AGENTOS_SECURITY_GATEWAY_TOKEN']).toBeUndefined()
      expect(env['SPRING_PROFILES_ACTIVE']).toBeUndefined()
      expect(env['PATH']).toBe('/bin')
    }
    // The security of the services is the launcher's, whatever the caller exports.
    const agentos = all[0] as ServiceCommand
    expect(cleanEnvironment(inherited, agentos.env)).toMatchObject({
      AGENTOS_SECURITY_MODE: 'local',
      AGENTOS_ENCRYPTION_KEY: 'NONE',
    })
    expect(cleanEnvironment(inherited, (all[1] as ServiceCommand).env)['FACTORY_SECURITY_MODE']).toBe('local')
  })

  it('lets the explicit env win over the allowlist', () => {
    expect(cleanEnvironment({ PATH: '/bin', HOME: '/home/u' }, { PATH: '/custom' })).toEqual({
      PATH: '/custom',
      HOME: '/home/u',
    })
  })

  it('skips an unset or empty variable', () => {
    expect(cleanEnvironment({ PATH: undefined, HOME: '' }, {})).toEqual({})
  })

  it('allowlists the proxy variables in both cases, and no secret-bearing prefix', () => {
    expect(INHERITED_ENV_ALLOWLIST).toEqual(
      expect.arrayContaining(['HTTPS_PROXY', 'https_proxy', 'NO_PROXY', 'no_proxy', 'PATH', 'HOME'])
    )
    expect(INHERITED_ENV_ALLOWLIST.some((name) => /^(AGENTOS|FACTORY|CODAY|SPRING)_/.test(name))).toBe(false)
  })
})

describe('readyChecks', () => {
  const base = agentBlocks()[0] as number
  const p = portsFor(base)

  it('polls the health of every service, then the two apps Express serves', () => {
    expect(readyChecks(base)).toEqual([
      { service: 'agentos', window: 'agentos', url: `http://127.0.0.1:${p.agentos}/management/health` },
      { service: 'factory', window: 'factory', url: `http://127.0.0.1:${p.factory}/actuator/health` },
      { service: 'server', window: 'server', url: `http://127.0.0.1:${p.server}/api/setup/status` },
      { service: 'client', window: 'server', url: `http://127.0.0.1:${p.server}/` },
      { service: 'cockpit', window: 'server', url: `http://127.0.0.1:${p.server}/factory/` },
    ])
  })

  it('attributes every check to an existing window, the apps to the Express one', () => {
    for (const check of readyChecks(base)) expect(WINDOWS).toContain(check.window)
    expect(
      readyChecks(base)
        .filter((c) => c.window === 'server')
        .map((c) => c.service)
    ).toEqual(['server', 'client', 'cockpit'])
  })
})

describe('summary', () => {
  const base = agentBlocks()[0] as number
  const p = portsFor(base)
  const layout = stackLayout('/w', 'p')
  const now = new Date('2026-01-01T10:00:00.000Z')
  const input = { base, layout, session: 'dev-p', prefix: 'p', repo: '/w', now, ttlSeconds: 3600, dataset: true }

  it('describes a ready stack', () => {
    expect(summary({ ...input, status: 'ready' })).toEqual({
      status: 'ready',
      url: `http://localhost:${p.server}/`,
      cockpitUrl: `http://localhost:${p.server}/factory/`,
      block: base,
      ports: {
        server: p.server,
        agentos: p.agentos,
        factory: p.factory,
        bolt: p.bolt,
        marker: markerPort(base),
      },
      session: 'dev-p',
      windows: ['agentos', 'factory', 'server'],
      prefix: 'p',
      repo: '/w',
      dataDir: layout.root,
      agentosData: layout.agentosData,
      dataset: true,
      logs: layout.logsDir,
      expiresAt: '2026-01-01T11:00:00.000Z',
      security: 'local',
      stop: "pnpm dev:stack down --prefix 'p'",
    })
  })

  it('quotes the prefix in the stop command', () => {
    expect(summary({ ...input, status: 'ready', prefix: "it's" })['stop']).toBe(
      "pnpm dev:stack down --prefix 'it'\\''s'"
    )
  })

  it('reports the AgentOS database in use, the targeted one included', () => {
    expect(summary({ ...input, status: 'ready' })['agentosData']).toBe(layout.agentosData)
    const targeted = stackLayout('/w', 'p', { agentosData: '/elsewhere/db' })
    expect(summary({ ...input, layout: targeted, status: 'ready' })['agentosData']).toBe('/elsewhere/db')
  })

  it('reports whether the dev dataset is loaded', () => {
    expect(summary({ ...input, status: 'ready' })['dataset']).toBe(true)
    expect(summary({ ...input, status: 'ready', dataset: false })['dataset']).toBe(false)
  })

  it('has no worktree in its JSON', () => {
    expect(JSON.stringify(summary({ ...input, status: 'ready' }))).not.toMatch(/worktree/i)
  })

  it('has no expiry when the ttl is 0', () => {
    expect(summary({ ...input, status: 'ready', ttlSeconds: 0 })['expiresAt']).toBeNull()
  })

  it('names the failed service, its log and the error on failure', () => {
    const failed = summary({ ...input, status: 'failed', failedService: 'factory', error: 'boom' })
    expect(failed['status']).toBe('failed')
    expect(failed['failedService']).toBe('factory')
    expect(failed['log']).toBe(logFile(layout, 'factory'))
    expect(failed['error']).toBe('boom')
  })

  it('omits the failure fields on success', () => {
    const ready = summary({ ...input, status: 'ready' })
    expect(ready).not.toHaveProperty('failedService')
    expect(ready).not.toHaveProperty('log')
    expect(ready).not.toHaveProperty('error')
  })

  it('is one JSON line', () => {
    expect(JSON.stringify(summary({ ...input, status: 'ready' }))).not.toContain('\n')
  })
})

describe('supervisorScript', () => {
  it('is valid JavaScript', () => {
    expect(() => new vm.Script(supervisorScript())).not.toThrow()
  })

  it('reads its inputs from the environment and the three outcomes of the contract', () => {
    const script = supervisorScript()
    for (const needle of [
      'MARKER_PORT',
      'TTL_SECONDS',
      'STOP_COMMAND_JSON',
      'STOP_CWD',
      'detached',
      'process.exit(2)',
      "'reserved'",
      '127.0.0.1',
    ])
      expect(script).toContain(needle)
  })

  it('no longer kills the session itself: `down` does, through the stop command', () => {
    expect(supervisorScript()).not.toContain('kill-session')
  })

  it('exits 2 when the marker port is taken, prints reserved otherwise', () => {
    return new Promise<void>((resolve, reject) => {
      const holder = net.createServer()
      holder.listen(0, '127.0.0.1', () => {
        const port = (holder.address() as net.AddressInfo).port
        const taken = spawnSync(process.execPath, ['-e', supervisorScript()], {
          env: { ...process.env, MARKER_PORT: String(port), TTL_SECONDS: '0' },
          encoding: 'utf8',
          timeout: 10000,
        })
        holder.close(() => {
          try {
            expect(taken.status).toBe(2)
          } catch (error) {
            return reject(error)
          }
          const free = spawn(process.execPath, ['-e', supervisorScript()], {
            env: { ...process.env, MARKER_PORT: String(port), TTL_SECONDS: '0' },
          })
          let out = ''
          free.stdout.on('data', (chunk) => {
            out += String(chunk)
            if (out.includes('reserved')) {
              free.kill()
              resolve()
            }
          })
          free.on('error', reject)
        })
      })
    })
  })
})

describe('dev-stack launcher sources', () => {
  it.each(['dev-stack.ts', 'utils/dev-stack-helpers.ts'])('%s does not know about git worktrees', (file) => {
    expect(fs.readFileSync(path.join(__dirname, file), 'utf8')).not.toMatch(/worktree/i)
  })

  it.each(['dev-stack.ts', 'utils/dev-stack-helpers.ts'])(
    '%s holds no port literal (derived from port-scheme)',
    (file) => {
      const code = fs
        .readFileSync(path.join(__dirname, file), 'utf8')
        .split('\n')
        .filter((line) => !/^\s*(#|\/\/|\*|\/\*)/.test(line))
        .join('\n')
      expect(code.match(/\b[345]\d{3}\b/g) ?? []).toEqual([])
    }
  )
})
