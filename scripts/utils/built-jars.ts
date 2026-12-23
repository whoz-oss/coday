/**
 * Locating the JARs Gradle built, shared by the launchers of the monorepo (scripts/web-local.ts, scripts/dev-stack.ts).
 * No `import.meta`: the workspace root is a parameter, so this stays usable from specs compiled as CommonJS.
 */

import * as fs from 'fs'
import * as path from 'path'
import { builtJarGlob, pluginArtifactIds } from './web-local-helpers'

/**
 * Gradle artifacts of a project that are NOT the runnable JAR: the `-plain` one of the boot plugin, the sources, and the
 * test fixtures (`java-test-fixtures`; the dev dataset of #2292, loaded next to the boot JAR, never run alone: it has no
 * main manifest attribute).
 */
const NOT_THE_MAIN_JAR_SUFFIXES = ['-plain.jar', '-sources.jar', '-test-fixtures.jar']

/**
 * The most recently built runnable JAR of `artifactId` in its `build/libs` (older versions may linger there). The
 * service JAR is named exactly `<artifactId>.jar` (`bootJar.archiveFileName`), plugins `<artifactId>-<version>.jar`: no
 * rule on the name alone tells a version from a classifier, hence the list of what to leave out.
 */
export function findBuiltJar(workspaceRoot: string, kind: 'agentos' | 'factory', artifactId: string): string {
  const { dir, startsWith } = builtJarGlob(kind, artifactId)
  const absolute = path.join(workspaceRoot, dir)
  const candidates = fs.existsSync(absolute)
    ? fs
        .readdirSync(absolute)
        .filter(
          (f) => f.startsWith(startsWith) && f.endsWith('.jar') && !NOT_THE_MAIN_JAR_SUFFIXES.some((s) => f.endsWith(s))
        )
    : []
  // Most recently built first: build/libs may contain JARs of previous versions.
  candidates.sort((a, b) => fs.statSync(path.join(absolute, b)).mtimeMs - fs.statSync(path.join(absolute, a)).mtimeMs)
  const found = candidates[0]
  if (!found)
    throw new Error(`No built JAR for ${artifactId} in ${absolute} (run: pnpm nx run web:build-first-run-jars)`)
  return path.join(absolute, found)
}

/**
 * The dev dataset JAR (test fixtures of agentos-service, #2292), built by the Nx target `build-dev-dataset`. A stable
 * name given by Gradle (`testFixturesJar.archiveFileName`), so no search: it is there or it is not. Lives here and not in
 * `web-local-helpers.ts`, which belongs to the packaged flow that must never know about the fixtures.
 */
export const devDatasetJarPath = (workspaceRoot: string): string =>
  path.join(workspaceRoot, 'agentos', 'agentos-service', 'build', 'libs', 'agentos-service-test-fixtures.jar')

/** The dev dataset JAR, or undefined when it is not built. */
export function findDevDatasetJar(workspaceRoot: string): string | undefined {
  const jar = devDatasetJarPath(workspaceRoot)
  return fs.existsSync(jar) ? jar : undefined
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
