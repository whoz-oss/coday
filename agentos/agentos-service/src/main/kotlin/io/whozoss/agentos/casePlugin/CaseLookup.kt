package io.whozoss.agentos.casePlugin

/**
 * What looking up another case for the current one gives: the [value], or one of two refusals that the tools word
 * differently.
 *
 * [NotFound] is the single answer for a case that does not exist, is in another namespace or that the caller may not
 * read, so that nothing tells them apart. [AudienceRefused] is the answer for a case the caller may read, but whose
 * content may not be brought into the current case because some of the people who read the current case cannot read it
 * (see [io.whozoss.agentos.caseFlow.CaseAudience]). It carries nothing about who they are.
 */
sealed interface CaseLookup<out T> {
    data class Found<T>(
        val value: T,
    ) : CaseLookup<T>

    data object NotFound : CaseLookup<Nothing>

    data object AudienceRefused : CaseLookup<Nothing>
}

/** The wording the tools give to [CaseLookup.AudienceRefused]: it names nobody. */
internal const val AUDIENCE_REFUSED_TEXT =
    "some people of this case cannot see the case you asked to read"

/** The same, for the cases a search leaves out: it names nobody and does not say which cases. */
internal const val AUDIENCE_NOT_SEARCHED_TEXT =
    "some people of this case cannot see them"
