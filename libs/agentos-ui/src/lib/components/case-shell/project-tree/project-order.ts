import type { ProjectListItem } from '@whoz-oss/agentos-api-client'

/** localStorage key of the explicit fold / unfold choices of the project nodes, a JSON object `{ [projectId]: boolean }`. */
export const PROJECT_NODES_STORAGE_KEY = 'agentos.sidebar.projectNodes'

/** The stored choices, or none when absent, unreadable or not an object of booleans. */
export function readStoredProjectNodes(): Record<string, boolean> {
  try {
    const parsed: unknown = JSON.parse(localStorage.getItem(PROJECT_NODES_STORAGE_KEY) ?? '{}')
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return {}
    return Object.fromEntries(Object.entries(parsed).filter(([, value]) => typeof value === 'boolean'))
  } catch {
    return {}
  }
}

/** Remembers the choices in the browser; the choice still applies for the session when the storage is unavailable. */
export function storeProjectNodes(choices: Readonly<Record<string, boolean>>): void {
  try {
    localStorage.setItem(PROJECT_NODES_STORAGE_KEY, JSON.stringify(choices))
  } catch {
    // localStorage may be unavailable (e.g. private mode).
  }
}

/** Rank of a project in the tree: with activity first, then those with no case, then the ones the caller cannot open. */
function rank(project: ProjectListItem): number {
  if (!project.accessible) return 2
  return project.lastActivityAt ? 0 : 1
}

/**
 * The projects in the order of the sidebar tree (#2121): the accessible ones with cases by descending last activity,
 * then the accessible ones with no case, then the locked ones (not a member), the last two groups by name. A tie on the
 * date falls back on the name, so the order never jumps between two renders.
 */
export function sortProjectsByActivity(projects: readonly ProjectListItem[]): ProjectListItem[] {
  return [...projects].sort((a, b) => {
    const byRank = rank(a) - rank(b)
    if (byRank !== 0) return byRank
    if (rank(a) === 0) {
      const byDate = Date.parse(b.lastActivityAt ?? '') - Date.parse(a.lastActivityAt ?? '')
      if (byDate !== 0 && !Number.isNaN(byDate)) return byDate
    }
    return a.name.localeCompare(b.name, undefined, { sensitivity: 'base' })
  })
}

/**
 * Whether the node of a project is unfolded. An explicit choice of the user wins; without one, only the project in view
 * is unfolded (like the ancestors of the open case in the case list). Projects are folded by default.
 */
export function isProjectExpanded(
  projectId: string,
  inViewId: string | null,
  overrides: Readonly<Record<string, boolean>>
): boolean {
  return overrides[projectId] ?? projectId === inViewId
}
