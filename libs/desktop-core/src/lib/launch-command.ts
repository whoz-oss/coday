export interface LaunchCommand {
  /** Absolute path of the executable to spawn */
  command: string
  /** Arguments passed to the executable */
  args: string[]
  /** Which launcher was selected */
  via: 'pnpm' | 'npx'
}

export interface LaunchCommandInput {
  /** Resolved path of the pnpm binary, or null when not found */
  pnpmPath: string | null
  /** Resolved path of the npx binary, or null when not found */
  npxPath: string | null
  /** npm package spec to run (e.g. `@whoz-oss/coday-web@1.2.3`) */
  spec: string
  /** Extra arguments forwarded to the package binary */
  extraArgs?: string[]
}

/**
 * Build the command that launches the Coday web package.
 *
 * pnpm comes first (`pnpm dlx <spec>`, the documented way to run Coday), npx is the
 * fallback (`npx --yes <spec>`). Returns null when neither launcher is available.
 */
export function resolveLaunchCommand(input: LaunchCommandInput): LaunchCommand | null {
  const { pnpmPath, npxPath, spec, extraArgs = [] } = input

  if (pnpmPath) {
    return { command: pnpmPath, args: ['dlx', spec, ...extraArgs], via: 'pnpm' }
  }
  if (npxPath) {
    return { command: npxPath, args: ['--yes', spec, ...extraArgs], via: 'npx' }
  }
  return null
}
