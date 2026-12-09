import {
  ACTIVE_NAMESPACE_FLOOR,
  RECENT_CASES_CAP,
  recencyWindowStart,
  REVEAL_BATCH,
  visibleCases,
  VisibilityNode,
} from './case-visibility'

// Local-time constructors, like the rule itself. Tue 10 June 2025 is the reference "today".
const TUESDAY = new Date(2025, 5, 10, 14)
const MONDAY_NOON = new Date(2025, 5, 9, 12)
const MONDAY_9 = new Date(2025, 5, 9, 9)
const startOfDay = (d: Date): Date => new Date(d.getFullYear(), d.getMonth(), d.getDate())
const iso = (d: Date): string => d.toISOString()

describe('recencyWindowStart', () => {
  it('is the start of the previous day of activity on a normal weekday', () => {
    const cases = [{ modified: iso(MONDAY_9) }, { modified: iso(MONDAY_NOON) }, { modified: iso(TUESDAY) }]

    expect(recencyWindowStart(cases, TUESDAY)).toEqual(startOfDay(MONDAY_NOON))
  })

  it('is Friday on a Monday after an inactive weekend', () => {
    const friday = new Date(2025, 5, 6, 17)
    const monday = new Date(2025, 5, 9, 8)

    expect(
      recencyWindowStart([{ modified: iso(friday) }, { modified: iso(new Date(2025, 5, 5, 10)) }], monday)
    ).toEqual(new Date(2025, 5, 6))
  })

  it('is the last active day after a long absence', () => {
    const last = new Date(2025, 4, 29, 16)

    expect(recencyWindowStart([{ modified: iso(last) }, { modified: iso(new Date(2025, 4, 20)) }], TUESDAY)).toEqual(
      new Date(2025, 4, 29)
    )
  })

  it('does not move when a case is created or updated today (first activity of the day)', () => {
    const before = [{ modified: iso(MONDAY_NOON) }]
    const after = [...before, { modified: iso(new Date(2025, 5, 10, 8)) }, { created: iso(new Date(2025, 5, 10, 9)) }]

    expect(recencyWindowStart(after, TUESDAY)).toEqual(recencyWindowStart(before, TUESDAY))
  })

  it('is the start of today without any activity before today', () => {
    expect(recencyWindowStart([], TUESDAY)).toEqual(startOfDay(TUESDAY))
    expect(recencyWindowStart([{ modified: iso(new Date(2025, 5, 10, 1)) }], TUESDAY)).toEqual(startOfDay(TUESDAY))
  })

  it('falls back to created when modified is missing, and ignores unparsable timestamps', () => {
    const cases = [{ created: iso(MONDAY_NOON) }, { modified: 'not a date' }, {}, { created: 'nope' }]

    expect(recencyWindowStart(cases, TUESDAY)).toEqual(startOfDay(MONDAY_NOON))
  })
})

