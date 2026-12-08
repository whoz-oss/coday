import { FactoryRun, RunCardState } from '../../core/models'

export type RunStatusKey = RunCardState | 'destroyed'

/** Display order and labels of the filter chips (English UI, #1710). */
export const RUN_STATUS_OPTIONS: ReadonlyArray<{ value: RunStatusKey; label: string }> = [
  { value: 'running', label: 'Running' },
  { value: 'pending', label: 'Waiting' },
  { value: 'waiting_human', label: 'Waiting for human' },
  { value: 'blocked', label: 'Blocked' },
  { value: 'failed', label: 'Failed' },
  { value: 'succeeded', label: 'Completed' },
  { value: 'destroyed', label: 'Destroyed' },
]

/** localStorage key of the Workstreams status selection (absent means All). */
export const STATUS_FILTER_STORAGE_KEY = 'factory-cockpit.workstreams-status-filter'
export const ALL_STATUSES = 'all'

/** Known statuses, deduplicated in chip order. */
export function normalizeStatuses(values: readonly unknown[]): RunStatusKey[] {
  return RUN_STATUS_OPTIONS.map((option) => option.value).filter((value) => values.includes(value))
}

export function readStoredStatusFilter(): RunStatusKey[] {
  try {
    const raw = localStorage.getItem(STATUS_FILTER_STORAGE_KEY)
    if (!raw) return []
    const parsed: unknown = JSON.parse(raw)
    return Array.isArray(parsed) ? normalizeStatuses(parsed) : []
  } catch {
    return []
  }
}

export function writeStoredStatusFilter(statuses: readonly RunStatusKey[]): void {
  try {
    const normalized = normalizeStatuses(statuses)
    if (normalized.length) localStorage.setItem(STATUS_FILTER_STORAGE_KEY, JSON.stringify(normalized))
    else localStorage.removeItem(STATUS_FILTER_STORAGE_KEY)
  } catch {
    // Storage unavailable: the selection is not remembered.
  }
}

/** Apply a listbox change while preserving a hidden Destroyed selection. */
export function nextStatusSelection(
  chipValues: readonly unknown[],
  active: readonly RunStatusKey[],
  stored: readonly RunStatusKey[],
  destroyedVisible: boolean
): RunStatusKey[] {
  if (chipValues.includes(ALL_STATUSES) && active.length > 0) return []
  const picked = normalizeStatuses(chipValues)
  return !destroyedVisible && stored.includes('destroyed') ? normalizeStatuses([...picked, 'destroyed']) : picked
}

/** Label of each status, shared by the filter chips and the run card state line so they can never diverge. */
export const RUN_STATUS_LABELS: Record<RunStatusKey, string> = Object.fromEntries(
  RUN_STATUS_OPTIONS.map((option) => [option.value, option.label])
) as Record<RunStatusKey, string>

/**
 * Effective status bucket of a run. Same precedence as the run card state (`run-card.view.ts`):
 * destroyed first, then `cardState`, default pending ("waiting").
 */
export function runStatusKey(run: FactoryRun): RunStatusKey {
  if (run.status === 'destroyed') return 'destroyed'
  return run.run?.cardState ?? 'pending'
}
