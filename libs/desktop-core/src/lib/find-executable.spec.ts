jest.mock('./logger', () => ({ log: jest.fn() }))
jest.mock('child_process', () => ({ execSync: jest.fn(), execFileSync: jest.fn() }))
jest.mock('fs', () => ({ existsSync: jest.fn(), readdirSync: jest.fn() }))

import { execFileSync } from 'child_process'
import { existsSync } from 'fs'
import { findExecutable, pickWindowsExecutable, windowsCandidates } from './find-executable'

describe('pickWindowsExecutable', () => {
  it('skips the extension-less shim and returns the .cmd', () => {
    const output = 'C:\\Program Files\\nodejs\\pnpm\r\nC:\\Program Files\\nodejs\\pnpm.cmd\r\n'
    expect(pickWindowsExecutable(output)).toBe('C:\\Program Files\\nodejs\\pnpm.cmd')
  })

  it('returns an .exe as is', () => {
    expect(pickWindowsExecutable('C:\\Program Files\\nodejs\\node.exe\r\n')).toBe('C:\\Program Files\\nodejs\\node.exe')
  })

  it('is case insensitive on the extension', () => {
    expect(pickWindowsExecutable('C:\\tools\\PNPM.CMD')).toBe('C:\\tools\\PNPM.CMD')
  })

  it('returns null when only an extension-less line is present', () => {
    expect(pickWindowsExecutable('C:\\Program Files\\nodejs\\pnpm\r\n')).toBeNull()
  })

  it('returns null for an empty output', () => {
    expect(pickWindowsExecutable('')).toBeNull()
    expect(pickWindowsExecutable('\r\n')).toBeNull()
  })
})

describe('windowsCandidates', () => {
  const env = {
    ProgramFiles: 'C:\\Program Files',
    LOCALAPPDATA: 'C:\\Users\\me\\AppData\\Local',
    APPDATA: 'C:\\Users\\me\\AppData\\Roaming',
  }

  it('lists the node locations', () => {
    expect(windowsCandidates('node', env)).toEqual([
      'C:\\Program Files\\nodejs\\node.exe',
      'C:\\Users\\me\\AppData\\Local\\Programs\\nodejs\\node.exe',
    ])
  })

  it('lists the npx locations', () => {
    expect(windowsCandidates('npx', env)).toEqual([
      'C:\\Program Files\\nodejs\\npx.cmd',
      'C:\\Users\\me\\AppData\\Roaming\\npm\\npx.cmd',
    ])
  })

  it('lists the pnpm locations', () => {
    expect(windowsCandidates('pnpm', env)).toEqual([
      'C:\\Users\\me\\AppData\\Roaming\\npm\\pnpm.cmd',
      'C:\\Users\\me\\AppData\\Local\\pnpm\\pnpm.exe',
      'C:\\Users\\me\\AppData\\Local\\pnpm\\pnpm.cmd',
      'C:\\Program Files\\nodejs\\pnpm.cmd',
    ])
  })

  it('puts PNPM_HOME first for pnpm when set', () => {
    const candidates = windowsCandidates('pnpm', { ...env, PNPM_HOME: 'D:\\pnpm' })
    expect(candidates.slice(0, 2)).toEqual(['D:\\pnpm\\pnpm.exe', 'D:\\pnpm\\pnpm.cmd'])
    expect(candidates).toHaveLength(6)
  })

  it('skips candidates whose environment variable is undefined', () => {
    expect(windowsCandidates('pnpm', { APPDATA: 'C:\\Users\\me\\AppData\\Roaming' })).toEqual([
      'C:\\Users\\me\\AppData\\Roaming\\npm\\pnpm.cmd',
    ])
    expect(windowsCandidates('node', {})).toEqual([])
  })
})

describe('findExecutable on win32', () => {
  const env = {
    ProgramFiles: 'C:\\Program Files',
    LOCALAPPDATA: 'C:\\Users\\me\\AppData\\Local',
    APPDATA: 'C:\\Users\\me\\AppData\\Roaming',
  }

  afterEach(() => {
    jest.resetAllMocks()
  })

  it('returns the spawnable entry reported by where', () => {
    ;(execFileSync as jest.Mock).mockReturnValue('C:\\nvm\\pnpm\r\nC:\\nvm\\pnpm.cmd\r\n')
    ;(existsSync as jest.Mock).mockReturnValue(true)
    expect(findExecutable('pnpm', 'win32', env)).toBe('C:\\nvm\\pnpm.cmd')
    expect(execFileSync).toHaveBeenCalledWith('where', ['pnpm'], expect.objectContaining({ windowsHide: true }))
  })

  it('falls back to the first existing known location when where fails', () => {
    ;(execFileSync as jest.Mock).mockImplementation(() => {
      throw new Error('INFO: Could not find files')
    })
    ;(existsSync as jest.Mock).mockImplementation((p: string) => p === 'C:\\Users\\me\\AppData\\Local\\pnpm\\pnpm.exe')
    expect(findExecutable('pnpm', 'win32', env)).toBe('C:\\Users\\me\\AppData\\Local\\pnpm\\pnpm.exe')
  })

  it('returns null when nothing is found', () => {
    ;(execFileSync as jest.Mock).mockImplementation(() => {
      throw new Error('not found')
    })
    ;(existsSync as jest.Mock).mockReturnValue(false)
    expect(findExecutable('node', 'win32', env)).toBeNull()
  })
})
