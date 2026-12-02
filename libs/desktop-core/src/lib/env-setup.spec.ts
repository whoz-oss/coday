jest.mock('./logger', () => ({ log: jest.fn() }))
jest.mock('child_process', () => ({ execSync: jest.fn() }))

import { execSync } from 'child_process'
import { setupEnv } from './env-setup'

describe('setupEnv', () => {
  afterEach(() => {
    jest.clearAllMocks()
  })

  it('on win32 returns the given environment untouched and never runs a shell', () => {
    const base = { PATH: 'C:\\Windows\\system32;C:\\Program Files\\nodejs', APPDATA: 'C:\\Users\\me\\AppData\\Roaming' }
    const env = setupEnv('win32', base)
    expect(env).toEqual(base)
    expect(env).not.toBe(base)
    expect(execSync).not.toHaveBeenCalled()
  })

  it('on darwin prepends the zsh login PATH and the Homebrew directories', () => {
    ;(execSync as jest.Mock).mockReturnValue(Buffer.from('/Users/me/bin:/usr/bin\n'))
    const env = setupEnv('darwin', { PATH: '/bin' })
    expect(execSync).toHaveBeenCalledWith('/usr/bin/env echo $PATH', { shell: '/bin/zsh' })
    expect(env['PATH']).toBe('/Users/me/bin:/usr/bin:/usr/local/bin:/opt/homebrew/bin:/bin')
  })

  it('on darwin falls back to the standard directories when the shell fails', () => {
    ;(execSync as jest.Mock).mockImplementation(() => {
      throw new Error('no zsh')
    })
    const env = setupEnv('darwin', { PATH: '/bin' })
    expect(env['PATH']).toBe('/usr/local/bin:/opt/homebrew/bin:/usr/bin:/bin:/usr/sbin:/sbin')
  })
})
