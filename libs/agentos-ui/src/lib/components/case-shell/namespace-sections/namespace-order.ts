import { NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { compareNamespaceNames, isPlatformAdminList, pinnedNamespaces } from '../namespace-menu/namespace-menu'

/**
 * The groups of namespaces shown at once, in display order, empty groups left out: the personal namespace, then the
 * starred ones, then the others. Starred and others are alphabetical. Every namespace it is given appears exactly once:
 * which ones are given is decided by {@link sidebarNamespaces}.
 */
export function buildNamespaceGroups(namespaces: readonly NamespaceListItem[]): NamespaceListItem[][] {
  const personal = namespaces.find((ns) => ns.personal === true) ?? null
  const rest = namespaces.filter((ns) => ns !== personal)
  const starred = rest.filter((ns) => ns.favorite === true).sort(compareNamespaceNames)
  const others = rest.filter((ns) => ns.favorite !== true).sort(compareNamespaceNames)
  return [personal ? [personal] : [], starred, others].filter((group) => group.length > 0)
}

/** The namespaces of the "All at once" sidebar: those that get a section or a badge, and those left out. */
export interface SidebarNamespaces {
  shown: NamespaceListItem[]
  hidden: NamespaceListItem[]
}

/**
 * Which namespaces the "All at once" sidebar shows.
 *
 * - Anybody but a platform admin: all of them. Their list is their memberships, and all of it is theirs.
 * - A platform admin, whose list is the whole platform: the same namespaces as the namespace menu (personal, starred,
 *   the open one, see {@link pinnedNamespaces}), plus, while a search runs, every other namespace whose name contains
 *   it. The others are hidden, so that the sidebar (and a search, which loads the cases of what it shows) does not
 *   reach hundreds of namespaces.
 *
 * [query] is the search the sidebar really runs (already long enough), empty when there is none.
 */
export function sidebarNamespaces(
  namespaces: readonly NamespaceListItem[],
  activeId: string | null,
  query = ''
): SidebarNamespaces {
  if (!isPlatformAdminList(namespaces)) return { shown: [...namespaces], hidden: [] }
  const pinned = new Set(pinnedNamespaces(namespaces, activeId).map((ns) => ns.id))
  const needle = query.trim().toLowerCase()
  const isShown = (ns: NamespaceListItem): boolean =>
    pinned.has(ns.id) || (needle !== '' && ns.name.toLowerCase().includes(needle))
  return { shown: namespaces.filter(isShown), hidden: namespaces.filter((ns) => !isShown(ns)) }
}

/**
 * Initials of a namespace: the first letters of its first two words (split on spaces, '-', '_' and '.'), else its
 * first two characters, uppercased; '?' when the name is empty.
 */
export function namespaceInitials(name: string | null | undefined): string {
  const trimmed = (name ?? '').trim()
  if (!trimmed) return '?'
  const words = trimmed.split(/[\s\-_.]+/).filter((word) => word.length > 0)
  const initials = words.length >= 2 ? words[0]!.charAt(0) + words[1]!.charAt(0) : trimmed.slice(0, 2)
  return initials.toUpperCase()
}
