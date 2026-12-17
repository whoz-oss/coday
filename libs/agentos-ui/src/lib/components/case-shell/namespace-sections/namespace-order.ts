import { NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { compareNamespaceNames } from '../namespace-visibility'

/**
 * The groups of namespaces shown at once, in display order, empty groups left out: the favorite namespace (the one
 * the user lands on), then the personal namespace when it is not the favorite, then the others, alphabetical. Every
 * namespace it is given appears exactly once: which ones are given is decided by `visibleNamespaces`. The favorite is
 * the first item flagged `favorite` (there is exactly one; the first wins if a server ever sends several).
 */
export function buildNamespaceGroups(namespaces: readonly NamespaceListItem[]): NamespaceListItem[][] {
  const favorite = namespaces.find((ns) => ns.favorite === true) ?? null
  const personal = namespaces.find((ns) => ns.personal === true && ns !== favorite) ?? null
  const others = namespaces.filter((ns) => ns !== favorite && ns !== personal).sort(compareNamespaceNames)
  return [favorite ? [favorite] : [], personal ? [personal] : [], others].filter((group) => group.length > 0)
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
