export {}

const { applyBaseline, groupByProject, exitCode, baselineGrowth } = require('./diff.cjs')

const violations = (file: string, rule: string, count: number) => ({
  filePath: file,
  messages: Array.from({ length: count }, () => ({ ruleId: rule, severity: 2 })),
})

const RULE = 'design-tokens/no-literal-color'

describe('applyBaseline (ESLint suppressions semantics)', () => {
  const baseline = { 'a.scss': { [RULE]: { count: 2 } } }

  it('counts the baseline debt as baseline, not new', () => {
    expect(applyBaseline([violations('a.scss', RULE, 2)], baseline)).toEqual([
      { file: 'a.scss', rule: RULE, total: 2, baseline: 2, new: 0 },
    ])
  })

  it('counts fewer violations than the baseline as baseline', () => {
    expect(applyBaseline([violations('a.scss', RULE, 1)], baseline)[0]).toMatchObject({ baseline: 1, new: 0 })
  })

  it('treats the whole file/rule as new when the count is exceeded', () => {
    expect(applyBaseline([violations('a.scss', RULE, 3)], baseline)[0]).toMatchObject({ total: 3, baseline: 0, new: 3 })
  })

  it('treats a file absent from the baseline as new', () => {
    expect(applyBaseline([violations('b.scss', RULE, 1)], baseline)[0]).toMatchObject({ baseline: 0, new: 1 })
  })

  it('treats everything as new without a baseline', () => {
    expect(applyBaseline([violations('a.scss', RULE, 2)])[0]).toMatchObject({ baseline: 0, new: 2 })
  })

  it('ignores warnings and messages without a rule', () => {
    const result = {
      filePath: 'a.scss',
      messages: [
        { ruleId: RULE, severity: 1 },
        { ruleId: null, severity: 2 },
      ],
    }
    expect(applyBaseline([result], baseline)).toEqual([])
  })
})

describe('groupByProject', () => {
  it('sums per project and rule', () => {
    const rows = [
      { file: 'apps/client/a.scss', rule: 'r1', total: 2, baseline: 2, new: 0 },
      { file: 'apps/client/b.scss', rule: 'r1', total: 1, baseline: 0, new: 1 },
      { file: 'libs/ui/c.scss', rule: 'r2', total: 4, baseline: 0, new: 4 },
    ]
    const projectOf = (file: string) => (file.startsWith('apps/client') ? 'client' : 'ui')
    expect(groupByProject(rows, projectOf)).toEqual({
      client: { r1: { total: 3, baseline: 2, new: 1 } },
      ui: { r2: { total: 4, baseline: 0, new: 4 } },
    })
  })
})

describe('diff mode: a new violation fails, the baseline debt is only reported', () => {
  const baseline = { 'a.scss': { [RULE]: { count: 2 } } }

  it('report mode exits 0 even with violations', () => {
    const rows = applyBaseline([violations('a.scss', RULE, 5)], baseline)
    expect(exitCode({ rows })).toBe(0)
  })

  it('--fail-on-new exits 0 when only the baseline debt remains', () => {
    const rows = applyBaseline([violations('a.scss', RULE, 2)], baseline)
    expect(exitCode({ rows, failOnNew: true })).toBe(0)
  })

  it('--fail-on-new exits 1 on a new violation', () => {
    const rows = applyBaseline([violations('a.scss', RULE, 2), violations('new.scss', RULE, 1)], baseline)
    expect(exitCode({ rows, failOnNew: true })).toBe(1)
  })

  it('exits 2 on a crash, whatever the mode', () => {
    expect(exitCode({ rows: [], crashed: true })).toBe(2)
    expect(exitCode({ rows: [], failOnNew: true, crashed: true })).toBe(2)
  })
})

describe('baselineGrowth', () => {
  const before = { 'a.scss': { r: { count: 2 } } }

  it('fails on a higher count', () => {
    expect(baselineGrowth(before, { 'a.scss': { r: { count: 3 } } })).toEqual([
      { file: 'a.scss', rule: 'r', before: 2, after: 3 },
    ])
  })

  it('fails on a new file', () => {
    expect(baselineGrowth(before, { ...before, 'b.scss': { r: { count: 1 } } })).toHaveLength(1)
  })

  it('fails on a new rule of a known file', () => {
    expect(baselineGrowth(before, { 'a.scss': { r: { count: 2 }, s: { count: 1 } } })).toHaveLength(1)
  })

  it('passes on an equal baseline', () => {
    expect(baselineGrowth(before, before)).toEqual([])
  })

  it('passes on a lower count or a removed entry', () => {
    expect(baselineGrowth(before, { 'a.scss': { r: { count: 1 } } })).toEqual([])
    expect(baselineGrowth(before, {})).toEqual([])
  })

  it('passes when the baseline is absent on the base (one-time seeding)', () => {
    expect(baselineGrowth(null, { 'a.scss': { r: { count: 9 } } })).toEqual([])
  })

  it('passes when the baseline is deleted', () => {
    expect(baselineGrowth(before, null)).toEqual([])
  })
})
