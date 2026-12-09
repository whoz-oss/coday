import { CaseStatusEventStatusEnum } from '@whoz-oss/agentos-api-client'

/** Recent root cases a section lists at most, the always-shown ones excluded. */
export const RECENT_CASES_CAP = 15

/** Most recent non-pinned root cases the section of the active namespace always lists. */
export const ACTIVE_NAMESPACE_FLOOR = 5

/** Root cases revealed by one "Show N more". */
export const REVEAL_BATCH = 10

/** Structural subset of the drawer tree items that the rule reads. */
export interface VisibilityNode {
  id: string
  favorite?: boolean
  status: string
  unread?: boolean
  children: VisibilityNode[]
}

const timeOf = (iso: string | undefined | null): number => (iso ? new Date(iso).getTime() : Number.NaN)

/**
 * Start (local time) of the recency window of the sidebar: the day of the latest activity before today, across all the
 * given cases (roots and sub-cases of every namespace), or the start of today when nothing happened before today.
 *
 * Only the days before today count, so the window does not move when a case is created or updated today: the cases of
 * the previous active day stay visible (a Monday after a weekend shows Friday, a return from holidays shows the last
 * active day).
 */
export function recencyWindowStart(cases: readonly { modified?: string; created?: string }[], now: Date): Date {
  const startOfToday = new Date(now.getFullYear(), now.getMonth(), now.getDate())
  let latest = Number.NaN
  for (const item of cases) {
    const ts = timeOf(item.modified ?? item.created)
    if (Number.isNaN(ts) || ts >= startOfToday.getTime()) continue
    if (Number.isNaN(latest) || ts > latest) latest = ts
  }
  if (Number.isNaN(latest)) return startOfToday
  const day = new Date(latest)
  return new Date(day.getFullYear(), day.getMonth(), day.getDate())
}

export interface CaseVisibilityOptions {
  windowStart: Date
  activeCaseId: string | null
  /** The section is the namespace of the URL: it always lists at least {@link ACTIVE_NAMESPACE_FLOOR} recent cases. */
  isActiveNamespace: boolean
  /** Number of "Show N more" clicks, 0 at rest. */
  revealed: number
  /** Id → `modified ?? created` (ISO), the timestamp already used for the grouping. */
  modifiedAt: ReadonlyMap<string, string>
}

/** The root cases a section lists and those it leaves behind its "Show N more" line. */
export interface CaseVisibility<T> {
  /** Input order preserved, so that the group headers stay right. */
  shown: T[]
  /** Most recent first. */
  hidden: T[]
  /** `modifiedAt` of the most recent hidden root, null when nothing is hidden. */
  latestHiddenAt: string | null
}

/** A case that is never hidden: favorite, open, running, waiting or unread, itself or through a sub-case. */
function isPinned(node: VisibilityNode, activeCaseId: string | null): boolean {
  return (
    node.favorite === true ||
    node.id === activeCaseId ||
    node.status === CaseStatusEventStatusEnum.RUNNING ||
    node.status === CaseStatusEventStatusEnum.PENDING ||
    node.unread === true ||
    node.children.some((child) => isPinned(child, activeCaseId))
  )
}

/**
 * The one rule that decides which root cases a namespace section lists.
 *
 * - always listed, whatever their age and outside the cap: favorites, the open case, running (RUNNING), waiting
 *   (PENDING) and unread cases; a sub-case in one of these states lifts its root;
 * - the other roots, most recent first: those modified on or after `windowStart`, at most {@link RECENT_CASES_CAP};
 * - in the active namespace, at least {@link ACTIVE_NAMESPACE_FLOOR} of them, recent or not;
 * - each `revealed` click adds {@link REVEAL_BATCH} more, by recency.
 *
 * The input is never mutated.
 */
export function visibleCases<T extends VisibilityNode>(
  roots: readonly T[],
  options: CaseVisibilityOptions
): CaseVisibility<T> {
  const { windowStart, activeCaseId, isActiveNamespace, modifiedAt } = options
  const revealed = Math.max(0, options.revealed)

  const pinned = roots.filter((root) => isPinned(root, activeCaseId))
  const pinnedIds = new Set(pinned.map((root) => root.id))
  const stamp = (root: T): number => {
    const ts = timeOf(modifiedAt.get(root.id))
    return Number.isNaN(ts) ? Number.NEGATIVE_INFINITY : ts
  }
  const byRecency = (a: T, b: T): number => {
    // Not a subtraction: two undated roots would give -Infinity - -Infinity = NaN.
    const [sa, sb] = [stamp(a), stamp(b)]
    return sa === sb ? 0 : sb > sa ? 1 : -1
  }
  const candidates = roots.filter((root) => !pinnedIds.has(root.id)).sort(byRecency)

  const recentCount = Math.min(
    RECENT_CASES_CAP,
    candidates.filter((root) => stamp(root) >= windowStart.getTime()).length
  )
  const base = isActiveNamespace ? Math.max(recentCount, ACTIVE_NAMESPACE_FLOOR) : recentCount
  const visibleCount = Math.min(candidates.length, base + revealed * REVEAL_BATCH)

  const kept = new Set([...pinnedIds, ...candidates.slice(0, visibleCount).map((root) => root.id)])
  const hidden = candidates.slice(visibleCount)
  const [latestHidden] = hidden
  return {
    shown: roots.filter((root) => kept.has(root.id)),
    hidden,
    latestHiddenAt: latestHidden ? (modifiedAt.get(latestHidden.id) ?? null) : null,
  }
}
