import { NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { SHARED_WITH_ME_LABEL } from '../../../services/shared-with-me'

/** What the namespace menu shows: the personal namespace first (then a separator), the others below. */
export interface NamespaceMenuModel {
  personal: NamespaceListItem | null
  others: NamespaceListItem[]
}

/** Alphabetical order, insensitive to case and accents, with numbers in numeric order ("ns 2" before "ns 10"). */
export const compareNamespaceNames = (a: Pick<NamespaceListItem, 'name'>, b: Pick<NamespaceListItem, 'name'>): number =>
  a.name.localeCompare(b.name, undefined, { sensitivity: 'base', numeric: true })

const fold = (text: string): string =>
  text
    .normalize('NFD')
    .replace(/\p{Diacritic}/gu, '')
    .toLowerCase()

/** Whether the "Shared with me" entry shows: always without a query, else when its label contains the query. */
export const showsSharedEntry = (query: string): boolean => {
  const needle = fold(query.trim())
  return !needle || fold(SHARED_WITH_ME_LABEL).includes(needle)
}

/**
 * The ordering and filtering rule of the namespace menu.
 *
 * - the personal namespace of the caller comes first, and is never among the others;
 * - with a query: every namespace whose name contains it (case and accent insensitive), starred or not;
 * - without a query: the starred namespaces, plus the open one so that the user always sees where they are;
 *   a user who starred nothing gets every namespace, so the menu is never empty for them;
 * - the others are in alphabetical order.
 */
export function buildNamespaceMenu(
  namespaces: readonly NamespaceListItem[],
  query: string,
  selectedId: string | null
): NamespaceMenuModel {
  const personalItem = namespaces.find((ns) => ns.personal === true) ?? null
  const rest = namespaces.filter((ns) => ns !== personalItem)
  const needle = fold(query.trim())

  if (needle) {
    const matches = (ns: NamespaceListItem): boolean => fold(ns.name).includes(needle)
    return {
      personal: personalItem && matches(personalItem) ? personalItem : null,
      others: rest.filter(matches).sort(compareNamespaceNames),
    }
  }

  const anyStarred = namespaces.some((ns) => ns.favorite === true)
  const others = anyStarred ? rest.filter((ns) => ns.favorite === true || ns.id === selectedId) : rest
  return { personal: personalItem, others: [...others].sort(compareNamespaceNames) }
}
