import { AdminCaseListing, Case, NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { CaseListMode } from '../../../services/case-state.service'
import { caseMatchesQuery } from '../../case-drawer/case-drawer.component'
import { CaseItemComponent } from '../../case-item/case-item.component'

/**
 * Shortest search that goes through every namespace. Searching loads the cases of the namespaces that are not open, so
 * a single letter, which matches nearly everything, must not start one request per namespace (a platform admin sees
 * dozens).
 */
export const MIN_SEARCH_LENGTH = 2

/** The query a search really runs: the trimmed text, or none while it is shorter than [MIN_SEARCH_LENGTH]. */
export function searchQueryOf(raw: string): string {
  const query = raw.trim()
  return query.length >= MIN_SEARCH_LENGTH ? query : ''
}

/**
 * Whether the section of a namespace is expanded. An explicit choice of the user wins, except for the active
 * namespace, which is always expanded (the user is working in it). Without a choice: the personal, the starred and the
 * active namespaces are expanded, the others collapsed, so that a platform admin with dozens of namespaces does not
 * load them all.
 */
export function isSectionExpanded(
  namespace: NamespaceListItem,
  activeId: string | null,
  overrides: Readonly<Record<string, boolean>>
): boolean {
  if (namespace.id === activeId) return true
  const chosen = overrides[namespace.id]
  if (chosen !== undefined) return chosen
  return namespace.personal === true || namespace.favorite === true
}

/**
 * The case listing a namespace imposes on the caller. Only an administrator of the namespace (role ADMIN or
 * SUPER-ADMIN) is concerned by its resolved `adminCaseListingEffective`; anybody else, and an admin of a server that
 * does not send it, sees their own cases (OWN). It only changes what the list shows: the server decides who may read
 * what.
 */
export function caseListingFor(namespace: NamespaceListItem | null | undefined): AdminCaseListing {
  const isNamespaceAdmin = namespace?.role === 'ADMIN' || namespace?.role === 'SUPER-ADMIN'
  return isNamespaceAdmin ? (namespace?.adminCaseListingEffective ?? AdminCaseListing.OWN) : AdminCaseListing.OWN
}

/**
 * The list a listing imposes, or null when the caller chooses (SWITCH): OWN is always `mine`, ALL is always `all`.
 */
export function forcedListModeFor(listing: AdminCaseListing): CaseListMode | null {
  switch (listing) {
    case AdminCaseListing.ALL:
      return 'all'
    case AdminCaseListing.SWITCH:
      return null
    default:
      return 'mine'
  }
}

/**
 * Whether a section is shown under a filter: the query is empty, or matches the namespace name (the section is then
 * shown with all its cases), or matches one of its loaded cases. A section whose cases are not loaded (collapsed, or
 * first load in flight) can only match by name.
 */
export function sectionMatches(
  namespace: Pick<NamespaceListItem, 'name'>,
  cases: readonly Case[] | null,
  query: string
): boolean {
  const needle = query.trim().toLowerCase()
  if (!needle) return true
  if (namespace.name.toLowerCase().includes(needle)) return true
  return (cases ?? []).some((item) => caseMatchesQuery(CaseItemComponent.toListItem(item), needle))
}
