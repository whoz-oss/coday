import { NamespaceListItem } from '@whoz-oss/agentos-api-client'

/** Above this number of namespaces, the lists collapse to personal + starred + open, with a "Show N more" toggle. */
export const NAMESPACE_VISIBILITY_THRESHOLD = 5

/** Tooltip and accessible label of every namespace star: the star marks the one favorite, the landing namespace. */
export const FAVORITE_NAMESPACE_LABEL = 'Default namespace when accessing Coday'

/** Alphabetical order, insensitive to case and accents, with numbers in numeric order ("ns 2" before "ns 10"). */
export const compareNamespaceNames = (a: Pick<NamespaceListItem, 'name'>, b: Pick<NamespaceListItem, 'name'>): number =>
  a.name.localeCompare(b.name, undefined, { sensitivity: 'base', numeric: true })

/** Lowercases and strips the accents, so that a search ignores both. */
export const foldNamespaceText = (text: string): string =>
  text
    .normalize('NFD')
    .replace(/\p{Diacritic}/gu, '')
    .toLowerCase()

/** The namespaces a list shows and those it leaves behind its "Show N more" line. */
export interface NamespaceVisibility {
  /** Input order preserved: the ordering is the job of `buildNamespaceGroups`. */
  shown: NamespaceListItem[]
  /** Input order preserved. */
  hidden: NamespaceListItem[]
  /** More namespaces than the threshold: the more/less toggle exists. Independent of the query. */
  collapsible: boolean
}

/**
 * The one rule that decides which namespaces the namespace menu, the "All at once" sections and the compact-rail
 * badges show. The role of the user plays no part, and a star sorts but never hides.
 *
 * - with a query: every namespace whose name contains it (case and accent insensitive), whatever `showAll`;
 * - with `threshold` namespaces or fewer, or when `showAll` is set: every namespace;
 * - otherwise: the personal namespace, the starred ones and the open one (`activeId`); the rest is hidden.
 *
 * Every namespace is in exactly one of `shown` / `hidden` (a search drops the non-matching ones from both). The input
 * is never mutated.
 */
export function visibleNamespaces(
  namespaces: readonly NamespaceListItem[],
  activeId: string | null,
  query: string,
  showAll: boolean,
  threshold = NAMESPACE_VISIBILITY_THRESHOLD
): NamespaceVisibility {
  const collapsible = namespaces.length > threshold
  const needle = foldNamespaceText(query.trim())

  if (needle !== '') {
    return {
      shown: namespaces.filter((ns) => foldNamespaceText(ns.name).includes(needle)),
      hidden: [],
      collapsible,
    }
  }
  if (!collapsible || showAll) return { shown: [...namespaces], hidden: [], collapsible }

  const isPinned = (ns: NamespaceListItem): boolean =>
    ns.personal === true || ns.favorite === true || ns.id === activeId
  return { shown: namespaces.filter(isPinned), hidden: namespaces.filter((ns) => !isPinned(ns)), collapsible }
}
