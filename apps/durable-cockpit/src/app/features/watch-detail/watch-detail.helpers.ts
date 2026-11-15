import { itemSamples } from '../../core/items'
import { Incident, IncidentCategory, LogSample } from '../../core/models'

export interface LogLine extends LogSample {
  incidentId: string
  category: IncidentCategory
  critical: boolean
}

/** Newest first, every sample (or piece of evidence) of every item, tagged with its item. */
export function logLines(incidents: Incident[]): LogLine[] {
  return incidents
    .flatMap((i) => itemSamples(i).map((s) => ({ ...s, incidentId: i.id, category: i.category, critical: i.critical })))
    .sort((a, b) => b.timestamp.localeCompare(a.timestamp))
}

/** What a Jira watch shows in its banner: tickets waiting for information, handed to Factory (or about to be), and with a PR in review. */
export interface JiraCounts {
  needsInfo: number
  fixing: number
  inReview: number
}

/**
 * Counts of a Jira watch by watch status. The breakdown of the service covers every item of the watch; without it (not
 * loaded yet, older service) the listed items stand in.
 */
export function jiraCountsOf(byStatus: Record<string, number> | undefined, listed: Incident[]): JiraCounts {
  const counts =
    byStatus ??
    listed.reduce<Record<string, number>>((acc, i) => ({ ...acc, [i.status]: (acc[i.status] ?? 0) + 1 }), {})
  return {
    needsInfo: counts['NEEDS_INFO'] ?? 0,
    fixing: (counts['FIXING'] ?? 0) + (counts['TICKETED'] ?? 0) + (counts['DETECTED'] ?? 0),
    inReview: counts['IN_REVIEW'] ?? 0,
  }
}

/** Rows of a breakdown map, biggest first, with the share of the biggest for the bar width. */
export function breakdownRows(map: Record<string, number>): { key: string; count: number; pct: number }[] {
  const entries = Object.entries(map).sort((a, b) => b[1] - a[1])
  const max = entries[0]?.[1] ?? 0
  return entries.map(([key, count]) => ({ key, count, pct: max ? Math.round((count / max) * 100) : 0 }))
}
