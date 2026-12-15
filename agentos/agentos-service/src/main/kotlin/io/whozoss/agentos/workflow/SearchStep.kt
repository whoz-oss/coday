package io.whozoss.agentos.workflow

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.util.coRunCatching
import mu.KLogging

/** Why the SEARCH step stopped fetching pages, and the line the loop summary gives for it. */
enum class SearchStop(
    /** True when a cursor was left unused: more results may exist. */
    val hasMorePages: Boolean,
) {
    /** The search tool returned no further cursor: every result was fetched. */
    EXHAUSTED(hasMorePages = false) {
        override fun summaryLine(outcome: LoopRunOutcome.Completed): String? = null
    },

    /** [LimitsConfigProperties.agentLoopMaxItems] distinct entities were collected. */
    MAX_ITEMS(hasMorePages = true) {
        override fun summaryLine(outcome: LoopRunOutcome.Completed): String =
            "More results exist: the search stopped at the limit of ${outcome.maxItems} entities per run."
    },

    /** [LimitsConfigProperties.agentLoopMaxPages] pages were fetched. */
    MAX_PAGES(hasMorePages = true) {
        override fun summaryLine(outcome: LoopRunOutcome.Completed): String =
            "More results exist: the search stopped at the limit of ${outcome.maxPages} page(s) per run."
    },

    /** The search tool returned a cursor already followed: it is going round in circles (does it support `next`?). */
    REPEATED_CURSOR(hasMorePages = true) {
        override fun summaryLine(outcome: LoopRunOutcome.Completed): String =
            "The search stopped because '${outcome.searchTool}' returned the same pagination cursor twice: " +
                "check that it supports the '${SearchResult.NEXT_PARAM}' param. Results may be incomplete."
    },

    /** A page after the first failed: the pages already fetched are processed, the rest is not. */
    PAGE_FAILED(hasMorePages = true) {
        override fun summaryLine(outcome: LoopRunOutcome.Completed): String =
            "The search stopped on a failing page, only the ${outcome.pages} page(s) before it were processed: " +
                "${outcome.searchFailure}"
    },

    /** The run was interrupted between two pages. */
    INTERRUPTED(hasMorePages = true) {
        override fun summaryLine(outcome: LoopRunOutcome.Completed): String =
            "Interrupted during the search, before all pages were fetched."
    },
    ;

    /** The line of the loop summary explaining this stop; null when there is nothing to report. */
    abstract fun summaryLine(outcome: LoopRunOutcome.Completed): String?
}

/**
 * What the SEARCH step accumulates page after page: the distinct entities fetched, keyed by `entityId` in the order
 * they came, and what is needed to decide whether to fetch the next page.
 *
 * @param byId        The entities, keyed by `entityId`: an entity returned again (by a later page or the same one) is dropped.
 * @param duplicates  Entities dropped that way.
 * @param seenCursors Cursors already followed, to detect a tool going round in circles.
 */
internal data class SearchState(
    val byId: Map<String, SearchResultItem> = emptyMap(),
    val pages: Int = 0,
    val totalCount: Long? = null,
    val duplicates: Int = 0,
    val seenCursors: Set<String> = emptySet(),
) {
    /** The entities, in the order the search returned them. */
    val items: List<SearchResultItem> get() = byId.values.toList()

    fun withPage(
        page: SearchResult,
        followedCursor: String?,
    ): SearchState {
        val fresh = page.data.distinctBy { it.entityId }.filterNot { it.entityId in byId }
        return copy(
            byId = byId + fresh.associateBy { it.entityId },
            pages = pages + 1,
            totalCount = page.metadata?.totalCount ?: totalCount,
            duplicates = duplicates + page.data.size - fresh.size,
            seenCursors = seenCursors + listOfNotNull(followedCursor),
        )
    }
}

/** Result of [SearchStep.run]: the collected search and why it stopped, or why the run must abort. */
internal sealed interface SearchStepOutcome {
    /** @param failure Why a page after the first failed, when [stop] is [SearchStop.PAGE_FAILED]. */
    data class Success(
        val search: SearchState,
        val stop: SearchStop,
        val failure: String? = null,
    ) : SearchStepOutcome

    data class Failure(
        val reason: String,
    ) : SearchStepOutcome
}

/**
 * Executes one call of a loop tool, as the named step of the run (see [LoopWorkflowRunnerService]: through the
 * [LoopToolQueue]). Returns null when the run was interrupted before the call produced a result.
 */
internal typealias LoopToolCall = suspend (tool: StandardTool<*>, step: String, args: String) -> ToolExecutionResult?

