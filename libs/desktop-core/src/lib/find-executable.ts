import * as path from 'path'
import { log } from './logger'

type Executable = 'node' | 'npx' | 'pnpm'

/**
 * Pick the first spawnable entry of the output of `where <executable>` (Windows).
 * `where` prints one path per line (CRLF); npm-style installs print an extension-less shim next to the
 * `.cmd` one, which cannot be spawned, so only `.exe`, `.cmd` and `.bat` lines are accepted.
 */
export function pickWindowsExecutable(whereOutput: string): string | null {
  const lines = whereOutput
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line.length > 0)
  return lines.find((line) => /\.(exe|cmd|bat)$/i.test(line)) ?? null
}

/**
 * Known install locations of node / npx / pnpm on Windows, in order of preference.
 * A candidate whose environment variable is undefined is skipped.
 */
export function windowsCandidates(executable: Executable, env: NodeJS.ProcessEnv = process.env): string[] {
  const programFiles = env['ProgramFiles']
  const localAppData = env['LOCALAPPDATA']
  const appData = env['APPDATA']
  const pnpmHome = env['PNPM_HOME']
  const join = path.win32.join
  const candidates: (string | undefined)[] = []

  switch (executable) {
    case 'node':
      candidates.push(
        programFiles && join(programFiles, 'nodejs', 'node.exe'),
        localAppData && join(localAppData, 'Programs', 'nodejs', 'node.exe')
      )
      break
    case 'npx':
      candidates.push(
        programFiles && join(programFiles, 'nodejs', 'npx.cmd'),
        appData && join(appData, 'npm', 'npx.cmd')
      )
      break
    case 'pnpm':
      candidates.push(
        pnpmHome && join(pnpmHome, 'pnpm.exe'),
        pnpmHome && join(pnpmHome, 'pnpm.cmd'),
        appData && join(appData, 'npm', 'pnpm.cmd'),
        localAppData && join(localAppData, 'pnpm', 'pnpm.exe'),
        localAppData && join(localAppData, 'pnpm', 'pnpm.cmd'),
        programFiles && join(programFiles, 'nodejs', 'pnpm.cmd')
      )
      break
  }
  return candidates.filter((c): c is string => typeof c === 'string' && c.length > 0)
}

function findWindowsExecutable(executable: Executable, env: NodeJS.ProcessEnv): string | null {
  const { execFileSync } = require('child_process') as typeof import('child_process')
  const { existsSync } = require('fs') as typeof import('fs')

  try {
    const output = execFileSync('where', [executable], { encoding: 'utf8', windowsHide: true, env })
    const found = pickWindowsExecutable(output)
    if (found && existsSync(found)) {
      log('INFO', `${executable} found: ${found}`)
      return found
    }
  } catch {
    // not on PATH: try the known locations
  }

  for (const candidate of windowsCandidates(executable, env)) {
    if (existsSync(candidate)) {
      log('INFO', `${executable} found at known location: ${candidate}`)
      return candidate
    }
  }
  return null
}

/**
 * Find node/npx/pnpm executable.
 *
 * macOS/Linux: 'which' via a login shell, with fallback to keg-only Homebrew versioned installs
 * (e.g. node@24, node@22...) for node/npx, and to the usual Homebrew bin directories for pnpm.
 * Windows: 'where', with fallback to the known install locations (Node installer, npm -g, pnpm standalone).
 * Returns the path string or null if not found.
 */
export function findExecutable(
  executable: Executable,
  platform: NodeJS.Platform = process.platform,
  env: NodeJS.ProcessEnv = process.env
): string | null {
  if (platform === 'win32') {
    return findWindowsExecutable(executable, env)
  }

  const { execSync } = require('child_process') as typeof import('child_process')
  const { existsSync, readdirSync } = require('fs') as typeof import('fs')

  // Try login shells (-l) so ~/.zprofile, ~/.bash_profile etc. are sourced
  for (const cmd of [`/bin/zsh -lc 'which ${executable}'`, `/bin/bash -lc 'which ${executable}'`]) {
    try {
      const result = execSync(cmd, { encoding: 'utf8' }).trim()
      if (result && existsSync(result)) {
        log('INFO', `${executable} found: ${result}`)
        return result
      }
    } catch {
      // try next
    }
  }

  // pnpm is installed globally by the installer: look in the usual Homebrew bin directories
  if (executable === 'pnpm') {
    for (const candidate of ['/opt/homebrew/bin/pnpm', '/usr/local/bin/pnpm']) {
      if (existsSync(candidate)) {
        log('INFO', `${executable} found at known location: ${candidate}`)
        return candidate
      }
    }
    return null
  }

  // Fallback: scan Homebrew opt for keg-only versioned node installs (e.g. node@24)
  for (const brewPrefix of ['/opt/homebrew/opt', '/usr/local/opt']) {
    if (!existsSync(brewPrefix)) continue
    try {
      const entries = readdirSync(brewPrefix)
        .filter((e) => /^node(@\d+)?$/.test(e))
        .sort()
        .reverse() // prefer highest version
      for (const entry of entries) {
        const candidate = `${brewPrefix}/${entry}/bin/${executable}`
        if (existsSync(candidate)) {
          log('INFO', `${executable} found via Homebrew keg-only: ${candidate}`)
          return candidate
        }
      }
    } catch {
      // continue
    }
  }

  return null
}
