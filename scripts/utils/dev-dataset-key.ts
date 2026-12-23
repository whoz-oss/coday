/**
 * The file that carries the Requesty key of the dev dataset to AgentOS (#2292). Its own module: `dev-stack-helpers.ts` stays
 * free of side effects, and `built-jars.ts` is about JARs.
 *
 * Why a file: a service window is started by `tmux new-window '<shell string>'`, and everything in that string (the
 * environment given to `env -i`, the arguments) is visible in the tmux argv, in the shell's `-c` and in
 * `pane_start_command`, hence in `ps`. A value in the environment of a window is therefore not secret. The key goes to
 * a file in the stack root instead (mode 0600, under `.coday-dev/`, which is gitignored), and the window only carries the
 * PATH of that file, as a Spring Boot additional config location.
 *
 * The key is in plaintext there, and in the Neo4j of the stack once the provider is created (local mode runs with
 * encryption NONE): a dev stack is a throwaway of the developer's machine, not a place for a production key.
 */

import * as fs from 'fs'
import * as path from 'path'

/** `<stack root>/agentos/dev-dataset.properties`. */
export const devDatasetKeyFile = (stackRoot: string): string =>
  path.join(stackRoot, 'agentos', 'dev-dataset.properties')

/** The property `DevDatasetProperties.requestyApiKey` binds (`agentos.dev-dataset.requesty-api-key`). */
const KEY_PROPERTY = 'agentos.dev-dataset.requesty-api-key'

/**
 * One line of a `.properties` file. The value is escaped as the format asks (a backslash, a line break, a leading space),
 * so that what AgentOS reads is exactly the key.
 */
export function devDatasetKeyFileContent(key: string): string {
  const value = key.replace(/\\/g, '\\\\').replace(/\r/g, '\\r').replace(/\n/g, '\\n').replace(/^ /, '\\ ')
  return `${KEY_PROPERTY}=${value}\n`
}

/** What the window gets: the file as an additional config location, optional so that a missing file is no error. */
export const additionalConfigLocation = (file: string): string => `optional:file:${file}`

/**
 * Makes the file match the key of the caller: written (0600) when there is one, deleted when there is none, so that a key
 * the caller removed does not linger in the stack root. An existing file is tightened BEFORE it is rewritten and
 * `writeFileSync`'s mode only counts at creation, hence the explicit chmod.
 *
 * @returns the file when it holds the key, undefined when there is no key (and no file).
 */
export function syncDevDatasetKeyFile(file: string, key: string | undefined): string | undefined {
  if (key === undefined || key === '') {
    fs.rmSync(file, { force: true })
    return undefined
  }
  fs.mkdirSync(path.dirname(file), { recursive: true })
  if (fs.existsSync(file)) fs.chmodSync(file, 0o600)
  fs.writeFileSync(file, devDatasetKeyFileContent(key), { mode: 0o600 })
  fs.chmodSync(file, 0o600)
  return file
}
