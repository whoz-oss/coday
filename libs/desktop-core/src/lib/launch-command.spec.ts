import { resolveLaunchCommand } from './launch-command'

describe('resolveLaunchCommand', () => {
  const spec = '@whoz-oss/coday-web@0.0.0-workstream-forge.12'

  it('uses pnpm dlx when pnpm is available', () => {
    expect(resolveLaunchCommand({ pnpmPath: '/opt/homebrew/bin/pnpm', npxPath: null, spec })).toEqual({
      command: '/opt/homebrew/bin/pnpm',
      args: ['dlx', spec],
      via: 'pnpm',
    })
  })

  it('appends the extra args after the spec', () => {
    const result = resolveLaunchCommand({ pnpmPath: '/bin/pnpm', npxPath: null, spec, extraArgs: ['--foo'] })
    expect(result?.args).toEqual(['dlx', spec, '--foo'])
  })

  it('falls back to npx --yes when only npx is available', () => {
    expect(resolveLaunchCommand({ pnpmPath: null, npxPath: '/usr/local/bin/npx', spec, extraArgs: ['--foo'] })).toEqual(
      {
        command: '/usr/local/bin/npx',
        args: ['--yes', spec, '--foo'],
        via: 'npx',
      }
    )
  })

  it('prefers pnpm when both are available', () => {
    const result = resolveLaunchCommand({ pnpmPath: '/bin/pnpm', npxPath: '/bin/npx', spec })
    expect(result?.via).toBe('pnpm')
    expect(result?.command).toBe('/bin/pnpm')
  })

  it('returns null when neither launcher is available', () => {
    expect(resolveLaunchCommand({ pnpmPath: null, npxPath: null, spec })).toBeNull()
  })
})