/**
 * The SEARCH step of an [io.whozoss.agentos.agent.AgentLoop] run: a self-contained step that drains the pages of the
 * search tool and hands ONE complete list to the next step, which is blind to pagination.
 *
 * - Each page is one call made through [LoopToolCall], under its own step name ([pageStep]): the step does not know
 *   how tools are executed, only that a page may come back empty-handed when the run is interrupted.
 *
 * - The tool is found with [lookupTool]: a bare name works whatever the integration config providing it; when several
 *   tools match, the search is refused as ambiguous.
 * - The first page is requested with [AgentLoopSearch.params] as they are; each next one with a copy carrying the
 *   cursor of the previous response as the [SearchResult.NEXT_PARAM] param, the other params being preserved. The
 *   params must therefore be a JSON object, or absent.
 * - Entities are deduplicated by `entityId` as they are collected: a tool ignoring the cursor, or a dataset shifting
 *   between calls, must not make the next step act twice on the same entity.
 * - Fetching stops for one of the [SearchStop] reasons. A `next` already set in the params counts as followed.
 * - The first page failing makes the step fail. A later page failing stops the search with [SearchStop.PAGE_FAILED]:
 *   the pages already fetched are kept, since nothing has been acted on yet.
 *
 * **Whoz-specific coupling (V0):** [SearchResult] and the `next` param are tied to the Whoz search tools contract.
 * They should be generalised once a stable cross-tool contract exists (TODO: extract search-result contract to SDK).
 */
