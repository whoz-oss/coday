import { NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { buildNamespaceGroups } from '../namespace-sections/namespace-order'
import { visibleNamespaces } from '../namespace-visibility'

/** What the namespace menu shows. */
export interface NamespaceMenuModel {
  /** The groups in display order, empty ones left out: favorite, personal, others. A separator goes between groups. */
  groups: NamespaceListItem[][]
  /** The namespaces behind the "Show N more" line. */
  hidden: NamespaceListItem[]
  /** More namespaces than the threshold: the more/less line exists (unless a filter is typed). */
  collapsible: boolean
  /** A filter is typed: the more/less line is not shown, every namespace is searched. */
  filtering: boolean
}

/**
 * The ordering and filtering rule of the namespace menu: {@link visibleNamespaces} decides which namespaces are shown
 * (the same rule as the sidebar sections and the rail badges), and {@link buildNamespaceGroups} orders them: the
 * favorite namespace (the landing one), the personal namespace when it is not the favorite, then the others, alphabetically.
 */
export function buildNamespaceMenu(
  namespaces: readonly NamespaceListItem[],
  query: string,
  selectedId: string | null,
  showAll: boolean
): NamespaceMenuModel {
  const { shown, hidden, collapsible } = visibleNamespaces(namespaces, selectedId, query, showAll)
  return { groups: buildNamespaceGroups(shown), hidden, collapsible, filtering: query.trim() !== '' }
}
