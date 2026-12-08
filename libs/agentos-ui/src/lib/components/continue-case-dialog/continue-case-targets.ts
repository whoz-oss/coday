import { NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { compareNamespaceNames } from '../case-shell/namespace-menu/namespace-menu'

/**
 * The namespaces a case can be continued in: every namespace of the caller, the namespace of the case first (a case can
 * be continued in its own namespace), then the personal one, then the others in alphabetical order.
 *
 * The namespace of the case is listed once, first, even when it is the personal one. When it is absent from the list (or
 * unknown), the list starts with the personal namespace.
 *
 * No filter on the role: the namespace list holds the namespaces the caller can read, which is what creating a case
 * there takes.
 */
export function continueTargets(
  namespaces: readonly NamespaceListItem[],
  sourceNamespaceId: string | null
): NamespaceListItem[] {
  const current = namespaces.find((namespace) => namespace.id === sourceNamespaceId)
  const rest = namespaces.filter((namespace) => namespace.id !== sourceNamespaceId)
  const personal = rest.filter((namespace) => namespace.personal === true)
  const others = rest.filter((namespace) => namespace.personal !== true).sort(compareNamespaceNames)
  return [...(current ? [current] : []), ...personal, ...others]
}
