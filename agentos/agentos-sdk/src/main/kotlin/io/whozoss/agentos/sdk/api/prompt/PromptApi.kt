package io.whozoss.agentos.sdk.api.prompt

import io.whozoss.agentos.sdk.api.common.EntityCrudApi
import io.whozoss.agentos.sdk.api.common.GetByIdsRequest
import java.util.UUID

/**
 * HTTP API contract for Prompt entities.
 *
 * Implemented by `PromptController` in agentos-service. External consumers
 * (e.g. whoz Copilot) implement this interface as a Feign client.
 *
 * **Scope dispatch on [create]** — inferred from `(body.namespaceId, body.userId)`:
 * - `(null, null)`   → platform (Super Admin only)
 * - `(ns, null)`     → namespace-scoped (MAINTAIN on namespace: Maintainer or Admin)
 * - `(null, me)`     → user-global (authenticated only)
 * - `(ns, me)`       → user × namespace (READ on namespace)
 *
 * **[search]** returns prompts declared at a single exact scope level.
 * The `(namespaceId?, userId?)` combination in the body determines the level:
 * - `(null, null)`   → platform
 * - `(ns, null)`     → namespace-shared
 * - `(null, userId)` → user-global
 * - `(ns, userId)`   → user × namespace
 * An optional [agentConfigIds] filter restricts results to prompts linked to those agents.
 * No merge, no inheritance — admin view only.
 *
 * **[resolveEffective]** returns the merged set of prompts accessible in the given namespace
 * context (platform + namespace + user layers merged by name, highest layer wins).
 * An optional [agentConfigId] filter is applied post-resolution.
 */
interface PromptApi : EntityCrudApi<PromptDto> {

    /**
     * POST /api/prompts/search — list prompts at an exact scope level.
     * Requires READ on the namespace when namespaceId is provided.
     */
    fun search(request: PromptSearchRequest): List<PromptDto>

    /**
     * POST /api/prompts/effective — effective merged prompt set for a user in a namespace.
     * Requires READ on the namespace.
     */
    fun resolveEffective(request: PromptEffectiveRequest): List<PromptDto>

    /**
     * POST /api/prompts/{id}/translations/{languageCode} — resolve a translation of [content]
     * and [title] into the requested language, using the namespace's AI model.
     *
     * - If [languageCode] matches the prompt's [PromptDto.sourceLanguage], returns the source
     *   fields as-is without an LLM call.
     * - Returns cached translations when available without an LLM call.
     * - Otherwise translates via LLM, persists the results, and returns them.
     *
     * For namespace-scoped prompts the namespace is inferred from the prompt itself.
     * For platform-scoped prompts (namespaceId IS NULL on the prompt), at least one of
     * [namespaceId] / [namespaceExternalId] must be provided in the request body.
     *
     * Returns a [PromptTranslationDto] with the resolved [title] (null when the prompt has
     * no title) and [content] (same indices as [PromptDto.content]).
     */
    fun translate(
        id: UUID,
        languageCode: String,
        request: PromptTranslateRequest,
    ): PromptTranslationDto

    /**
     * POST /api/prompts/translations/{languageCode} — batch-translate a list of prompts.
     *
     * Translates each prompt in [request.ids] into [languageCode] using the same
     * caching and LLM-fallback semantics as the single-prompt [translate] endpoint.
     * The response list preserves the order of the input [ids].
     *
     * Prompts for which the caller lacks READ permission are silently omitted from
     * the result (same `@HideOnAccessDenied` convention used elsewhere).
     *
     * For namespace-scoped prompts the namespace is inferred from each prompt itself.
     * For platform-scoped prompts at least one of [namespaceId] / [namespaceExternalId]
     * must be provided in the request body.
     */
    fun translateBatch(
        languageCode: String,
        request: PromptBatchTranslateRequest,
    ): List<PromptBatchTranslationDto>
}
