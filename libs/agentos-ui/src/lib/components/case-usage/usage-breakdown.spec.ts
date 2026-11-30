import { RunCostDto, UsageAggregate } from '@whoz-oss/agentos-api-client'
import { costParts, stackedSegments, thresholdRatio, tokenParts } from './usage-breakdown'

const run = (overrides: Partial<RunCostDto> = {}): RunCostDto => ({
  caseId: 'case-a',
  since: '2026-09-22T10:00:00Z',
  cost: 10,
  unknownCostCount: 0,
  runCostThreshold: 20,
  paused: false,
  active: false,
  liveTokens: 0,
  costBreakdown: { input: 6, output: 3, cache: 1 },
  pausedCases: [],
  ...overrides,
})

describe('stackedSegments', () => {
  it('gives each part its share of the sum, in order', () => {
    const segments = stackedSegments([
      { key: 'input', label: 'Input', value: 6 },
      { key: 'output', label: 'Output', value: 3 },
      { key: 'cache', label: 'Cache', value: 1 },
    ])

    expect(segments.map((segment) => segment.key)).toEqual(['input', 'output', 'cache'])
    expect(segments.map((segment) => segment.share)).toEqual([0.6, 0.3, 0.1])
    expect(segments[0]).toMatchObject({ label: 'Input', value: 6 })
  })

  it('leaves out the parts that are zero, negative or not a number', () => {
    const segments = stackedSegments([
      { key: 'input', label: 'Input', value: 4 },
      { key: 'output', label: 'Output', value: 0 },
      { key: 'cache', label: 'Cache', value: -2 },
      { key: 'other', label: 'Other', value: Number.NaN },
    ])

    expect(segments.map((segment) => segment.key)).toEqual(['input'])
    expect(segments[0].share).toBe(1)
  })

  it('draws nothing when there is nothing to draw', () => {
    expect(stackedSegments([])).toEqual([])
    expect(stackedSegments([{ key: 'input', label: 'Input', value: 0 }])).toEqual([])
  })

  it('puts the label inside a segment only when it is wide enough', () => {
    const segments = stackedSegments([
      { key: 'input', label: 'Input', value: 79 },
      { key: 'output', label: 'Output', value: 20 },
      { key: 'cache', label: 'Cache', value: 1 },
    ])

    expect(segments.map((segment) => segment.inline)).toEqual([true, true, false])
  })

  it('takes the inline threshold as a parameter', () => {
    const parts = [
      { key: 'input' as const, label: 'Input', value: 3 },
      { key: 'output' as const, label: 'Output', value: 1 },
    ]

    expect(stackedSegments(parts, 0.5).map((segment) => segment.inline)).toEqual([true, false])
    expect(stackedSegments(parts, 0.2).map((segment) => segment.inline)).toEqual([true, true])
  })
})

describe('costParts', () => {
  it('reads input, output and cache from the breakdown', () => {
    const parts = costParts(run())

    expect(parts.filter((part) => part.key !== 'other').map((part) => [part.key, part.value])).toEqual([
      ['input', 6],
      ['output', 3],
      ['cache', 1],
    ])
  })

  it('shows the cost that is not attributed as Other, never in a category', () => {
    const parts = costParts(run({ cost: 12.5 }))

    expect(parts.find((part) => part.key === 'other')).toEqual({ key: 'other', label: 'Other', value: 2.5 })
    expect(parts.find((part) => part.key === 'input')?.value).toBe(6)
  })

  it('has no Other for the floating-point noise of a sum that adds up', () => {
    const other = costParts(run({ cost: 0.3, costBreakdown: { input: 0.1, output: 0.1, cache: 0.1 } })).find(
      (part) => part.key === 'other'
    )

    expect(other?.value).toBe(0)
  })

  it('puts a whole cost with no breakdown in Other', () => {
    const segments = stackedSegments(costParts(run({ cost: 4, costBreakdown: { input: 0, output: 0, cache: 0 } })))

    expect(segments.map((segment) => [segment.key, segment.value])).toEqual([['other', 4]])
  })

  it('never shows a negative Other when the parts exceed the cost', () => {
    const other = costParts(run({ cost: 5 })).find((part) => part.key === 'other')

    expect(other?.value).toBe(0)
  })
})

describe('tokenParts', () => {
  const totals: UsageAggregate = {
    recordCount: 3,
    inputTokens: 100,
    outputTokens: 50,
    cacheReadTokens: 30,
    cacheWriteTokens: 20,
    totalTokens: 200,
    cost: 1,
    unknownCostCount: 0,
  }

  it('adds what was read from the cache and what was written to it', () => {
    expect(tokenParts(totals).map((part) => [part.key, part.value])).toEqual([
      ['input', 100],
      ['output', 50],
      ['cache', 50],
    ])
  })
})

describe('thresholdRatio', () => {
  it('is the share of the threshold already spent', () => {
    expect(thresholdRatio(5, 20)).toBe(0.25)
  })

  it('stays between 0 and 1', () => {
    expect(thresholdRatio(30, 20)).toBe(1)
    expect(thresholdRatio(-1, 20)).toBe(0)
  })

  it('is null without a threshold', () => {
    expect(thresholdRatio(5, null)).toBeNull()
    expect(thresholdRatio(5, undefined)).toBeNull()
  })

  it('is reached already by a threshold of zero', () => {
    expect(thresholdRatio(0, 0)).toBe(1)
  })
})
