/**
 * Helpers for the `web:local` packaged stack. No import-time side effects or `import.meta` (CommonJS tests).
 */

import * as path from 'path'
import * as fs from 'fs'
import { createPrivateKey, createPublicKey, generateKeyPairSync, randomUUID } from 'node:crypto'

export const NPM_PACKAGES = [
  { name: '@whoz-oss/coday-client', dir: 'apps/client/dist' },
  { name: '@whoz-oss/coday-factory-cockpit', dir: 'apps/factory-cockpit/dist' },
  { name: '@whoz-oss/coday-server', dir: 'apps/server/dist' },
  { name: '@whoz-oss/coday-web', dir: 'apps/web' },
] as const

/**
 * Plugin artifact ids among the entries of `<workspace>/<kind>/`: every `<kind>-<name>-plugin` directory, the same
 * naming rule `selectArtifacts` (apps/server/src/lib/jar-set.ts) applies to a release manifest. Nothing is listed by
 * hand: a plugin added to (or removed from) the repository is picked up by `web:local` without touching the script.
 * Shared libs (`agentos-git`) and the services do not match.
 */
export function pluginArtifactIds(
  kind: 'agentos' | 'factory',
  entries: string[],
  hasBuildFile: (relativePath: string) => boolean = () => true
): string[] {
  const prefix = `${kind}-`
  const suffix = '-plugin'
  return (
    entries
      .filter(
        (entry) => entry.startsWith(prefix) && entry.endsWith(suffix) && entry.length > prefix.length + suffix.length
      )
      // A branch switch can leave .gradle/ and even old JARs behind without a plugin project.
      .filter((entry) => ['build.gradle.kts', 'build.gradle'].some((file) => hasBuildFile(path.join(entry, file))))
      .sort()
  )
}

/** Name of the persistent root directory, created in the user's home. */
export const DEFAULT_LOCAL_DIRNAME = '.coday-local'

/** The signed pilot is explicit; normal web launches never discover keys or invoke a provider. */
export function pilotSettings(home: string, root: string, env: NodeJS.ProcessEnv) {
  const dir =
    root === path.join(home, DEFAULT_LOCAL_DIRNAME)
      ? path.join(home, '.coday-environments')
      : path.join(root, 'environments')
  const key = env['AGENTOS_ENV_SIGNING_FILE'] ?? path.join(dir, 'agentos.key')
  const policy = env['AGENTOS_ENV_POLICY_FILE'] ?? path.join(dir, 'policy.conf')
  if (!path.isAbsolute(key) || !path.isAbsolute(policy))
    throw new Error('Environment key and policy paths must be absolute')
  if (path.resolve(key) === path.resolve(policy)) throw new Error('Environment key and policy must be separate files')
  return { AGENTOS_ENV_SIGNING_FILE: key, AGENTOS_ENV_POLICY_FILE: policy }
}

/** An explicit first-run grant, never a wildcard. Reject placeholders and ambiguous separators. */
export function pilotGrant(
  namespace: string,
  integration: string,
  profile: string,
  agent: string,
  mode = 'HTTP'
): string {
  if (mode !== 'HTTP' && mode !== 'EXECUTION') throw new Error('Expected HTTP or EXECUTION')
  if (!/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(namespace)) throw new Error('Expected a namespace UUID')
  if (!/^[A-Z][A-Z0-9_]*$/.test(integration)) throw new Error('Expected an integration name such as APP_HTTP')
  if (!/^[a-z][a-z0-9-]{0,40}$/.test(profile)) throw new Error('Invalid catalogue profile')
  if (!agent.trim() || /[|<>*\r\n]/.test(agent)) throw new Error('Expected an exact agent name')
  return [namespace, integration, profile, agent.trim(), ...(mode === 'EXECUTION' ? [mode] : [])].join('|')
}

/** Append only to a local policy. Never replace existing grants or follow a policy symlink. */
export function savePilotGrant(policy: string, rule: string): void {
  fs.mkdirSync(path.dirname(policy), { recursive: true, mode: 0o700 })
  const stat = fs.lstatSync(policy, { throwIfNoEntry: false })
  if (stat && !stat.isFile()) throw new Error('Expected a regular policy file')
  const existing = stat ? fs.readFileSync(policy, 'utf8') : ''
  if (!existing.split(/\r?\n/).includes(rule)) {
    fs.appendFileSync(policy, `${existing && !existing.endsWith('\n') ? '\n' : ''}${rule}\n`, { mode: 0o600 })
  }
}

/** Keep the original PKCS#8 / SPKI formats. Never rotate an existing identity implicitly. */
export function localVerificationKey(file: string, workspace: string): string {
  const dir = path.dirname(file)
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 })
  if (isInside(fs.realpathSync(dir), fs.realpathSync(workspace)))
    throw new Error('Keep signing keys outside the checkout')
  const pub = `${file}.pub`
  const keyStat = fs.lstatSync(file, { throwIfNoEntry: false })
  const pubStat = fs.lstatSync(pub, { throwIfNoEntry: false })
  if (!keyStat && !pubStat) {
    const pair = generateKeyPairSync('ed25519')
    fs.writeFileSync(file, pair.privateKey.export({ type: 'pkcs8', format: 'der' }), { flag: 'wx', mode: 0o600 })
    fs.writeFileSync(pub, pair.publicKey.export({ type: 'spki', format: 'der' }), { flag: 'wx', mode: 0o600 })
  } else if (!keyStat?.isFile() || !pubStat?.isFile()) {
    throw new Error('Restore both local signing files before starting environments')
  }
  const key = createPrivateKey({ key: fs.readFileSync(file), type: 'pkcs8', format: 'der' })
  const verification = createPublicKey(key).export({ type: 'spki', format: 'der' })
  if (key.asymmetricKeyType !== 'ed25519' || !verification.equals(fs.readFileSync(pub)))
    throw new Error('Invalid local key pair')
  return verification.toString('base64')
}

