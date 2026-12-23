import { TestBed } from '@angular/core/testing'
import { ClockService } from '../../core/clock.service'
import {
  DurationPipe,
  RelativeTimePipe,
  TokensPipe,
  UsdPipe,
  formatDuration,
  formatAxisTick,
  formatRelativeAge,
  formatTokens,
  formatUsd,
  niceTickStep,
} from './format.pipes'

describe('UsdPipe', () => {
  const pipe = new UsdPipe()

  it('formats a plain cost without an uncertainty marker', () => {
    expect(pipe.transform(1.0723, 4)).toBe('$1.0723')
    expect(pipe.transform(1.0723, 2, 0)).toBe('$1.07')
  })

  it('marks a lower bound with a ≥ prefix when unknownCostCount > 0', () => {
    expect(pipe.transform(1.0723, 4, 3)).toBe('≥ $1.0723')
    expect(pipe.transform(0, 2, 1)).toBe('≥ $0.00')
  })

  it('renders a dash for unavailable cost and preserves unknown completeness', () => {
    expect(pipe.transform(null)).toBe('—')
    expect(pipe.transform(undefined, 2, 5)).toBe('—')
    expect(pipe.transform(1.25, 2, null)).toBe('? $1.25')
  })

  it('delegates to formatUsd', () => {
    expect(pipe.transform(2.5, 2, 1)).toBe(formatUsd(2.5, 2, 1))
    expect(formatUsd(2.5, 2, 1)).toBe('≥ $2.50')
  })
})

describe('DurationPipe', () => {
  const pipe = new DurationPipe()

  it('formats seconds and minutes', () => {
    expect(pipe.transform(12)).toBe('12.00s')
    expect(pipe.transform(732)).toBe('12m 12s')
    expect(pipe.transform(null)).toBe('—')
  })

  it('delegates to formatDuration', () => {
    expect(pipe.transform(90)).toBe(formatDuration(90))
    expect(formatDuration(90)).toBe('1m 30s')
  })

  it('drops the seconds from one hour and uses days from 24 hours', () => {
    expect(pipe.transform(3600)).toBe('1h')
    expect(pipe.transform(10733)).toBe('2h 58m')
    expect(pipe.transform(86399)).toBe('23h 59m')
    expect(pipe.transform(86400)).toBe('1d')
    expect(pipe.transform(100800)).toBe('1d 4h')
  })

  it('keeps the output below one hour unchanged', () => {
    expect(pipe.transform(0)).toBe('0.00s')
    expect(pipe.transform(59)).toBe('59.00s')
    expect(pipe.transform(60)).toBe('1m 00s')
    expect(pipe.transform(3599)).toBe('59m 59s')
  })
})

describe('formatAxisTick', () => {
  it.each([
    [0, '0'],
    [30, '30s'],
    [60, '1m'],
    [90, '1m 30s'],
    [900, '15m'],
    [3600, '1h'],
    [5400, '1h 30m'],
    [86400, '1d'],
    [129600, '1d 12h'],
    [604800, '7d'],
    [1209600, '14d'],
  ])('formats %s s as %s', (sec, label) => {
    expect(formatAxisTick(sec)).toBe(label)
  })

  it('never shows more than two units', () => {
    expect(formatAxisTick(90061)).toBe('1d 1h')
    expect(formatAxisTick(3661)).toBe('1h 1m')
  })
})

describe('niceTickStep', () => {
  const WEEK = 604800
  const TIERS = [30, 60, 120, 300, 600, 900, 1800, 3600, 7200, 10800, 21600, 43200, 86400, 172800, WEEK]

  it.each([
    [11162, 10, 1800],
    [11162, 6, 3600],
    [11162, 3, 7200],
    [0, 10, 30],
    [-5, 10, 30],
    [Number.NaN, 10, 30],
    [300, 10, 30],
    [301, 10, 60],
    [30 * 86400, 2, 21 * 86400],
  ])('picks the step for a span of %s s and %s ticks', (span, maxTicks, step) => {
    expect(niceTickStep(span, maxTicks)).toBe(step)
  })

  it('clamps the tick budget to at least one tick', () => {
    expect(niceTickStep(100, 0)).toBe(120)
  })

  it('never exceeds the tick budget and only returns round steps', () => {
    for (const span of [1, 29, 31, 600, 5000, 11162, 50000, 400000, 3_000_000, 90_000_000]) {
      for (const maxTicks of [1, 2, 3, 5, 10, 20]) {
        const step = niceTickStep(span, maxTicks)
        expect(Math.ceil(span / step)).toBeLessThanOrEqual(maxTicks)
        expect(TIERS.includes(step) || step % WEEK === 0).toBe(true)
      }
    }
  })
})

