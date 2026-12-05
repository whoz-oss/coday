import type { UsageAggregate, UsageLeaderboard, UsageTimelinePoint } from '@whoz-oss/agentos-api-client'
import {
  dateRangeToInstants,
  filterOptions,
  isEmptyReport,
  isFilterable,
  leaderboardRows,
  presetRange,
  timelineBars,
  trend,
  trendLabel,
} from './usage-dashboard-view'

function aggregate(overrides: Partial<UsageAggregate> = {}): UsageAggregate {
  return {
    recordCount: 1,
    inputTokens: 0,
    outputTokens: 0,
    cacheReadTokens: 0,
    cacheWriteTokens: 0,
    totalTokens: 0,
    cost: 0,
    unknownCostCount: 0,
    ...overrides,
  }
}

describe('trend', () => {
  it('goes up and down by a rounded percent', () => {
    expect(trend(150, 100)).toEqual({ direction: 'up', percent: 50 })
    expect(trend(50, 100)).toEqual({ direction: 'down', percent: 50 })
    expect(trend(101, 300)).toEqual({ direction: 'down', percent: 66 })
  })

  it('is flat when nothing moved, or when the move rounds to zero', () => {
    expect(trend(100, 100)).toEqual({ direction: 'flat', percent: 0 })
    expect(trend(0, 0)).toEqual({ direction: 'flat', percent: 0 })
    expect(trend(1001, 1000)).toEqual({ direction: 'flat', percent: 0 })
  })

  it('is new when there was nothing before', () => {
    expect(trend(5, 0)).toEqual({ direction: 'new', percent: null })
  })

  it('says it in words', () => {
    expect(trendLabel(trend(150, 100))).toBe('\u25B2 50%')
    expect(trendLabel(trend(50, 100))).toBe('\u25BC 50%')
    expect(trendLabel(trend(5, 0))).toBe('New')
    expect(trendLabel(trend(0, 0))).toBe('No change')
  })
})

describe('timelineBars', () => {
  const days = Array.from({ length: 9 }, (_, index): UsageTimelinePoint => {
    const day = `2026-03-${String(index + 1).padStart(2, '0')}`
    return { day, aggregate: aggregate({ totalTokens: index === 1 ? 200 : index === 2 ? 50 : 0, cost: index === 1 ? 4 : 0 }) }
  })

  it('scales on the highest day and leaves an empty day at zero', () => {
    const bars = timelineBars(days, 'tokens')
    expect(bars[1].ratio).toBe(1)
    expect(bars[2].ratio).toBe(0.25)
    expect(bars[0].ratio).toBe(0)
  })

  it('measures the cost when asked to', () => {
    const bars = timelineBars(days, 'cost')
    expect(bars[1].value).toBe(4)
    expect(bars[1].ratio).toBe(1)
    expect(bars[2].ratio).toBe(0)
  })

  it('labels every seventh day only', () => {
    const bars = timelineBars(days, 'tokens')
    expect(bars.map((bar) => bar.label)).toEqual(['03-01', '', '', '', '', '', '', '03-08', ''])
  })

  it('has no bar, and no division by zero, without usage', () => {
    expect(timelineBars([], 'tokens')).toEqual([])
    expect(timelineBars(days.slice(0, 1), 'tokens')[0].ratio).toBe(0)
  })

  it('keeps the unpriced count of a day', () => {
    const bars = timelineBars([{ day: '2026-03-01', aggregate: aggregate({ unknownCostCount: 2 }) }], 'cost')
    expect(bars[0].unknownCostCount).toBe(2)
  })
})

describe('leaderboardRows', () => {
  const board: UsageLeaderboard = {
    otherCount: 0,
    entries: ['a', 'b', 'c', 'd'].map((key, index) => ({
      key,
      label: key.toUpperCase(),
      aggregate: aggregate({ totalTokens: 400 - index * 100, cost: 8 - index * 2 }),
    })),
  }

  it('medals the first three rows and shares against the first', () => {
    const rows = leaderboardRows(board, 'tokens')
    expect(rows.map((row) => row.medal)).toEqual(['\u{1F947}', '\u{1F948}', '\u{1F949}', null])
    expect(rows.map((row) => row.rank)).toEqual([1, 2, 3, 4])
    expect(rows.map((row) => row.share)).toEqual([1, 0.75, 0.5, 0.25])
    expect(rows[0].label).toBe('A')
  })

  it('reads the cost when asked to', () => {
    const rows = leaderboardRows(board, 'cost')
    expect(rows.map((row) => row.value)).toEqual([8, 6, 4, 2])
    expect(rows[3].share).toBe(0.25)
  })

  it('gives nothing for a missing or empty board', () => {
    expect(leaderboardRows(undefined, 'tokens')).toEqual([])
    expect(leaderboardRows({ entries: [], otherCount: 0 }, 'tokens')).toEqual([])
  })

  it('has a zero share when nothing was measured', () => {
    const flat: UsageLeaderboard = { otherCount: 0, entries: [{ key: 'a', label: 'A', aggregate: aggregate() }] }
    expect(leaderboardRows(flat, 'cost')[0].share).toBe(0)
  })
})

