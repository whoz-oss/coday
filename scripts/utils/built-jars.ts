/**
 * Locating the JARs Gradle built, shared by the launchers of the monorepo (scripts/web-local.ts, scripts/dev-stack.ts).
 * No `import.meta`: the workspace root is a parameter, so this stays usable from specs compiled as CommonJS.
 */

import * as fs from 'fs'
import * as path from 'path'
import { builtJarGlob, pluginArtifactIds } from './web-local-helpers'

/** The most recently built JAR of `artifactId` in its `build/libs` (older versions may linger there). */
export function findBuiltJar(workspaceRoot: string, kind: 'agentos' | 'factory', artifactId: string): string {
  const { dir, startsWith } = builtJarGlob(kind, artifactId)
  const absolute = path.join(workspaceRoot, dir)
  const candidates = fs.existsSync(absolute)
    ? fs
        .readdirSync(absolute)
        .filter(
          (f) =>
            f.startsWith(startsWith) && f.endsWith('.jar') && !f.endsWith('-plain.jar') && !f.endsWith('-sources.jar')
        )
    : []
  // Most recently built first: build/libs may contain JARs of previous versions.
  candidates.sort((a, b) => fs.statSync(path.join(absolute, b)).mtimeMs - fs.statSync(path.join(absolute, a)).mtimeMs)
  const found = candidates[0]
  if (!found)
    throw new Error(`No built JAR for ${artifactId} in ${absolute} (run: pnpm nx run web:build-first-run-jars)`)
  return path.join(absolute, found)
}

/** Plugins present in the repository right now: the `<kind>-*-plugin` directories of `<workspace>/<kind>/`. */
export function discoverPlugins(workspaceRoot: string, kind: 'agentos' | 'factory'): string[] {
  const dir = path.join(workspaceRoot, kind)
  const entries = fs.readdirSync(dir, { withFileTypes: true }).filter((e) => e.isDirectory())
  return pluginArtifactIds(
    kind,
    entries.map((e) => e.name)
  )
}
