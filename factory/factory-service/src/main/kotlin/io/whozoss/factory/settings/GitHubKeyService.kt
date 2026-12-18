package io.whozoss.factory.settings

import io.whozoss.factory.ci.GitHubChecksClient
import io.whozoss.factory.ci.GitHubTokenVerification
import io.whozoss.factory.error.BadRequestException
import io.whozoss.factory.persistence.Neo4jTransientRetry
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.web.FactoryHttpException
import io.whozoss.factory.workstream.WorkstreamService
import io.whozoss.factory.workstream.domain.WorkstreamNamespace
import mu.KotlinLogging
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import java.time.Instant
import java.util.UUID

/** A GitHub key as the Admin page shows it: a masked hint and the last verification, never the token. */
data class GitHubKeyDto(
    val keyId: String,
    val name: String,
    val configured: Boolean,
    val maskedToken: String,
    val status: String,
    val login: String?,
    val message: String?,
    val checkedAt: String?,
    val workstreamIds: List<String>,
    val createdAt: String,
    val updatedAt: String,
    val updatedBy: String?,
)

/** A workstream of the organization with the key it uses; [githubKeyId] null means its PR checks are refused. */
data class GitHubKeyWorkstreamDto(
    val workstreamId: String,
    val name: String,
    val namespaceId: String?,
    val status: String,
    val githubKeyId: String?,
)

data class GitHubKeysOverviewDto(
    val keys: List<GitHubKeyDto>,
    val workstreams: List<GitHubKeyWorkstreamDto>,
)

data class GitHubKeyAssignmentResultDto(
    val key: GitHubKeyDto,
    val workstreams: List<GitHubKeyWorkstreamDto>,
    val unassignedWorkstreamIds: List<String>,
    val transferredWorkstreamIds: List<String>,
)

data class GitHubKeyDeletionDto(
    val deletedKeyId: String,
    val unassignedWorkstreamIds: List<String>,
)

/**
 * Administration of the named GitHub keys and of their assignment to workstreams.
 *
 * An assignment may also target namespaces that have no workstream yet (before their first run): each namespace is
 * authorized against AgentOS as the caller, then its workstream is initialized idempotently with the very same call the
 * first run makes ([WorkstreamService.findOrInitializeForNamespace]). That never creates or starts a run, and reads
 * ([overview]) never initialize anything nor call AgentOS.
 *
 * Every method is scoped to the caller's organization: a key or a workstream of another organization answers 404, as
 * if it did not exist. A workstream has at most one key (see [GitHubKeyStore]); moving a workstream from a key to
 * another is an explicit transfer. Changing the key of a workstream never touches a workflow, and replacing a token
 * is seen by the next GitHub operation of every workstream using the key (the resolver reads at every poll).
 *
 * Tokens are verified live before they are stored: a token GitHub rejects is never stored (422), an unreachable
 * GitHub does not block the save (offline installs) and is reported in the key status. The token is never logged
 * and never returned.
 */
