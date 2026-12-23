import path from 'path'
import yargs from 'yargs'
import { hideBin } from 'yargs/helpers'
import os from 'node:os'

// Define the argv type
export interface Argv {
  auth?: boolean
  configDir?: string
  coday_config_dir?: string
  host?: string
  /** `--port`: an explicit Express port, strict. */
  port?: number
  /** yargs boolean negation: `--no-open` gives `open: false`. */
  open?: boolean
  profile?: string
  _: (string | number)[]
  $0: string
}

/**
 * Runtime options needed by the Coday web server.
 *
 * The legacy agent-runtime options (project selection, prompts, one-shot mode,
 * logging, agent folders...) were removed together with the thread-based Coday
 * engine — only what the proxy server itself needs remains.
 */
export interface CodayOptions {
  /** Root config directory (defaults to ~/.coday) — hosts the managed AgentOS/Factory JARs. */
  configDir: string
  /**
   * Whether web auth is enforced: the identity comes from a verified OIDC ID token or Cloudflare Access JWT when one
   * is configured, else from the x-forwarded-email header of the auth proxy.
   */
  auth: boolean
  /**
   * Interface Express listens on. Explicit `--host` / `CODAY_HOST` wins; otherwise loopback, except
   * for `--auth` deployments (behind a reverse proxy, possibly in a container) which listen on all
   * interfaces as they always did.
   */
  host: string
  /** `--port`: explicit Express port (strict: taken, the start fails). Unset: the port scheme decides. */
  port?: number
  /** False with `--no-open` (the Nx `server` task then does not open the browser). Env: CODAY_NO_OPEN. */
  noOpen: boolean
  /** `--profile unmanaged|managed` / `CODAY_PROFILE`: forces the runtime profile (see runtime/profile.ts). Unset: derived. */
  profile?: string
}

/**
 * Parse command line arguments and return Coday options
 *
 * For complete documentation of all command line options, see:
 * docs/02-getting-started/launching.md and apps/web/README.md
 *
 * @returns CodayOptions object
 */
export function parseCodayOptions(
  rawArgs: string[] = hideBin(process.argv),
  env: NodeJS.ProcessEnv = process.env
): CodayOptions {
  // Parse arguments
  const argv: Argv = yargs(rawArgs)
    .option('auth', {
      type: 'boolean',
      description:
        'Enables web auth: identity from a verified OIDC ID token or Cloudflare Access JWT when configured, ' +
        'else from the x-forwarded-email header of the auth proxy',
    })
    .option('configDir', {
      type: 'string',
      description: 'Path to the local .coday config dir',
    })
    .option('host', {
      type: 'string',
      description: 'Interface to listen on (default 127.0.0.1; 0.0.0.0 with --auth). Env: CODAY_HOST',
    })
    .option('port', {
      type: 'number',
      description:
        'Express port, strict (default: the first block of the port scheme of the profile, always the same). Env: PORT',
    })
    .option('open', {
      type: 'boolean',
      description: 'Open the browser when the server is up (Nx mode); --no-open disables it. Env: CODAY_NO_OPEN',
    })
    .option('profile', {
      type: 'string',
      description: 'Force the runtime profile: unmanaged or managed (default: derived). Env: CODAY_PROFILE',
    })
    .help().argv as Argv

  // Set configDir with default value
  const defaultConfigDir = path.join(os.homedir(), '.coday')
  const configDir: string = argv.configDir || argv.coday_config_dir || defaultConfigDir

  const auth: boolean = !!argv.auth
  const host = argv.host || env.CODAY_HOST || (auth ? '0.0.0.0' : '127.0.0.1')
  const profile = argv.profile || env.CODAY_PROFILE || undefined

  return {
    configDir,
    auth,
    host,
    ...(Number.isInteger(argv.port) ? { port: argv.port } : {}),
    noOpen: argv.open === false,
    ...(profile ? { profile } : {}),
  }
}
