package io.whozoss.agentos.casePlugin

/**
 * Where the case a starter tool creates lands, within the namespace of the calling case.
 * [CaseStarterService] resolves it and owns the rules (existence, read and contribute rights).
 */
sealed interface CaseDestination {
    /** The default: the project of the calling case, or the namespace level when the calling case has none. */
    data object SameAsCaller : CaseDestination

    /** Outside any project, at the namespace level. */
    data object NamespaceLevel : CaseDestination

    /** A project of the namespace, designated by its id or its name; [reference] is trimmed and not blank. */
    data class Project(
        val reference: String,
    ) : CaseDestination
}
