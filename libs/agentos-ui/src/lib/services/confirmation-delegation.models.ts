/**
 * Models of the confirmation delegation: who may approve or reject the tool confirmations of a run besides the user
 * it acts for.
 *
 * They are declared here, by hand, after the backend contract (`ConfirmationDelegation`, `CaseConfirmationController`),
 * so that the screens compile before `pnpm nx run agentos-service:regenerate` has produced the generated ones; the
 * shapes are the same, and these can be replaced by the generated types afterwards.
 */

/** DISALLOW: only the user the run acts for. ALLOW: case administrators too. PER_CASE: each case decides. */
export type ConfirmationDelegationMode = 'DISALLOW' | 'ALLOW' | 'PER_CASE'

/** A namespace or case setting. An empty `allowedTools` means every tool (a personal-account tool must be named). */
export interface ConfirmationDelegation {
  mode: ConfirmationDelegationMode
  allowedTools?: string[]
}

/** What `GET /api/cases/{caseId}/confirmations/{pendingEventId}/answerability` answers for the caller. */
export interface ConfirmationAnswerability {
  pendingEventId: string
  toolName: string
  /** The user the run acts for: the tool runs with their credentials, whoever approves. */
  principalUserId?: string | null
  principalDisplayName?: string | null
  mayAnswer: boolean
  /** When `mayAnswer` is false: the server's explanation, which names the setting to change. */
  reason?: string | null
}

/** The body of `PUT /api/cases/{caseId}/confirmation-delegation`; an absent value removes the case setting. */
export interface CaseConfirmationDelegationRequest {
  confirmationDelegation?: ConfirmationDelegation | null
}

/** The choices of a namespace, in display order. The first one, the default, carries the empty value. */
export const NAMESPACE_DELEGATION_OPTIONS: ReadonlyArray<{ value: ConfirmationDelegationMode | ''; label: string }> = [
  { value: '', label: 'Default' },
  { value: 'DISALLOW', label: 'Only the user the run acts for' },
  { value: 'ALLOW', label: 'Case administrators too' },
  { value: 'PER_CASE', label: 'Each case decides' },
]

/** The choices of a case: it only narrows, so it never offers PER_CASE. */
export const CASE_DELEGATION_OPTIONS: ReadonlyArray<{ value: Exclude<ConfirmationDelegationMode, 'PER_CASE'>; label: string }> = [
  { value: 'DISALLOW', label: 'Only the user the run acts for' },
  { value: 'ALLOW', label: 'Case administrators too' },
]

/** The tool patterns typed one per line (or separated by commas) in a form, trimmed, without blanks or duplicates. */
export function parseToolPatterns(text: string): string[] {
  return [
    ...new Set(
      text
        .split(/[\n,]/)
        .map((pattern) => pattern.trim())
        .filter((pattern) => pattern.length > 0)
    ),
  ]
}

/** The inverse of [parseToolPatterns], for a form field. */
export function formatToolPatterns(patterns: readonly string[] | undefined | null): string {
  return (patterns ?? []).join('\n')
}

/**
 * Whether a typed pattern is well formed, mirroring the server: an exact tool name (`FILES__writeFile`) or every tool
 * of an integration (`GITHUB__*`). The server applies the rule again and stays the judge.
 */
export function isToolPattern(pattern: string): boolean {
  const separator = pattern.indexOf('__')
  if (separator <= 0 || /\s/.test(pattern)) return false
  const integration = pattern.slice(0, separator)
  const tool = pattern.slice(separator + 2)
  return tool.length > 0 && !integration.includes('*') && (tool === '*' || !tool.includes('*'))
}

/**
 * Whether each tool a case lists is inside the namespace list: a case narrows and never widens. An empty namespace
 * list leaves a case free; an empty case list is "every tool", which only an empty namespace list allows.
 */
export function narrowsNamespaceList(caseTools: readonly string[], namespaceTools: readonly string[]): boolean {
  if (namespaceTools.length === 0) return true
  if (caseTools.length === 0) return false
  return caseTools.every((tool) =>
    namespaceTools.some((allowed) =>
      allowed.endsWith('__*') ? tool.startsWith(allowed.slice(0, -1)) : tool === allowed
    )
  )
}
