import * as path from 'path'
import * as fs from 'fs'
import * as os from 'os'
import {
  builtJarGlob,
  devJarTarget,
  installManifest,
  isSetupDone,
  localLayout,
  localInstallation,
  localVerificationKey,
  NPM_PACKAGES,
  pluginArtifactIds,
  pilotGrant,
  pilotSettings,
  savePilotGrant,
  resolveLocalRoot,
  tarballPrefix,
  unsafeRootReason,
} from './utils/web-local-helpers'

describe('web-local helpers', () => {
  it('reuses the existing local pilot without exports and isolates custom roots', () => {
    const home = path.resolve('fake-home')
    const defaults = pilotSettings(home, path.join(home, '.coday-local'), {})
    expect(defaults.AGENTOS_ENV_SIGNING_FILE).toBe(path.join(home, '.coday-environments', 'agentos.key'))
    expect(defaults.AGENTOS_ENV_POLICY_FILE).toBe(path.join(home, '.coday-environments', 'policy.conf'))
    expect(pilotSettings(home, path.join(home, 'other'), {}).AGENTOS_ENV_POLICY_FILE).not.toBe(
      defaults.AGENTOS_ENV_POLICY_FILE
    )
    expect(() => pilotSettings(home, home, { AGENTOS_ENV_POLICY_FILE: 'relative' })).toThrow()
  })

  it('creates a private policy once and preserves prior grants on restart', () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'pilot-test-'))
    try {
      const file = path.join(dir, 'local', 'policy.conf')
      const ns = '00000000-0000-0000-0000-000000000001'
      const first = pilotGrant(ns, 'ONE', 'example', 'Operator')
      const next = pilotGrant(ns, 'TWO', 'example', 'Operator')
      savePilotGrant(file, first)
      savePilotGrant(file, first)
      savePilotGrant(file, next)
      expect(fs.readFileSync(file, 'utf8')).toEqual(`${first}\n${next}\n`)
      if (process.platform !== 'win32') expect(fs.statSync(file).mode & 0o077).toBe(0)
    } finally {
      fs.rmSync(dir, { recursive: true, force: true })
    }
  })

  it('keeps the installation and signing identity stable and rejects conflicting or incomplete state', () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'env-local-'))
    try {
      const workspace = path.join(dir, 'repo')
      fs.mkdirSync(workspace)
      const file = path.join(dir, 'id')
      const id = localInstallation(file, '')
      expect(localInstallation(file, id)).toBe(id)
      expect(() => localInstallation(file, 'conflict')).toThrow()
      const key = path.join(dir, 'agentos.key')
      const first = localVerificationKey(key, workspace)
      expect(localVerificationKey(key, workspace)).toBe(first)
      expect(() => localVerificationKey(path.join(workspace, 'key'), workspace)).toThrow()
      fs.unlinkSync(`${key}.pub`)
      expect(() => localVerificationKey(key, workspace)).toThrow()
    } finally {
      fs.rmSync(dir, { recursive: true, force: true })
    }
  })

  it('only emits an exact, single-line local grant', () => {
    const ns = '00000000-0000-0000-0000-000000000001'
    expect(pilotGrant(ns, 'APP_HTTP', 'example', 'My Agent')).toBe(`${ns}|APP_HTTP|example|My Agent`)
    expect(pilotGrant(ns, 'BOX', 'sandbox', 'Dev', 'EXECUTION')).toBe(`${ns}|BOX|sandbox|Dev|EXECUTION`)
    expect(() => pilotGrant(ns, 'BOX', 'sandbox', 'Dev', '*')).toThrow()
    expect(() => pilotGrant('<UUID_NAMESPACE>', 'APP_HTTP', 'example', 'Agent')).toThrow()
    for (const name of ['*', 'agent|other', 'agent\nother', '<NAME>']) {
      expect(() => pilotGrant(ns, 'APP_HTTP', 'example', name)).toThrow()
    }
  })
  it('packs the four npm packages of the published runtime', () => {
    expect(NPM_PACKAGES.map((p) => p.name)).toEqual([
      '@whoz-oss/coday-client',
      '@whoz-oss/coday-factory-cockpit',
      '@whoz-oss/coday-server',
      '@whoz-oss/coday-web',
    ])
  })

  it('derives the tarball prefix pnpm pack uses', () => {
    expect(tarballPrefix('@whoz-oss/coday-client')).toBe('whoz-oss-coday-client-')
    expect(tarballPrefix('@whoz-oss/coday-web')).toBe('whoz-oss-coday-web-')
  })

  it('installs the tarballs directly and forces inner dependencies onto them (no registry lookup)', () => {
    const manifest = installManifest({
      '@whoz-oss/coday-web': '/p/web.tgz',
      '@whoz-oss/coday-server': '/p/server.tgz',
    }) as {
      dependencies: Record<string, string>
      overrides: Record<string, string>
    }
    expect(manifest.dependencies['@whoz-oss/coday-web']).toBe('file:/p/web.tgz')
    expect(manifest.overrides).toEqual(manifest.dependencies)
  })

  it('looks for JARs in the Gradle build/libs of the project', () => {
    expect(builtJarGlob('agentos', 'agentos-service')).toEqual({
      dir: path.join('agentos', 'agentos-service', 'build', 'libs'),
      startsWith: 'agentos-service',
    })
    expect(builtJarGlob('factory', 'factory-forge-plugin').dir).toBe(
      path.join('factory', 'factory-forge-plugin', 'build', 'libs')
    )
  })

  it('places JARs in the `dev` sentinel layout jar-set.ts expects: service at the root, plugins in plugins/', () => {
    expect(devJarTarget('/c', 'agentos', 'agentos-service')).toBe(path.join('/c', 'agentos', 'agentos-service-dev.jar'))
    expect(devJarTarget('/c', 'agentos', 'agentos-bash-plugin')).toBe(
      path.join('/c', 'agentos', 'plugins', 'agentos-bash-plugin-dev.jar')
    )
    expect(devJarTarget('/c', 'factory', 'factory-service')).toBe(path.join('/c', 'factory', 'factory-service-dev.jar'))
  })

  it('never places a JAR outside the jar directories, so the data dirs of a kept config are left alone', () => {
    for (const kind of ['agentos', 'factory'] as const) {
      for (const artifactId of [`${kind}-service`, `${kind}-some-plugin`]) {
        const target = devJarTarget('/c', kind, artifactId)
        expect(path.relative(path.join('/c', kind, 'data'), target).startsWith('..')).toBe(true)
        expect(target.endsWith('-dev.jar')).toBe(true)
      }
    }
  })

  it('ignores stale plugin folders but keeps Gradle projects even before they produce a JAR', () => {
    const files = new Set([
      path.join('agentos-old-plugin', '.gradle', 'cache'),
      path.join('agentos-old-plugin', 'build', 'libs', 'old.jar'),
      path.join('agentos-new-plugin', 'build.gradle.kts'),
      path.join('agentos-other-plugin', 'build.gradle'),
    ])
    const entries = ['agentos-old-plugin', 'agentos-new-plugin', 'agentos-other-plugin']
    expect(pluginArtifactIds('agentos', entries, (file) => files.has(file))).toEqual([
      'agentos-new-plugin',
      'agentos-other-plugin',
    ])
  })

  it('derives the plugins from what the repository holds, whatever their name', () => {
    const agentosEntries = [
      'agentos-service',
      'agentos-sdk',
      'agentos-git', // shared lib, not a plugin
      'agentos-plugins-filesystem', // not named <kind>-<name>-plugin
      'agentos-git-plugin',
      'agentos-bash-plugin',
      'agentos-brand-new-plugin',
      'factory-forge-plugin', // other platform
      'docs',
    ]
    expect(pluginArtifactIds('agentos', agentosEntries)).toEqual([
      'agentos-bash-plugin',
      'agentos-brand-new-plugin',
      'agentos-git-plugin',
    ])
    expect(pluginArtifactIds('factory', ['factory-service', 'factory-forge-plugin', 'agentos-bash-plugin'])).toEqual([
      'factory-forge-plugin',
    ])
    expect(pluginArtifactIds('factory', [])).toEqual([])
  })
})