@Service
class GitHubKeyService(
    private val store: GitHubKeyStore,
    private val client: GitHubChecksClient,
    private val workstreams: WorkstreamService,
    transactionManager: PlatformTransactionManager,
    private val agentOs: AgentOsProxyClient,
) {
    private val logger = KotlinLogging.logger {}
    private val transactions = Neo4jTransientRetry(transactionManager)

    fun overview(organizationId: String): GitHubKeysOverviewDto =
        snapshot(organizationId).let { GitHubKeysOverviewDto(it.keys, it.workstreams) }

    fun create(
        organizationId: String,
        name: String?,
        rawToken: String?,
        actorId: String,
    ): GitHubKeyDto {
        val cleanName = validName(name)
        val token = validToken(rawToken)
        if (store.nameTaken(organizationId, GitHubKeyStore.nameKey(cleanName), null)) throw GitHubKeyStore.nameConflict(cleanName)
        val status = verifyOrReject(token)
        val stored = store.insert(organizationId, UUID.randomUUID().toString(), cleanName, token, status, actorId, Instant.now().toString())
        // No actor in the log lines of this class: the actor id is the user's email (personal data). Who did what is
        // persisted with the key and its assignments (createdBy / updatedBy / assignedBy).
        logger.info { "GitHub key '${stored.name}' (${stored.keyId}) created (${status.status})" }
        return dto(stored, emptyList())
    }

    fun update(
        organizationId: String,
        keyId: String,
        name: String?,
        rawToken: String?,
        actorId: String,
    ): GitHubKeyDto {
        if (name == null && rawToken == null) throw BadRequestException("name or token is required")
        val current = requireKey(organizationId, keyId)
        val cleanName = name?.let(::validName) ?: current.name
        val token = rawToken?.let(::validToken)
        if (store.nameTaken(organizationId, GitHubKeyStore.nameKey(cleanName), keyId)) throw GitHubKeyStore.nameConflict(cleanName)
        // A rejected new token leaves the previous one in place: verification comes before any write.
        val status = token?.let(::verifyOrReject)
        val stored =
            store.update(organizationId, keyId, cleanName, token, status, actorId, Instant.now().toString())
                ?: throw keyNotFound(keyId)
        logger.info { "GitHub key '${stored.name}' ($keyId) updated (token replaced: ${token != null})" }
        return dto(stored, assignedWorkstreams(organizationId, keyId))
    }

    /** Re-verifies the stored token live and stores the fresh status. */
    fun test(
        organizationId: String,
        keyId: String,
    ): GitHubKeyDto {
        requireKey(organizationId, keyId)
        val token = store.readToken(organizationId, keyId)
        val status =
            if (token == null) {
                GitHubKeyStatus(
                    "invalid",
                    null,
                    "The stored token cannot be decrypted (server encryption key changed?). Replace it.",
                    Instant.now().toString(),
                )
            } else {
                statusOf(verify(token))
            }
        val stored = store.recordStatus(organizationId, keyId, status) ?: throw keyNotFound(keyId)
        return dto(stored, assignedWorkstreams(organizationId, keyId))
    }

    /**
     * Makes [workstreamIds] exactly the workstreams of the key, in one transaction.
     *
     * A requested workstream currently held by ANOTHER key is a transfer: without [transfer] the whole call is refused
     * (409 `GITHUB_KEY_TRANSFER_REQUIRED`, nothing written). Workstreams of the key that are not requested lose it and
     * stay without key: there is no fallback.
     *
     * [namespaceIds] designates destinations by AgentOS namespace; the effective target set is [workstreamIds] plus the
     * workstream of each namespace, initialized when it has none. Everything is checked before anything is written: an
     * invalid id is a 400, a namespace the caller cannot read in AgentOS (unknown or unauthorized, indistinguishable on
     * purpose) is a 404 `NAMESPACE_NOT_FOUND`, an unreachable AgentOS is a 502.
     */
    fun assign(
        organizationId: String,
        keyId: String,
        workstreamIds: List<String>,
        transfer: Boolean,
        actorId: String,
        namespaceIds: List<String> = emptyList(),
    ): GitHubKeyAssignmentResultDto {
        requireKey(organizationId, keyId)
        val requestedWorkstreams =
            workstreamIds
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
        val known = workstreams.listByOrganization(organizationId).map { it["workstreamId"] as String }.toSet()
        val unknown = requestedWorkstreams.filterNot { it in known }
        if (unknown.isNotEmpty()) {
            throw FactoryHttpException(
                404,
                "WORKSTREAM_NOT_FOUND",
                "Unknown workstream(s): ${unknown.joinToString()}",
                mapOf("workstreamIds" to unknown),
            )
        }
        val namespaces = authorizedNamespaces(namespaceIds, actorId)
        // Idempotent and race-safe (same call as the first run), kept outside the transaction below because it resolves
        // its own constraint race and must not run in a transaction that could be poisoned.
        val resolved = namespaces.map { workstreams.findOrInitializeForNamespace(organizationId, it).workstreamId }
        // Sorted so that concurrent calls take their locks in the same order.
        val requested = (requestedWorkstreams + resolved).distinct().sorted()
        val (transferred, unassigned) =
            transactions.inTransaction {
                if (!store.lockKey(organizationId, keyId)) throw keyNotFound(keyId)
                val now = Instant.now().toString()
                val moved = mutableListOf<String>()
                val conflicts = mutableListOf<Map<String, Any?>>()
                for (workstreamId in requested) {
                    val holder = store.claim(organizationId, workstreamId, keyId, actorId, now)
                    if (holder == keyId) continue
                    if (transfer) {
                        store.reassign(organizationId, workstreamId, keyId, actorId, now)
                        moved += workstreamId
                    } else {
                        val view = workstreamView(organizationId, workstreamId)
                        conflicts +=
                            mapOf(
                                "workstreamId" to workstreamId,
                                "workstreamName" to view?.get("name") as? String,
                                "namespaceId" to view?.get("namespaceId") as? String,
                                "currentKeyId" to holder,
                                "currentKeyName" to store.findKey(organizationId, holder)?.name,
                            )
                    }
                }
                if (conflicts.isNotEmpty()) {
                    // Thrown inside the transaction: everything claimed above is rolled back.
                    throw FactoryHttpException(
                        409,
                        "GITHUB_KEY_TRANSFER_REQUIRED",
                        "${conflicts.size} workstream(s) already use another GitHub key; confirm the transfer to move them.",
                        mapOf("conflicts" to conflicts),
                    )
                }
                moved.toList() to store.releaseExcept(organizationId, keyId, requested).sorted()
            }
        logger.info {
            "GitHub key $keyId assigned to ${requested.size} workstream(s) " +
                "(${namespaces.size} namespace(s) resolved, transferred ${transferred.size}, unassigned ${unassigned.size})"
        }
        val current = snapshot(organizationId)
        return GitHubKeyAssignmentResultDto(
            key = current.keys.first { it.keyId == keyId },
            workstreams = current.workstreams,
            unassignedWorkstreamIds = unassigned,
            transferredWorkstreamIds = transferred,
        )
    }

    /** Deletes the key and its assignments: the workstreams that used it have no key until one is assigned. */
    fun delete(
        organizationId: String,
        keyId: String,
        actorId: String,
    ): GitHubKeyDeletionDto {
        val unassigned =
            transactions.inTransaction {
                if (!store.lockKey(organizationId, keyId)) throw keyNotFound(keyId)
                store.deleteKey(organizationId, keyId).sorted()
            }
        logger.info { "GitHub key $keyId deleted (${unassigned.size} workstream(s) left without key)" }
        return GitHubKeyDeletionDto(keyId, unassigned)
    }

    private class Snapshot(
        val keys: List<GitHubKeyDto>,
        val workstreams: List<GitHubKeyWorkstreamDto>,
    )

    private fun snapshot(organizationId: String): Snapshot {
        val views = workstreams.listByOrganization(organizationId)
        val existing = views.map { it["workstreamId"] as String }.toSet()
        // An assignment whose workstream no longer exists is ignored.
        val assignments = store.assignments(organizationId).filterKeys { it in existing }
        val keys =
            store.listKeys(organizationId).map { key ->
                dto(key, assignments.filterValues { it == key.keyId }.keys.sorted())
            }
        val rows =
            views
                .map { view ->
                    val id = view["workstreamId"] as String
                    GitHubKeyWorkstreamDto(
                        workstreamId = id,
                        name = view["name"] as? String ?: id,
                        namespaceId = view["namespaceId"] as? String,
                        status = view["status"] as? String ?: "active",
                        githubKeyId = assignments[id],
                    )
                }.sortedBy { it.name.lowercase() }
        return Snapshot(keys, rows)
    }

    private fun assignedWorkstreams(
        organizationId: String,
        keyId: String,
    ): List<String> {
        val existing = workstreams.listByOrganization(organizationId).map { it["workstreamId"] as String }.toSet()
        return store
            .assignments(organizationId)
            .filter { (workstreamId, key) -> key == keyId && workstreamId in existing }
            .keys
            .sorted()
    }

    private fun workstreamView(
        organizationId: String,
        workstreamId: String,
    ): Map<String, Any?>? = workstreams.listByOrganization(organizationId).firstOrNull { it["workstreamId"] == workstreamId }

    /**
     * Normalizes [namespaceIds] (400 when one is not a namespace UUID) and checks that the caller can read each in
     * AgentOS (404 otherwise). An unreachable AgentOS propagates its own 502.
     */
    private fun authorizedNamespaces(
        namespaceIds: List<String>,
        actorId: String,
    ): List<String> {
        val normalized =
            namespaceIds
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map(::requireNamespaceUuid)
                .distinct()
                .sorted()
        val refused = normalized.filter { agentOs.fetchNamespace(it, actorId) == null }
        if (refused.isNotEmpty()) {
            throw FactoryHttpException(
                404,
                "NAMESPACE_NOT_FOUND",
                "Unknown or inaccessible namespace(s): ${refused.joinToString()}",
                mapOf("namespaceIds" to refused),
            )
        }
        return normalized
    }

    private fun requireNamespaceUuid(raw: String): String =
        try {
            WorkstreamNamespace.require(raw)
        } catch (invalid: BadRequestException) {
            throw FactoryHttpException(
                400,
                "INVALID_WORKSTREAM_NAMESPACE",
                "'$raw' is not a namespace UUID",
                mapOf("namespaceIds" to listOf(raw)),
                invalid,
            )
        }

    private fun requireKey(
        organizationId: String,
        keyId: String,
    ): StoredGitHubKey = store.findKey(organizationId, keyId) ?: throw keyNotFound(keyId)

    private fun keyNotFound(keyId: String) = FactoryHttpException(404, "GITHUB_KEY_NOT_FOUND", "GitHub key '$keyId' does not exist.")

    private fun dto(
        key: StoredGitHubKey,
        workstreamIds: List<String>,
    ) = GitHubKeyDto(
        keyId = key.keyId,
        name = key.name,
        configured = true,
        maskedToken = key.maskedToken,
        status = key.status.status,
        login = key.status.login,
        message = key.status.message,
        checkedAt = key.status.checkedAt,
        workstreamIds = workstreamIds,
        createdAt = key.createdAt,
        updatedAt = key.updatedAt,
        updatedBy = key.updatedBy,
    )

    private fun validName(name: String?): String {
        val clean = name?.trim().orEmpty()
        if (clean.isEmpty() || clean.length > MAX_NAME_LENGTH || clean.any { it.isISOControl() }) {
            throw FactoryHttpException(
                400,
                "INVALID_GITHUB_KEY_NAME",
                "name must be 1 to $MAX_NAME_LENGTH characters without control characters",
            )
        }
        return clean
    }

    private fun validToken(rawToken: String?): String {
        val token = rawToken?.trim().orEmpty()
        if (token.isEmpty() || token.length > MAX_TOKEN_LENGTH || token.any { it.isWhitespace() || it.isISOControl() }) {
            throw InvalidGitHubTokenException()
        }
        return token
    }

    /** Verifies [token] live. A token GitHub rejects is refused (422) and never stored. */
    private fun verifyOrReject(token: String): GitHubKeyStatus {
        val result = verify(token)
        if (result is GitHubTokenVerification.Invalid) {
            throw FactoryHttpException(422, "GITHUB_TOKEN_REJECTED", result.message)
        }
        return statusOf(result)
    }

    private fun verify(token: String): GitHubTokenVerification =
        runCatching { client.verifyToken(token) }
            .getOrElse { GitHubTokenVerification.Unreachable("Could not reach GitHub (${it.javaClass.simpleName}).") }

    private fun statusOf(result: GitHubTokenVerification): GitHubKeyStatus {
        val checkedAt = Instant.now().toString()
        return when (result) {
            is GitHubTokenVerification.Connected -> GitHubKeyStatus("connected", result.login, null, checkedAt)
            is GitHubTokenVerification.Invalid -> GitHubKeyStatus("invalid", null, result.message, checkedAt)
            is GitHubTokenVerification.Unreachable -> GitHubKeyStatus("unreachable", null, result.message, checkedAt)
        }
    }

    companion object {
        const val MAX_TOKEN_LENGTH = 512
        const val MAX_NAME_LENGTH = 100
    }
}
