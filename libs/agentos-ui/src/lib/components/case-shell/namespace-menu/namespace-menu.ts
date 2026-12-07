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
 * Whether the list was fetched by a platform admin. The server gives a platform admin the role SUPER-ADMIN on every
 * namespace of the platform, and nobody else ever gets it: their list is then the whole platform, not their memberships.
 */
export function isPlatformAdminList(namespaces: readonly NamespaceListItem[]): boolean {
  return namespaces.some((ns) => ns.role === 'SUPER-ADMIN')
}

/**
 * The namespaces shown when nothing is searched, in display order: the personal namespace first, then the starred ones
 * and the open one (so that the user always sees where they are), alphabetically. Shared by the namespace menu and the
 * sidebar of a platform admin, so that both show the same namespaces.
 *
 * A user who starred nothing gets every namespace, so the list is never empty for them: their list is their
 * memberships, short and all theirs. A platform admin never gets that fallback, since their list is the whole platform.
 */
export function pinnedNamespaces(
  namespaces: readonly NamespaceListItem[],
  selectedId: string | null
): NamespaceListItem[] {
  const personalItem = namespaces.find((ns) => ns.personal === true) ?? null
  const rest = namespaces.filter((ns) => ns !== personalItem)
  const showEverything = !namespaces.some((ns) => ns.favorite === true) && !isPlatformAdminList(namespaces)
  const others = showEverything ? rest : rest.filter((ns) => ns.favorite === true || ns.id === selectedId)
  return [...(personalItem ? [personalItem] : []), ...[...others].sort(compareNamespaceNames)]
}

/**
 * The ordering and filtering rule of the namespace menu.
 *
 * - the personal namespace of the caller comes first, and is never among the others;
 * - with a query: every namespace whose name contains it (case and accent insensitive), starred or not;
 * - without a query: {@link pinnedNamespaces}, the starred namespaces plus the open one (a user who starred nothing,
 *   a platform admin apart, gets every namespace);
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

  return {
    personal: personalItem,
    others: pinnedNamespaces(namespaces, selectedId).filter((ns) => ns !== personalItem),
  }
}
