/**
 * The stable reference to a case shared by users and agents: `agentos://case/<uuid>`.
 *
 * The user interface reads the strict form only (a bare UUID or an app link in a message stays text); the agent tools
 * read more forms (see `CaseReference.kt` on the backend, which shares its table of examples with the spec of this file).
 */
export const CASE_REFERENCE_PREFIX = 'agentos://case/'

const UUID_PATTERN = '[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}'
const STRICT_REFERENCE = new RegExp(`^agentos://case/(${UUID_PATTERN})$`, 'i')

/** Source of the pattern that finds a reference inside a text, for the markdown tokenizer. */
export const CASE_REFERENCE_SOURCE = `agentos://case/${UUID_PATTERN}`

/** The reference to a case: `agentos://case/<id>`. */
export function caseReference(caseId: string): string {
  return `${CASE_REFERENCE_PREFIX}${caseId}`
}

/**
 * The id (lower case) that [text] designates when it is exactly a case reference, once trimmed; null otherwise. The
 * scheme is case-insensitive, nothing may follow the UUID.
 */
export function parseCaseReference(text: string | null | undefined): string | null {
  const match = STRICT_REFERENCE.exec((text ?? '').trim())
  return match ? match[1].toLowerCase() : null
}

/**
 * The app link that opens a case: the one place that knows the route.
 *
 * The AgentOS UI routes are mounted at the root (`apps/client/src/app/app.routes.ts`), so this is `/home`, not
 * `/agentos/home`, which only works through the temporary `legacyAgentosPrefixMatcher` shim. The namespace is not
 * part of the link: the shell resolves it from the case.
 */
export function caseLink(caseId: string): string {
  return `/home?case=${encodeURIComponent(caseId)}`
}
