package io.whozoss.agentos.workflow

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.util.coRunCatching
import mu.KLogging

/** Why the SEARCH step stopped fetching pages, and what the loop summary says about it. */
enum class SearchStop(
    /** True when a cursor was left unused: more results may exist. */
    val hasMorePages: Boolean,
) {
    /** The search tool returned no further cursor: every result was fetched. */
    EXHAUSTED(hasMorePages = false) {
        override fun summaryLine(
            searchTool: String,
            maxItems: Int,
            maxPages: Int,
        ): String? = null
    },

    /** [LimitsConfigProperties.agentLoopMaxItems] distinct entities were collected. */
    MAX_ITEMS(hasMorePages = true) {
        override fun summaryLine(
            searchTool: String,
            maxItems: Int,
            maxPages: Int,
        ): String = "More results exist: the search stopped at the limit of $maxItems entities per run."
    },

    /** [LimitsConfigProperties.agentLoopMaxPages] pages were fetched. */
    MAX_PAGES(hasMorePages = true) {
        override fun summaryLine(
            searchTool: String,
            maxItems: Int,
            maxPages: Int,
        ): String = "More results exist: the search stopped at the limit of $maxPages page(s) per run."
    },

    /** The search tool returned a cursor already followed: it is going round in circles (does it support `next`?). */
    REPEATED_CURSOR(hasMorePages = true) {
        override fun summaryLine(
            searchTool: String,
            maxItems: Int,
            maxPages: Int,
        ): String =
            "The search stopped because '$searchTool' returned the same pagination cursor twice: " +
                "check that it supports the '${SearchResult.NEXT_PARAM}' param. Results may be incomplete."
    },

    /** The run was interrupted between two pages. */
    INTERRUPTED(hasMorePages = true) {
        override fun summaryLine(
            searchTool: String,
            maxItems: Int,
            maxPages: Int,
        ): String = "Interrupted during the search, before all pages were fetched."
    },
    ;

    /** The line of the loop summary explaining this stop; null when there is nothing to report. */
    abstract fun summaryLine(
        searchTool: String,
        maxItems: Int,
        maxPages: Int,
    ): String?
}

/**
 * What the SEARCH step accumulates page after page, then hands to ACT: the distinct items of all the pages fetched
 * (untrimmed), and what is needed to decide whether to fetch the next one.
 *
 * @param entityIds   Ids of [items], to drop an entity returned again by a later page (or twice by the same one).
 * @param duplicates  Entities dropped that way.
 * @param seenCursors Cursors already followed, to detect a tool going round in circles.
 */
internal data class SearchState(
    val items: List<SearchResultItem> = emptyList(),
    val entityIds: Set<String> = emptySet(),
    val pages: Int = 0,
    val totalCount: Long? = null,
    val duplicates: Int = 0,
    val seenCursors: Set<String> = emptySet(),
) {
    fun withPage(
        page: SearchResult,
        followedCursor: String?,
    ): SearchState {
        val fresh = page.data.distinctBy { it.entityId }.filterNot { it.entityId in entityIds }
        return copy(
            items = items + fresh,
            entityIds = entityIds + fresh.map { it.entityId },
            pages = pages + 1,
            totalCount = page.metadata?.totalCount ?: totalCount,
            duplicates = duplicates + page.data.size - fresh.size,
            seenCursors = seenCursors + listOfNotNull(followedCursor),
        )
    }
}

/** Result of [SearchStep.run]: the collected search and why it stopped, or why the run must abort. */
internal sealed interface SearchStepOutcome {
    data class Success(
        val search: SearchState,
        val stop: SearchStop,
    ) : SearchStepOutcome

    data class Failure(
        val reason: String,
    ) : SearchStepOutcome
}