describe('visibleCases', () => {
  const windowStart = new Date(2025, 5, 9)
  const recent = (minutesAgo: number): string => iso(new Date(TUESDAY.getTime() - minutesAgo * 60_000))
  const old = (daysAgo: number): string => iso(new Date(TUESDAY.getTime() - daysAgo * 86_400_000))

  const node = (id: string, extra: Partial<VisibilityNode> = {}): VisibilityNode => ({
    id,
    status: 'IDLE',
    children: [],
    ...extra,
  })

  function run(
    roots: VisibilityNode[],
    stamps: Record<string, string>,
    extra: { activeCaseId?: string | null; isActiveNamespace?: boolean; revealed?: number } = {}
  ) {
    return visibleCases(roots, {
      windowStart,
      activeCaseId: extra.activeCaseId ?? null,
      isActiveNamespace: extra.isActiveNamespace ?? false,
      revealed: extra.revealed ?? 0,
      modifiedAt: new Map(Object.entries(stamps)),
    })
  }
  const ids = (nodes: VisibilityNode[]): string[] => nodes.map((n) => n.id)

  /** `count` roots r0 (most recent) … r(count-1), each a minute apart, all inside the window. */
  const recentRoots = (count: number): { roots: VisibilityNode[]; stamps: Record<string, string> } => ({
    roots: Array.from({ length: count }, (_, i) => node(`r${i}`)),
    stamps: Object.fromEntries(Array.from({ length: count }, (_, i) => [`r${i}`, recent(i + 1)])),
  })

  it('shows the recent cases and hides the older ones', () => {
    const result = run([node('new'), node('old')], { new: recent(5), old: old(20) })

    expect(ids(result.shown)).toEqual(['new'])
    expect(ids(result.hidden)).toEqual(['old'])
    expect(result.latestHiddenAt).toBe(old(20))
  })

  it.each([
    ['a favorite', { favorite: true }],
    ['a running case', { status: 'RUNNING' }],
    ['a waiting case', { status: 'PENDING' }],
    ['an unread case', { unread: true }],
  ])('always shows %s, however old', (_label, extra) => {
    const result = run([node('pinned', extra), node('plain')], { pinned: old(60), plain: old(60) })

    expect(ids(result.shown)).toEqual(['pinned'])
    expect(ids(result.hidden)).toEqual(['plain'])
  })

  it('always shows the active case, however old', () => {
    const result = run([node('open'), node('plain')], { open: old(60), plain: old(60) }, { activeCaseId: 'open' })

    expect(ids(result.shown)).toEqual(['open'])
  })

  it('does not count the always-shown cases in the cap', () => {
    const { roots, stamps } = recentRoots(RECENT_CASES_CAP)
    const pinned = node('fav', { favorite: true })
    const result = run([pinned, ...roots], { ...stamps, fav: old(60) })

    expect(result.shown).toHaveLength(RECENT_CASES_CAP + 1)
    expect(result.hidden).toHaveLength(0)
  })

  it.each([
    ['RUNNING', { status: 'RUNNING' }],
    ['PENDING', { status: 'PENDING' }],
    ['unread', { unread: true }],
    ['favorite', { favorite: true }],
  ])('lifts the root of a %s sub-case, at any depth', (_label, extra) => {
    const deep = node('grandchild', extra)
    const root = node('root', { children: [node('child', { children: [deep] })] })
    const result = run([root, node('other')], { root: old(60), other: old(60) })

    expect(ids(result.shown)).toEqual(['root'])
    expect(ids(result.hidden)).toEqual(['other'])
  })

  it('lifts the root of the active sub-case', () => {
    const root = node('root', { children: [node('child')] })
    const result = run([root, node('other')], { root: old(60), other: old(60) }, { activeCaseId: 'child' })

    expect(ids(result.shown)).toEqual(['root'])
  })

  it('caps the recent cases, hidden most recent first', () => {
    const { roots, stamps } = recentRoots(20)
    const result = run(roots, stamps)

    expect(result.shown).toHaveLength(RECENT_CASES_CAP)
    expect(ids(result.hidden)).toEqual(['r15', 'r16', 'r17', 'r18', 'r19'])
    expect(result.latestHiddenAt).toBe(stamps['r15'])
  })

  it('lists at least the floor in the active namespace, and only the recent ones elsewhere', () => {
    const roots = Array.from({ length: 12 }, (_, i) => node(`r${i}`))
    const stamps = Object.fromEntries(roots.map((r, i) => [r.id, i < 2 ? recent(i + 1) : old(10 + i)]))

    const active = run(roots, stamps, { isActiveNamespace: true })
    const other = run(roots, stamps, { isActiveNamespace: false })

    expect(active.shown).toHaveLength(ACTIVE_NAMESPACE_FLOOR)
    expect(ids(active.shown)).toEqual(['r0', 'r1', 'r2', 'r3', 'r4'])
    expect(ids(other.shown)).toEqual(['r0', 'r1'])
  })

  it('counts the floor on non-pinned cases, in addition to the always-shown ones', () => {
    const roots = [node('fav', { favorite: true }), ...Array.from({ length: 8 }, (_, i) => node(`r${i}`))]
    const stamps = Object.fromEntries(roots.map((r, i) => [r.id, old(10 + i)]))
    const result = run(roots, stamps, { isActiveNamespace: true })

    expect(result.shown).toHaveLength(1 + ACTIVE_NAMESPACE_FLOOR)
  })

  it('shows nothing of a dormant namespace, and tells when it was last active', () => {
    const roots = [node('a'), node('b'), node('c')]
    const result = run(roots, { a: old(30), b: old(12), c: old(40) })

    expect(result.shown).toEqual([])
    expect(ids(result.hidden)).toEqual(['b', 'a', 'c'])
    expect(result.latestHiddenAt).toBe(old(12))
  })

  it('has no latest hidden timestamp when nothing is hidden', () => {
    const result = run([node('a')], { a: recent(1) })

    expect(result.hidden).toEqual([])
    expect(result.latestHiddenAt).toBeNull()
  })

  it('reveals one batch per click, by recency, without duplicates', () => {
    const roots = Array.from({ length: 30 }, (_, i) => node(`r${i}`))
    const stamps = Object.fromEntries(roots.map((r, i) => [r.id, old(10 + i)]))

    const first = run(roots, stamps, { revealed: 1 })
    expect(ids(first.shown)).toEqual(roots.slice(0, REVEAL_BATCH).map((r) => r.id))
    expect(first.hidden).toHaveLength(20)

    const everything = run(roots, stamps, { revealed: 10 })
    expect(everything.shown).toHaveLength(30)
    expect(new Set(ids(everything.shown)).size).toBe(30)
    expect(everything.hidden).toEqual([])
  })

  it('treats a negative reveal count as none', () => {
    const result = run([node('a'), node('b')], { a: old(30), b: recent(1) }, { revealed: -3 })

    expect(ids(result.shown)).toEqual(['b'])
  })

  it('keeps the input order and does not mutate the input', () => {
    const roots = [node('fav', { favorite: true }), node('older'), node('newer')]
    const stamps = { fav: old(60), older: recent(30), newer: recent(2) }
    const snapshot = ids(roots)
    const result = run(roots, stamps)

    expect(ids(result.shown)).toEqual(['fav', 'older', 'newer'])
    expect(ids(roots)).toEqual(snapshot)
  })

  it('treats a missing timestamp as the oldest', () => {
    const result = run([node('undated'), node('dated')], { dated: recent(1) })

    expect(ids(result.shown)).toEqual(['dated'])
    expect(ids(result.hidden)).toEqual(['undated'])
  })
})
