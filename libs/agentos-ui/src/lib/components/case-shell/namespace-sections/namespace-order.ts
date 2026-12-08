import { NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { compareNamespaceNames } from '../namespace-visibility'

/**
 * The groups of namespaces shown at once, in display order, empty groups left out: the personal namespace, then the
 * starred ones, then the others. Starred and others are alphabetical. Every namespace it is given appears exactly once:
 * which ones are given is decided by `visibleNamespaces`.
 */
export function buildNamespaceGroups(namespaces: readonly NamespaceListItem[]): NamespaceListItem[][] {
  const personal = namespaces.find((ns) => ns.personal === true) ?? null
  const rest = namespaces.filter((ns) => ns !== personal)
  const starred = rest.filter((ns) => ns.favorite === true).sort(compareNamespaceNames)
  const others = rest.filter((ns) => ns.favorite !== true).sort(compareNamespaceNames)
  return [personal ? [personal] : [], starred, others].filter((group) => group.length > 0)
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
