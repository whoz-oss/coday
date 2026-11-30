import { log } from './logger'

/**
 * Build a copy of the environment with a usable PATH.
 *
 * macOS/Linux: the PATH is resolved through a zsh login shell (so ~/.zprofile and Homebrew paths are
 * included), with common Homebrew prefix directories appended as a fallback.
 *
 * Windows: a GUI application launched from Explorer already inherits the user's full PATH and there is
 * no login shell to source, so the environment is returned unchanged.
 */
export function setupEnv(
  platform: NodeJS.Platform = process.platform,
  baseEnv: NodeJS.ProcessEnv = process.env
): NodeJS.ProcessEnv {
  const env = { ...baseEnv }
  if (platform === 'win32') {
    log('INFO', 'PATH resolved:', env['PATH'] ?? env['Path'])
    return env
  }

  const { execSync } = require('child_process') as typeof import('child_process')
  try {
    const userPath = execSync('/usr/bin/env echo $PATH', { shell: '/bin/zsh' }).toString().trim()
    env['PATH'] = `${userPath}:/usr/local/bin:/opt/homebrew/bin:${baseEnv['PATH']}`
  } catch {
    env['PATH'] = '/usr/local/bin:/opt/homebrew/bin:/usr/bin:/bin:/usr/sbin:/sbin'
  }
  log('INFO', 'PATH resolved:', env['PATH'])
  return env
}