describe('TokensPipe', () => {
  const pipe = new TokensPipe()

  it('formats thousands and millions', () => {
    expect(pipe.transform(606_500)).toBe('606.5k')
    expect(pipe.transform(2_000_000)).toBe('2.0M')
    expect(pipe.transform(42)).toBe('42')
  })

  it('marks a lower bound with a ≥ prefix when unknownTokenCount > 0', () => {
    expect(pipe.transform(606_500, 2)).toBe('≥ 606.5k')
    expect(pipe.transform(2_000_000, 1)).toBe('≥ 2.0M')
  })

  it('renders a dash for unavailable tokens and an uncertainty marker when completeness is unknown', () => {
    expect(pipe.transform(null)).toBe('—')
    expect(pipe.transform(undefined, 3)).toBe('—')
    expect(pipe.transform(42, null)).toBe('? 42')
  })

  it('delegates to formatTokens', () => {
    expect(pipe.transform(1500, 1)).toBe(formatTokens(1500, 1))
    expect(formatTokens(1500, 1)).toBe('≥ 1.5k')
  })
})

describe('formatRelativeAge', () => {
  const now = Date.parse('2026-03-20T12:00:00Z')
  const ago = (ms: number): string => new Date(now - ms).toISOString()
  const MIN = 60_000
  const HOUR = 60 * MIN
  const DAY = 24 * HOUR

  it('reads just now below one minute', () => {
    expect(formatRelativeAge(ago(0), now)).toBe('just now')
    expect(formatRelativeAge(ago(MIN - 1), now)).toBe('just now')
  })

  it('counts minutes up to one hour', () => {
    expect(formatRelativeAge(ago(MIN), now)).toBe('1 min')
    expect(formatRelativeAge(ago(HOUR - 1), now)).toBe('59 min')
  })

  it('counts hours up to one day', () => {
    expect(formatRelativeAge(ago(HOUR), now)).toBe('1 h')
    expect(formatRelativeAge(ago(DAY - 1), now)).toBe('23 h')
  })

  it('counts days up to thirty days, then falls back to the calendar date', () => {
    expect(formatRelativeAge(ago(DAY), now)).toBe('1 d')
    expect(formatRelativeAge(ago(30 * DAY - 1), now)).toBe('29 d')
    expect(formatRelativeAge(ago(30 * DAY), now)).toMatch(/^[A-Z][a-z]{2} \d{1,2}$/)
  })

  it('returns an empty string for an unparseable date or a date well in the future', () => {
    expect(formatRelativeAge('not a date', now)).toBe('')
    expect(formatRelativeAge(ago(-2 * MIN), now)).toBe('')
  })

  it('tolerates a clock skew of up to one minute in the future', () => {
    expect(formatRelativeAge(ago(-MIN), now)).toBe('just now')
    expect(formatRelativeAge(ago(-30_000), now)).toBe('just now')
  })
})

describe('RelativeTimePipe', () => {
  it('formats against the current time and tolerates an absent date', () => {
    const pipe = TestBed.runInInjectionContext(() => new RelativeTimePipe())
    // The pipe reads the shared clock signal: build the date from that same instant, not from a fresh Date.now().
    const clock = TestBed.inject(ClockService)
    expect(pipe.transform(new Date(clock.now() - 5 * 60_000).toISOString())).toBe('5 min')
    expect(pipe.transform(undefined)).toBe('')
    expect(pipe.transform(null)).toBe('')
  })

  it('uses the clock signal when the minute changes', () => {
    const pipe = TestBed.runInInjectionContext(() => new RelativeTimePipe())
    const clock = TestBed.inject(ClockService)
    const now = Date.now()
    clock.now.set(now)
    expect(pipe.transform(new Date(now).toISOString())).toBe('just now')
    clock.now.set(now + 60_000)
    expect(pipe.transform(new Date(now).toISOString())).toBe('1 min')
  })
})