describe('local root', () => {
  const home = '/home/me'

  it('defaults to the persistent ~/.coday-local', () => {
    expect(resolveLocalRoot({}, home)).toEqual({ root: path.join(home, '.coday-local'), source: 'default' })
  })

  it('honours CODAY_LOCAL_DIR, which wins over the deprecated CODAY_FIRST_RUN_DIR', () => {
    expect(resolveLocalRoot({ CODAY_LOCAL_DIR: '/x/local', CODAY_FIRST_RUN_DIR: '/x/old' }, home)).toEqual({
      root: '/x/local',
      source: 'CODAY_LOCAL_DIR',
    })
  })

  it('still honours the deprecated CODAY_FIRST_RUN_DIR and says so', () => {
    const resolved = resolveLocalRoot({ CODAY_FIRST_RUN_DIR: '/x/old' }, home)
    expect(resolved.root).toBe('/x/old')
    expect(resolved.source).toMatch(/deprecated/)
  })

  it('keeps the layout of the previous script under the root', () => {
    expect(localLayout('/r')).toEqual({
      packs: path.join('/r', 'packs'),
      install: path.join('/r', 'install'),
      config: path.join('/r', 'config'),
      files: path.join('/r', 'files'),
      filesFolder: path.join('/r', 'files', 'Coday'),
    })
  })

  it('accepts roots that are away from the real config', () => {
    expect(unsafeRootReason('/home/me/.coday-local', home)).toBeUndefined()
    expect(unsafeRootReason('/tmp/coday-first-run-e2e-1', home, ['/home/me/dev/coday'])).toBeUndefined()
  })

  it.each([
    ['the filesystem root', '/'],
    ['the home directory', '/home/me'],
    ['a parent of the home directory', '/home'],
    ['~/.coday', '/home/me/.coday'],
    ['inside ~/.coday', '/home/me/.coday/local'],
    ['~/Coday', '/home/me/Coday'],
    ['inside ~/Coday', '/home/me/Coday/x'],
  ])('refuses %s', (_label, root) => {
    expect(unsafeRootReason(root, home)).toBeDefined()
  })

  it('refuses a root that is, contains or lies inside a protected extra path (the repository)', () => {
    expect(unsafeRootReason('/home/me/dev/coday', home, ['/home/me/dev/coday'])).toBeDefined()
    expect(unsafeRootReason('/home/me/dev', home, ['/home/me/dev/coday'])).toBeDefined()
    expect(unsafeRootReason('/home/me/dev/coday/tmp', home, ['/home/me/dev/coday'])).toBeDefined()
  })

  it('knows when the wizard was completed', () => {
    expect(isSetupDone({ identity: { email: 'a@b.c' }, setupDone: true })).toBe(true)
    expect(isSetupDone({ identity: { email: 'a@b.c' } })).toBe(false)
    expect(isSetupDone({ setupDone: 'yes' })).toBe(false)
    expect(isSetupDone(undefined)).toBe(false)
    expect(isSetupDone(null)).toBe(false)
  })
})