export function localInstallation(file: string, active: string): string {
  const stored = fs.existsSync(file) ? fs.readFileSync(file, 'utf8').trim() : undefined
  const id = stored ?? (active || randomUUID())
  if (!/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/.test(id) || (active && active !== id)) {
    throw new Error('Invalid installation ID or another installation already owns the gateway')
  }
  if (!stored) fs.writeFileSync(file, `${id}\n`, { mode: 0o600, flag: 'wx' })
  return id
}

export type RootSource = 'CODAY_LOCAL_DIR' | 'CODAY_FIRST_RUN_DIR (deprecated, use CODAY_LOCAL_DIR)' | 'default'

/**
 * Root of the local stack: `CODAY_LOCAL_DIR`, else the deprecated `CODAY_FIRST_RUN_DIR`, else `~/.coday-local`.
 * Persistent by default: the same root is reused by every run.
 */
export function resolveLocalRoot(env: NodeJS.ProcessEnv, home: string): { root: string; source: RootSource } {
  if (env['CODAY_LOCAL_DIR']) return { root: path.resolve(env['CODAY_LOCAL_DIR']), source: 'CODAY_LOCAL_DIR' }
  if (env['CODAY_FIRST_RUN_DIR']) {
    return {
      root: path.resolve(env['CODAY_FIRST_RUN_DIR']),
      source: 'CODAY_FIRST_RUN_DIR (deprecated, use CODAY_LOCAL_DIR)',
    }
  }
  return { root: path.join(home, DEFAULT_LOCAL_DIRNAME), source: 'default' }
}

/** Layout under the root. `config` is the --configDir, `filesFolder` is what the wizard proposes instead of ~/Coday. */
export function localLayout(root: string) {
  return {
    packs: path.join(root, 'packs'),
    install: path.join(root, 'install'),
    config: path.join(root, 'config'),
    files: path.join(root, 'files'),
    filesFolder: path.join(root, 'files', 'Coday'),
  }
}

const isInside = (child: string, parent: string): boolean => {
  const relative = path.relative(parent, child)
  return relative === '' || (!relative.startsWith('..') && !path.isAbsolute(relative))
}

/**
 * Why this root must never be used, or undefined when it is fine. The script deletes things under the root
 * (`packs/`, `install/`, and `config/` + `files/` with --fresh, everything with --clean): it must never be able
 * to reach the real `~/.coday`, `~/Coday`, the home itself, the filesystem root or the repository.
 */
export function unsafeRootReason(root: string, home: string, extraProtected: string[] = []): string | undefined {
  const resolved = path.resolve(root)
  if (path.parse(resolved).root === resolved) return 'it is the filesystem root'
  const protectedPaths = [
    [home, 'your home directory'],
    [path.join(home, '.coday'), '~/.coday'],
    [path.join(home, 'Coday'), '~/Coday'],
    ...extraProtected.map((p): [string, string] => [p, p]),
  ] as const
  for (const [protectedPath, label] of protectedPaths) {
    if (isInside(resolved, protectedPath) && protectedPath !== home) return `it is ${label} or inside it`
    if (isInside(protectedPath, resolved)) return `it is, or contains, ${label}`
  }
  return undefined
}

/** True when the parsed `web-setup.json` says the first-run wizard was completed. */
export const isSetupDone = (webSetup: unknown): boolean =>
  !!webSetup && typeof webSetup === 'object' && (webSetup as { setupDone?: unknown }).setupDone === true

/** `@whoz-oss/coday-client` -> `whoz-oss-coday-client-` (the prefix of the file name `pnpm pack` writes). */
export const tarballPrefix = (packageName: string): string => `${packageName.replace('@', '').replace('/', '-')}-`

/** package.json of the throwaway install: direct file deps + overrides so inner deps resolve to the tarballs too. */
export function installManifest(tarballs: Record<string, string>): Record<string, unknown> {
  const specs = Object.fromEntries(Object.entries(tarballs).map(([name, file]) => [name, `file:${file}`]))
  return { name: 'coday-web-local', version: '0.0.0', private: true, dependencies: specs, overrides: specs }
}

/** Where a built JAR is expected, relative to the workspace root. */
export function builtJarGlob(kind: 'agentos' | 'factory', artifactId: string): { dir: string; startsWith: string } {
  return { dir: path.join(kind, artifactId, 'build', 'libs'), startsWith: artifactId }
}

/** Layout of a hand-placed JAR for the `dev` version sentinel (see apps/server/src/lib/jar-set.ts). */
export function devJarTarget(configDir: string, kind: 'agentos' | 'factory', artifactId: string): string {
  const isService = artifactId === `${kind}-service`
  return isService
    ? path.join(configDir, kind, `${artifactId}-dev.jar`)
    : path.join(configDir, kind, 'plugins', `${artifactId}-dev.jar`)
}