/**
 * The SEARCH step of an [io.whozoss.agentos.agent.AgentLoop] run: a self-contained step that drains the pages of the
 * search tool and hands ONE complete list to the next step, which is blind to pagination.
 *
 * - The tool is found with [lookupTool]: a bare name works whatever the integration config providing it; when several
 *   tools match, the search is refused as ambiguous.
 * - The first page is requested with [AgentLoopSearch.params] as they are; each next one with a copy carrying the
 *   cursor of the previous response as the [SearchResult.NEXT_PARAM] param, the other params being preserved. The
 *   params must therefore be a JSON object, or absent.
 * - Entities are deduplicated by `entityId` as they are collected: a tool ignoring the cursor, or a dataset shifting
 *   between calls, must not make the next step act twice on the same entity.
 * - Fetching stops for one of the [SearchStop] reasons. A `next` already set in the params counts as followed.
 * - Any page failing makes the step fail: nothing has been acted on yet, so the run can abort cleanly.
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
        toolContext: ToolContext,
        shouldContinue: () -> Boolean,
    ): SearchStepOutcome {
        val toolName = search.tool
        val matches = lookupTool(context.tools, toolName)
        val searchTool = matches.singleOrNull()
        val params = search.params
        return when {
            searchTool == null ->
                SearchStepOutcome.Failure(
                    if (matches.isEmpty()) {
                        "Search tool '$toolName' is not available to agent '${context.agentName}' " +
                            "(available: ${context.tools.map { it.name }}). Check the agent integrations."
                    } else {
                        "Search tool '$toolName' is ambiguous: ${matches.map { it.name }}. Use its prefixed name."
                    },
                )
            // Checked up front: no point fetching a first page we could not follow.
            !params.isAbsent() && params !is ObjectNode ->
                SearchStepOutcome.Failure(
                    "Search params of '$toolName' must be a JSON object to follow pagination, got ${params?.nodeType}.",
                )
            else ->
                collectPages(
                    fetcher =
                        PageFetcher(toolName = toolName, context = context, shouldContinue = shouldContinue) { cursor ->
                            fetchPage(searchTool, toolName, pageParamsJson(params, cursor), toolContext, context)
                        },
                    // A cursor set in the payload is followed by the first page: seeing it again is a repeat.
                    state = SearchState(seenCursors = setOfNotNull(params.cursor())),
                    cursor = null,
                )
        }
    }

    /**
     * Fetches the page at [cursor], adds its new entities to [state], and follows the next cursor until [stopReason]
     * gives a reason to stop. Recursive, with a depth bounded by [LimitsConfigProperties.agentLoopMaxPages].
     */
    private suspend fun collectPages(
        fetcher: PageFetcher,
        state: SearchState,
        cursor: String?,
    ): SearchStepOutcome =
        when (val outcome = fetcher.fetch(cursor)) {
            is PageOutcome.Failure ->
                SearchStepOutcome.Failure(if (state.pages == 0) outcome.reason else "Page ${state.pages + 1}: ${outcome.reason}")
            is PageOutcome.Success -> {
                val updated = state.withPage(outcome.result, followedCursor = cursor)
                val next = outcome.result.metadata?.next?.takeIf { it.isNotBlank() }
                stopReason(updated, next, fetcher.shouldContinue)
                    ?.let { stop -> SearchStepOutcome.Success(updated, stop).also { logStop(fetcher, updated, stop, next) } }
                    ?: collectPages(fetcher, updated, next)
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
            state.items.size >= limitsConfig.agentLoopMaxItems -> SearchStop.MAX_ITEMS
            state.pages >= limitsConfig.agentLoopMaxPages -> SearchStop.MAX_PAGES
            next in state.seenCursors -> SearchStop.REPEATED_CURSOR
            !shouldContinue() -> SearchStop.INTERRUPTED
            else -> null
        }

    private fun logStop(
        fetcher: PageFetcher,
        state: SearchState,
        stop: SearchStop,
        next: String?,
    ) {
        if (stop == SearchStop.REPEATED_CURSOR) {
            logger.warn {
                "[SearchStep] Search tool '${fetcher.toolName}' returned the cursor '$next' twice, " +
                    "stopping after ${state.pages} page(s) (caseId=${fetcher.context.caseId})"
            }
        }
        if (state.duplicates > 0) {
            logger.warn {
                "[SearchStep] Search tool '${fetcher.toolName}' returned ${state.duplicates} duplicate entity/entities, " +
                    "ignored (caseId=${fetcher.context.caseId})"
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
                ((params as? ObjectNode)?.deepCopy() ?: objectMapper.createObjectNode()).put(SearchResult.NEXT_PARAM, cursor)
            },
        )

    /** One call of the search tool, its output parsed as a [SearchResult]. */
    private suspend fun fetchPage(
        searchTool: StandardTool<*>,
        toolName: String,
        paramsJson: String,
        toolContext: ToolContext,
        context: LoopRunContext,
    ): PageOutcome {
        logger.debug { "[SearchStep] Search params JSON: $paramsJson" }
        return coRunCatching { searchTool.executeWithJson(paramsJson, toolContext) }
            .fold(
                onSuccess = { parsePage(it, toolName, context) },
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
            !result.success -> PageOutcome.Failure("Search tool '$toolName' returned a failure: ${result.output}")
            structured == null -> {
                logger.warn { "[SearchStep] Search tool '$toolName' returned no structured output. Raw output: ${result.output}" }
                PageOutcome.Failure(
                    "Search tool '$toolName' returned no structured output. Check the tool's outputSchema(). Raw output: ${result.output}",
                )
            }
            else ->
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

    /** How the step fetches a page, and what it needs to log and to check for interruption. */
    private class PageFetcher(
        val toolName: String,
        val context: LoopRunContext,
        val shouldContinue: () -> Boolean,
        val fetch: suspend (cursor: String?) -> PageOutcome,
    )

    private sealed interface PageOutcome {
        data class Success(
            val result: SearchResult,
        ) : PageOutcome

        data class Failure(
            val reason: String,
        ) : PageOutcome
    }

    companion object : KLogging()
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
