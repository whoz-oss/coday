/**
 * How AgentOS and Factory are launched: pure functions turning the runtime facts (ports, secrets,
 * identity, profile) into a spawn specification. Shared by the Nx tasks and the in-process
 * (`--managed`) orchestrator, and unit-tested without spawning anything.
 */

import * as path from 'path'
import { javaBinary } from './java'
import { agentosDataDir, agentosExchangeDir, factoryDataDir } from './paths'
import { isManagedFactoryDisabled } from './factory-option'
import { RuntimeSecrets } from './secrets'
import { RuntimeProfile } from './state'

export interface ServiceSpec {
  name: 'agentos' | 'factory'
  bin: string
  args: string[]
  env: NodeJS.ProcessEnv
  cwd: string
  port: number
  healthUrl: string
}

export const LOOPBACK = '127.0.0.1'

interface CommonInput {
  configDir: string
  version: string
  profile: RuntimeProfile
  baseEnv: NodeJS.ProcessEnv
}

export interface AgentosSpecInput extends CommonInput {
  port: number
  boltPort: number
  expressPort: number
  /**
   * Port of the managed Factory. When set (and the managed Factory is not disabled), AgentOS learns where the
   * Factory is through `FACTORY_URL`, which integrations reference as the `{{FACTORY_URL}}` token: the Express
   * port in the `unmanaged` profile (its /api/factory proxy adds the caller identity the `auth` Factory requires),
   * this port in the `managed` profile.
   */
  factoryPort?: number
  /** Bootstrap admin (unmanaged profile). */
  identityEmail?: string
  secrets?: RuntimeSecrets
}

export function agentosJarPath(configDir: string, version: string): string {
  return path.join(configDir, 'agentos', `agentos-service-${version}.jar`)
}

export function factoryJarPath(configDir: string, version: string): string {
  return path.join(configDir, 'factory', `factory-service-${version}.jar`)
}

export function buildAgentosSpec(input: AgentosSpecInput): ServiceSpec {
  const { configDir, profile, baseEnv, port, boltPort, expressPort } = input
  const cwd = path.join(configDir, 'agentos')
  const boltPortValue = baseEnv.AGENTOS_PERSISTENCE_EMBEDDED_BOLT_PORT ?? String(boltPort)

  const env: NodeJS.ProcessEnv = {
    ...baseEnv,
    // The callback must point at the actual Express port; an explicit env value wins (reverse proxy).
    AGENTOS_OAUTH_REDIRECT_URI: baseEnv.AGENTOS_OAUTH_REDIRECT_URI ?? `http://localhost:${expressPort}/oauth/callback`,
    // Bolt port of the embedded Neo4j: always passed explicitly (base+7 of the block of the stack, see port-scheme.json;
    // the application-embedded-neo4j.yml default, 7688, is never relied on). SDN must connect to the same one.
    AGENTOS_PERSISTENCE_EMBEDDED_BOLT_PORT: boltPortValue,
    SPRING_NEO4J_URI: baseEnv.SPRING_NEO4J_URI ?? `bolt://localhost:${boltPortValue}`,
  }
  // The Factory URL AgentOS resolves `{{FACTORY_URL}}` to (agentos.integrations.environment-tokens). An explicit
  // value wins (external Factory, reverse proxy); none is invented when the managed Factory is left out.
  // Unmanaged profile: the managed Factory runs in `auth` mode and only Express adds the caller identity
  // (X-External-User-Id, the wizard email) on its /api/factory proxy, so AgentOS goes through Express.
  // Managed profile: the Factory runs in `local` mode (identity headers ignored): AgentOS calls it directly.
  if (!baseEnv.FACTORY_URL && input.factoryPort && !isManagedFactoryDisabled(baseEnv)) {
    const factoryUrlPort = profile === 'unmanaged' ? expressPort : input.factoryPort
    env.FACTORY_URL = `http://${LOOPBACK}:${factoryUrlPort}`
  }
  const args = ['-jar', agentosJarPath(configDir, input.version), `--server.port=${port}`]

  if (profile === 'unmanaged') {
    // `auth` mode trusts identity headers: nothing but loopback may reach AgentOS.
    args.push(`--server.address=${LOOPBACK}`)
    env.AGENTOS_SECURITY_MODE = 'auth'
    if (input.identityEmail) env.AGENTOS_BOOTSTRAP_ADMIN_EXTERNAL_ID = input.identityEmail
    // Data under configDir (the Spring defaults point at ~/.coday whatever --configDir says).
    env.AGENTOS_PERSISTENCE_DATA_DIR = agentosDataDir(configDir)
    env.AGENTOS_EXCHANGE_MOUNT_ROOT = agentosExchangeDir(configDir)
    env.AGENTOS_ENCRYPTION_KEY = input.secrets?.agentosEncryptionKey ?? 'NONE'
    env.AGENTOS_ENCRYPTION_SALT = input.secrets?.agentosEncryptionSalt ?? 'NONE'
    // Auth mode reads identity headers only with the gateway token Express sends.
    if (input.secrets?.gatewayToken) env.AGENTOS_SECURITY_GATEWAY_TOKEN = input.secrets.gatewayToken
  }

  return {
    name: 'agentos',
    bin: javaBinary(baseEnv),
    args,
    env,
    cwd,
    port,
    healthUrl: `http://${LOOPBACK}:${port}/management/health`,
  }
}

export interface FactorySpecInput extends CommonInput {
  port: number
  agentosUrl: string
  secrets?: RuntimeSecrets
}

export function buildFactorySpec(input: FactorySpecInput): ServiceSpec {
  const { configDir, profile, baseEnv, port } = input
  const env: NodeJS.ProcessEnv = { ...baseEnv, AGENTOS_URL: input.agentosUrl }
  const args = [
    '--enable-native-access=ALL-UNNAMED',
    '-jar',
    factoryJarPath(configDir, input.version),
    `--server.port=${port}`,
  ]

  if (profile === 'unmanaged') {
    // Factory reads FACTORY_SECURITY_MODE, NOT AGENTOS_SECURITY_MODE.
    env.FACTORY_SECURITY_MODE = 'auth'
    env.FACTORY_BIND_HOST = LOOPBACK
    // FACTORY_BIND_HOST only feeds Factory's own safety banner: Tomcat still listens on every interface
    // (observed on *:<port>) unless Spring is told. Auth mode trusts identity headers: loopback only.
    args.push(`--server.address=${LOOPBACK}`)
    env.FACTORY_PERSISTENCE_DATA_DIR = factoryDataDir(configDir)
    if (input.secrets) {
      env.FACTORY_FAKE_IDP_SECRET = input.secrets.factoryFakeIdpSecret
      env.FACTORY_ENCRYPTION_KEY = input.secrets.factoryEncryptionKey
      env.FACTORY_ENCRYPTION_SALT = input.secrets.factoryEncryptionSalt
      // The same token both ways: Express -> Factory (identity headers), Factory -> AgentOS (its own calls).
      env.FACTORY_SECURITY_GATEWAY_TOKEN = input.secrets.gatewayToken
      env.AGENTOS_SECURITY_GATEWAY_TOKEN = input.secrets.gatewayToken
    }
  }

  return {
    name: 'factory',
    bin: javaBinary(baseEnv),
    args,
    env,
    cwd: path.join(configDir, 'factory'),
    port,
    healthUrl: `http://${LOOPBACK}:${port}/actuator/health`,
  }
}
