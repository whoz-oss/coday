import { NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { compareNamespaceNames } from '../case-shell/namespace-menu/namespace-menu'

/**
 * The namespaces a case can be continued in: every namespace of the caller but the one of the case, the personal one
 * first and the others in alphabetical order.
 *
 * No filter on the role: the namespace list holds the namespaces the caller can read, which is what creating a case
 * there takes.
 */
export function continueTargets(
  namespaces: readonly NamespaceListItem[],
  sourceNamespaceId: string | null
): NamespaceListItem[] {
  const candidates = namespaces.filter((namespace) => namespace.id !== sourceNamespaceId)
  const personal = candidates.filter((namespace) => namespace.personal === true)
  const others = candidates.filter((namespace) => namespace.personal !== true).sort(compareNamespaceNames)
  return [...personal, ...others]
}