describe('filterOptions', () => {
  const board: UsageLeaderboard = {
    otherCount: 0,
    entries: [
      { key: 'u1', label: 'Ada', aggregate: aggregate() },
      { key: 'none', label: 'No user', aggregate: aggregate() },
    ],
  }

  it('lists the keys of the board without the user that cannot be filtered on', () => {
    expect(filterOptions(board, '', 'user')).toEqual([{ key: 'u1', label: 'Ada' }])
  })

  it('keeps an agent, a model or a namespace that is literally named none', () => {
    const named: UsageLeaderboard = {
      otherCount: 0,
      entries: [{ key: 'none', label: 'none', aggregate: aggregate() }],
    }
    for (const dimension of ['agent', 'model', 'namespace'] as const) {
      expect(filterOptions(named, '', dimension)).toEqual([{ key: 'none', label: 'none' }])
    }
  })

  it('keeps a selected key the board no longer lists', () => {
    expect(filterOptions(board, 'u9', 'user')).toEqual([
      { key: 'u1', label: 'Ada' },
      { key: 'u9', label: 'u9' },
    ])
  })

  it('has no option without a board', () => {
    expect(filterOptions(undefined, '', 'agent')).toEqual([])
  })
})

describe('isFilterable', () => {
  it('refuses only the no-user sentinel of the user dimension', () => {
    expect(isFilterable('user', 'none')).toBe(false)
    expect(isFilterable('user', 'u1')).toBe(true)
    expect(isFilterable('agent', 'none')).toBe(true)
    expect(isFilterable('model', 'none')).toBe(true)
    expect(isFilterable('namespace', 'none')).toBe(true)
  })
})

describe('presetRange', () => {
  it('ends today and starts the right number of days earlier, both inclusive', () => {
    const today = new Date('2026-03-31T15:30:00Z')
    expect(presetRange(7, today)).toEqual({ from: '2026-03-25', to: '2026-03-31' })
    expect(presetRange(30, today)).toEqual({ from: '2026-03-02', to: '2026-03-31' })
    expect(presetRange(90, today)).toEqual({ from: '2026-01-01', to: '2026-03-31' })
  })
})

describe('dateRangeToInstants', () => {
  it('covers whole UTC days', () => {
    expect(dateRangeToInstants('2026-09-01', '2026-09-22')).toEqual({
      from: '2026-09-01T00:00:00.000Z',
      to: '2026-09-22T23:59:59.999Z',
    })
  })

  it('accepts a single day and 366 days, and refuses more', () => {
    expect(dateRangeToInstants('2026-09-01', '2026-09-01')).not.toBeNull()
    expect(dateRangeToInstants('2025-01-01', '2025-12-31')).not.toBeNull()
    expect(dateRangeToInstants('2025-01-01', '2026-01-02')).toBeNull()
  })

  it('refuses a missing date, a date that is not one and an inverted range', () => {
    expect(dateRangeToInstants('', '2026-09-01')).toBeNull()
    expect(dateRangeToInstants('2026-09-01', 'soon')).toBeNull()
    expect(dateRangeToInstants('2026-09-30', '2026-09-01')).toBeNull()
  })
})

describe('isEmptyReport', () => {
  it('is empty without a report or without any record', () => {
    expect(isEmptyReport(null)).toBe(true)
    expect(
      isEmptyReport({
        from: '',
        to: '',
        totals: aggregate({ recordCount: 0 }),
        previousTotals: aggregate(),
        activeUsers: 0,
        timeline: [],
        agents: { entries: [], otherCount: 0 },
        models: { entries: [], otherCount: 0 },
      })
    ).toBe(true)
  })
})
