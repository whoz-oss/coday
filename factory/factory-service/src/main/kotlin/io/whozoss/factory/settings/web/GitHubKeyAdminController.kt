package io.whozoss.factory.settings.web

import io.swagger.v3.oas.annotations.Parameter
import io.whozoss.factory.error.BadRequestException
import io.whozoss.factory.settings.GitHubKeyService
import io.whozoss.factory.web.AuthenticatedUser
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * HTTP boundary of the named GitHub keys and of their assignment to workstreams.
 *
 * Like [RunConcurrencyAdminController], any authenticated user may use it (this Factory has no admin role yet), strictly
 * scoped to the organization of the caller: a key or a workstream of another organization answers 404. No response
 * ever contains a token, only a masked hint, the verified GitHub login and the last status. Responses use the
 * canonical `{ "data": ... }` envelope.
 */
@RestController
@RequestMapping("/api/factory/admin/github-keys")
class GitHubKeyAdminController(
    private val service: GitHubKeyService,
) {
    /** Every key of the organization and every workstream with the key it uses. */
    @GetMapping(produces = [MediaType.APPLICATION_JSON_VALUE])
    fun overview(
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): Map<String, Any?> = mapOf("data" to service.overview(user.organizationId))

    /** Verifies the token live, then stores it sealed. 422 `GITHUB_TOKEN_REJECTED` when GitHub rejects it (nothing stored). */
    @PostMapping(consumes = [MediaType.APPLICATION_JSON_VALUE], produces = [MediaType.APPLICATION_JSON_VALUE])
    fun create(
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): ResponseEntity<Map<String, Any?>> {
        val created = service.create(user.organizationId, body?.get("name") as? String, body?.get("token") as? String, user.userId)
        return ResponseEntity.status(201).body(mapOf("data" to created))
    }

    /** Renames the key and/or replaces its token (the next GitHub operation of every assigned workstream uses it). */
    @PutMapping("/{keyId}", consumes = [MediaType.APPLICATION_JSON_VALUE], produces = [MediaType.APPLICATION_JSON_VALUE])
    fun update(
        @PathVariable keyId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): Map<String, Any?> =
        mapOf(
            "data" to service.update(user.organizationId, keyId, body?.get("name") as? String, body?.get("token") as? String, user.userId),
        )

    /**
     * Makes the given workstreams, plus the workstreams of the optional `namespaceIds`, exactly the workstreams of the
     * key. A namespace without workstream gets its workstream initialized (no run is created or started); a namespace
     * the caller cannot read in AgentOS is 404 `NAMESPACE_NOT_FOUND` and an unreachable AgentOS is 502, both before any
     * write. A workstream held by another key needs `transfer: true`, else 409 `GITHUB_KEY_TRANSFER_REQUIRED` and
     * nothing is written.
     */
    @PutMapping("/{keyId}/workstreams", consumes = [MediaType.APPLICATION_JSON_VALUE], produces = [MediaType.APPLICATION_JSON_VALUE])
    fun assign(
        @PathVariable keyId: String,
        @RequestBody(required = false) body: Map<String, Any?>?,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): Map<String, Any?> {
        val raw = body?.get("workstreamIds") as? List<*> ?: throw BadRequestException("workstreamIds must be an array of workstream ids")
        val workstreamIds = raw.map { it as? String ?: throw BadRequestException("workstreamIds must be an array of workstream ids") }
        val namespaceIds =
            when (val value = body["namespaceIds"]) {
                null -> emptyList()
                is List<*> -> value.map { it as? String ?: throw BadRequestException("namespaceIds must be an array of namespace ids") }
                else -> throw BadRequestException("namespaceIds must be an array of namespace ids")
            }
        val transfer =
            when (val value = body["transfer"]) {
                null -> false
                is Boolean -> value
                else -> throw BadRequestException("transfer must be a boolean")
            }
        return mapOf("data" to service.assign(user.organizationId, keyId, workstreamIds, transfer, user.userId, namespaceIds))
    }

    /** Deletes the key; its workstreams have no key until one is assigned (there is no fallback). */
    @DeleteMapping("/{keyId}", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun delete(
        @PathVariable keyId: String,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): Map<String, Any?> = mapOf("data" to service.delete(user.organizationId, keyId, user.userId))

    /** Re-verifies the stored token against GitHub now and returns the fresh status. */
    @PostMapping("/{keyId}/test", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun test(
        @PathVariable keyId: String,
        @Parameter(hidden = true) user: AuthenticatedUser,
    ): Map<String, Any?> = mapOf("data" to service.test(user.organizationId, keyId))
}