internal class SearchStep(
    private val objectMapper: ObjectMapper,
    private val limitsConfig: LimitsConfigProperties,
) {
    suspend fun run(
        search: AgentLoopSearch,
        context: LoopRunContext,
        callTool: LoopToolCall,
        shouldContinue: () -> Boolean,
    ): SearchStepOutcome {
        val toolName = search.tool
        val matches = lookupTool(context.tools, toolName)
        val searchTool = matches.singleOrNull()
        val params = search.params
        return when {
            searchTool == null -> {
                SearchStepOutcome.Failure(
                    if (matches.isEmpty()) {
                        "Search tool '$toolName' is not available to agent '${context.agentName}' " +
                            "(available: ${context.tools.map { it.name }}). Check the agent integrations."
                    } else {
                        "Search tool '$toolName' is ambiguous: ${matches.map { it.name }}. Use its prefixed name."
                    },
                )
            }

            // Checked up front: no point fetching a first page we could not follow.
            !params.isAbsent() && params !is ObjectNode -> {
                SearchStepOutcome.Failure(
                    "Search params of '$toolName' must be a JSON object to follow pagination, got ${params?.nodeType}.",
                )
            }

            else -> {
                val tool: StandardTool<*> = searchTool

                // Fetches the page at [cursor], adds its new entities to [state], and follows the next cursor until
                // [stopReason] gives a reason to stop. Depth bounded by [LimitsConfigProperties.agentLoopMaxPages].
                suspend fun collect(
                    state: SearchState,
                    cursor: String?,
                ): SearchStepOutcome =
                    when (
                        val page =
                            fetchPage(
                                tool,
                                toolName,
                                pageStep(state.pages),
                                pageParamsJson(params, cursor),
                                callTool,
                                context,
                            )
                    ) {
                        // Interrupted while waiting for the page: keep what was fetched, if anything.
                        PageOutcome.Interrupted -> {
                            if (state.pages == 0) {
                                SearchStepOutcome.Failure("Search tool '$toolName' was interrupted.")
                            } else {
                                SearchStepOutcome.Success(state, SearchStop.INTERRUPTED)
                            }
                        }

                        is PageOutcome.Failure -> {
                            if (state.pages == 0) {
                                SearchStepOutcome.Failure(page.reason)
                            } else {
                                SearchStepOutcome.Success(
                                    state,
                                    SearchStop.PAGE_FAILED,
                                    failure = "Page ${state.pages + 1}: ${page.reason}",
                                )
                            }
                        }

                        is PageOutcome.Success -> {
                            val updated = state.withPage(page.result, followedCursor = cursor)
                            val next =
                                page.result.metadata
                                    ?.next
                                    ?.takeIf { it.isNotBlank() }
                            stopReason(updated, next, shouldContinue)
                                ?.let { SearchStepOutcome.Success(updated, it) }
                                ?: collect(updated, next)
                        }
                    }

                // A cursor set in the payload is followed by the first page: seeing it again is a repeat.
                collect(SearchState(seenCursors = setOfNotNull(params.cursor())), cursor = null)
                    .also { if (it is SearchStepOutcome.Success) logOutcome(it, toolName, context) }
            }
        }
    }

    /** Why the search must stop after [state], given the [next] cursor; null to follow it. */
    private fun stopReason(
        state: SearchState,
        next: String?,
        shouldContinue: () -> Boolean,
    ): SearchStop? =
        when {
            next == null -> SearchStop.EXHAUSTED
            state.byId.size >= limitsConfig.agentLoopMaxItems -> SearchStop.MAX_ITEMS
            state.pages >= limitsConfig.agentLoopMaxPages -> SearchStop.MAX_PAGES
            next in state.seenCursors -> SearchStop.REPEATED_CURSOR
            !shouldContinue() -> SearchStop.INTERRUPTED
            else -> null
        }

    private fun logOutcome(
        outcome: SearchStepOutcome.Success,
        toolName: String,
        context: LoopRunContext,
    ) {
        val pages = outcome.search.pages
        when (outcome.stop) {
            SearchStop.REPEATED_CURSOR -> {
                logger.warn {
                    "[SearchStep] Search tool '$toolName' returned a cursor twice, stopping after $pages page(s) (caseId=${context.caseId})"
                }
            }

            SearchStop.PAGE_FAILED -> {
                logger.warn {
                    "[SearchStep] Search tool '$toolName' failed after $pages page(s), processing them: ${outcome.failure} " +
                        "(caseId=${context.caseId})"
                }
            }

            else -> {
                Unit
            }
        }
        if (outcome.search.duplicates > 0) {
            logger.warn {
                "[SearchStep] Search tool '$toolName' returned ${outcome.search.duplicates} duplicate entity/entities, " +
                    "ignored (caseId=${context.caseId})"
            }
        }
    }

    /** The first page is requested with the params of the payload as they are; the next ones with a copy carrying the cursor. */
    private fun pageParamsJson(
        params: JsonNode?,
        cursor: String?,
    ): String =
        objectMapper.writeValueAsString(
            if (cursor == null) {
                params
            } else {
                ((params as? ObjectNode)?.deepCopy() ?: objectMapper.createObjectNode()).put(
                    SearchResult.NEXT_PARAM,
                    cursor,
                )
            },
        )

    /**
     * The step name of the page after [fetchedPages] pages. The first page keeps the plain `search` name, the one a
     * single-page run always used, so that runs enqueued before pagination are rehydrated onto the same request.
     */
    private fun pageStep(fetchedPages: Int): String = if (fetchedPages == 0) SEARCH_STEP else "$SEARCH_STEP:${fetchedPages + 1}"

    /** One call of the search tool, its output parsed as a [SearchResult]. */
    private suspend fun fetchPage(
        searchTool: StandardTool<*>,
        toolName: String,
        step: String,
        paramsJson: String,
        callTool: LoopToolCall,
        context: LoopRunContext,
    ): PageOutcome {
        logger.info { "[SearchStep] Fetching '$toolName' ($step) for case ${context.caseId}" }
        logger.debug { "[SearchStep] Search params JSON ($step): $paramsJson" }
        return coRunCatching { callTool(searchTool, step, paramsJson) }
            .fold(
                onSuccess = { result -> result?.let { parsePage(it, toolName, context) } ?: PageOutcome.Interrupted },
                onFailure = { e ->
                    logger.error(e) { "[SearchStep] Search tool '$toolName' threw (caseId=${context.caseId})" }
                    PageOutcome.Failure("Search tool '$toolName' failed: ${e.message}")
                },
            )
    }

    private fun parsePage(
        result: ToolExecutionResult,
        toolName: String,
        context: LoopRunContext,
    ): PageOutcome {
        val structured = result.structuredOutput
        return when {
            !result.success -> {
                PageOutcome.Failure("Search tool '$toolName' returned a failure: ${result.output}")
            }

            structured == null -> {
                logger.warn { "[SearchStep] Search tool '$toolName' returned no structured output. Raw output: ${result.output}" }
                PageOutcome.Failure(
                    "Search tool '$toolName' returned no structured output. Check the tool's outputSchema(). Raw output: ${result.output}",
                )
            }

            else -> {
                runCatching { objectMapper.treeToValue(structured, SearchResult::class.java) }
                    .fold(
                        onSuccess = { PageOutcome.Success(it) },
                        onFailure = { e ->
                            logger.error(e) { "[SearchStep] Unparseable SearchResult from '$toolName' (caseId=${context.caseId})" }
                            PageOutcome.Failure("Search tool '$toolName' output does not match the expected format: ${e.message}")
                        },
                    )
            }
        }
    }

    private sealed interface PageOutcome {
        /** The run stopped before the page came back. */
        data object Interrupted : PageOutcome

        data class Success(
            val result: SearchResult,
        ) : PageOutcome

        data class Failure(
            val reason: String,
        ) : PageOutcome
    }

    companion object : KLogging() {
        private const val SEARCH_STEP = "search"
    }
}

/** Params left out of the payload: the first page is then requested without any. */
private fun JsonNode?.isAbsent(): Boolean = this == null || isNull || isMissingNode

/** The cursor the payload params already carry, if any. */
private fun JsonNode?.cursor(): String? =
    this
        ?.get(SearchResult.NEXT_PARAM)
        ?.takeIf { it.isTextual }
        ?.asText()
        ?.takeIf { it.isNotBlank() }
