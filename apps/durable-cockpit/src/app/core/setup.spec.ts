import type { SetupCheck, SetupView } from './models'
import { setupIcon, setupSummary, startNotice } from './setup'

const view = (...states: SetupCheck['state'][]): SetupView => ({
  watchId: 'w',
  checkedAt: '2026-12-20T10:00:00Z',
  checks: states.map((state, i) => ({ id: `c${i}`, state, label: `line ${i}` })),
  problems: states.filter((s) => s === 'MISSING').length,
  ready: !states.includes('MISSING'),
})

describe('setup check helpers', () => {
  it('says what is left to do, problems first', () => {
    expect(setupSummary(null)).toBe('Checking…')
    expect(setupSummary(view('OK', 'OK'))).toBe('Ready to run')
    expect(setupSummary(view('OK', 'MISSING', 'UNKNOWN'))).toBe('1 thing to fix')
    expect(setupSummary(view('MISSING', 'MISSING'))).toBe('2 things to fix')
    expect(setupSummary(view('OK', 'UNKNOWN'))).toBe('Ready, 1 thing could not be checked yet')
  })

  it('never blocks the start, only names the problems', () => {
    expect(startNotice(view('OK'))).toBe('Watch started.')
    expect(startNotice(null)).toBe('Watch started.')
    expect(startNotice(view('MISSING', 'MISSING'))).toContain('2 things are still to fix')
  })

  it('gives an icon and a word to every state', () => {
    expect(setupIcon('OK').tag).toBe('ok')
    expect(setupIcon('MISSING').text).toBe('To fix')
    expect(setupIcon('UNKNOWN').icon).toBe('help')
  })
})
