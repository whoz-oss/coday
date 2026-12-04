import { NamespaceListItem } from '@whoz-oss/agentos-api-client'

/** What the namespace menu shows: the favorite first (then a separator), the others below. */
export interface NamespaceMenuModel {
  favorite: NamespaceListItem | null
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

/** Pin the matching favorite first. List all other matches with the personal namespace first, then by name. */
export function buildNamespaceMenu(namespaces: readonly NamespaceListItem[], query: string): NamespaceMenuModel {
  const favorite = namespaces.find((ns) => ns.favorite === true) ?? null
  const needle = fold(query.trim())
  const matches = (ns: NamespaceListItem): boolean => !needle || fold(ns.name).includes(needle)
  const others = namespaces
    .filter((ns) => ns !== favorite && matches(ns))
    .sort((a, b) => Number(b.personal === true) - Number(a.personal === true) || compareNamespaceNames(a, b))
  return { favorite: favorite && matches(favorite) ? favorite : null, others }
}
