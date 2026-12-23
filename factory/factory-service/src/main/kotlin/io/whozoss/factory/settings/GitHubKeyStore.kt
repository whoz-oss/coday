package io.whozoss.factory.settings

import io.whozoss.factory.ci.GitHubChecksProperties
import io.whozoss.factory.ci.GitHubCredential
import io.whozoss.factory.ci.GitHubCredentialResolution
import io.whozoss.factory.ci.GitHubCredentialResolver
import io.whozoss.factory.web.FactoryHttpException
import org.springframework.data.neo4j.core.Neo4jClient
import org.springframework.stereotype.Repository

/**
 * A GitHub key as the Admin page shows it. It never carries the token, sealed or not: the token only leaves the
 * store through [GitHubKeyStore.readToken] and the [GitHubCredentialResolver].
 */
data class StoredGitHubKey(
    val organizationId: String,
    val keyId: String,
    val name: String,
    val maskedToken: String,
    val status: GitHubKeyStatus,
    val createdAt: String,
    val createdBy: String,
    val updatedAt: String,
    val updatedBy: String?,
)

/** Result of the last live verification of a key: `connected`, `invalid` or `unreachable`, with its context. */
data class GitHubKeyStatus(
    val status: String,
    val login: String?,
    val message: String?,
    val checkedAt: String?,
)

/**
 * Neo4j persistence of the named GitHub keys and of their assignment to workstreams, and the one implementation of
 * [GitHubCredentialResolver] (Run -> Workstream -> Key).
 *
 * - `(:GitHubKey {id: "<org>|<keyId>"})` holds the token sealed by [SecretCipher] (never returned by a read).
 * - `(:GitHubKeyAssignment {id: "<org>|<workstreamId>"})` is ONE node per workstream: its unique `id` makes two
 *   active keys for one workstream impossible, even under concurrent writes. Changing the key of a workstream
 *   is an update of `keyId` on that node.
 *
 * Everything is scoped by the organization in the node id, so a key or a workstream of another organization is
 * unreachable by construction. Optional values are stored as empty strings (a null Cypher parameter would erase
 * the property) and read back as null.
 *
 * The methods that must be atomic together ([lockKey], [claim], [reassign], [releaseExcept], [deleteKey]) do not
 * open a transaction themselves: [GitHubKeyService] runs them inside one.
 */
@Repository
class GitHubKeyStore(
    private val neo4jClient: Neo4jClient,
    private val cipher: SecretCipher,
) : GitHubCredentialResolver {
    /** Reads the current state at every call: no cache, so a replaced or deleted key takes effect immediately. */
    override fun resolve(
        organizationId: String,
        workstreamId: String,
    ): GitHubCredentialResolution {
        val row =
            neo4jClient
                .query(
                    "MATCH (a:GitHubKeyAssignment {id: \$id}) " +
                        "MATCH (k:GitHubKey {id: a.organizationId + '|' + a.keyId}) " +
                        "RETURN k.keyId AS keyId, k.name AS name, k.token AS token",
                ).bind(assignmentId(organizationId, workstreamId))
                .to("id")
                .fetch()
                .one()
                .orElse(null)
                ?: return GitHubCredentialResolution.Missing(workstreamId)
        val keyId = row["keyId"] as String
        val name = row["name"] as String
        val token =
            (row["token"] as? String)?.let(cipher::decrypt)?.takeIf { it.isNotBlank() }
                ?: return GitHubCredentialResolution.Unreadable(keyId, name)
        return GitHubCredentialResolution.Resolved(GitHubCredential(keyId, name, token))
    }

    fun listKeys(organizationId: String): List<StoredGitHubKey> =
        neo4jClient
            .query("MATCH (k:GitHubKey {organizationId: \$org}) RETURN $KEY_COLUMNS ORDER BY k.nameKey")
            .bind(organizationId)
            .to("org")
            .fetch()
            .all()
            .map(::toKey)

    fun findKey(
        organizationId: String,
        keyId: String,
    ): StoredGitHubKey? =
        neo4jClient
            .query("MATCH (k:GitHubKey {id: \$id}) RETURN $KEY_COLUMNS")
            .bind(keyNodeId(organizationId, keyId))
            .to("id")
            .fetch()
            .one()
            .orElse(null)
            ?.let(::toKey)

    /** The decrypted token of a key, or null when the key does not exist or its token cannot be opened. */
    fun readToken(
        organizationId: String,
        keyId: String,
    ): String? {
        val stored =
            neo4jClient
                .query("MATCH (k:GitHubKey {id: \$id}) RETURN k.token AS token")
                .bind(keyNodeId(organizationId, keyId))
                .to("id")
                .fetch()
                .one()
                .orElse(null)
                ?.get("token") as? String
        return stored?.let(cipher::decrypt)?.takeIf { it.isNotBlank() }
    }

    /** True when [nameKey] (the normalized name) is used by a key of the organization other than [exceptKeyId]. */
    fun nameTaken(
        organizationId: String,
        nameKey: String,
        exceptKeyId: String?,
    ): Boolean =
        neo4jClient
            .query(
                "MATCH (k:GitHubKey {organizationId: \$org, nameKey: \$nameKey}) WHERE k.keyId <> \$except RETURN count(k) AS n",
            ).bindAll(mapOf("org" to organizationId, "nameKey" to nameKey, "except" to (exceptKeyId ?: "")))
            .fetch()
            .one()
            .map { (it["n"] as Number).toLong() > 0 }
            .orElse(false)

    fun insert(
        organizationId: String,
        keyId: String,
        name: String,
        rawToken: String,
        status: GitHubKeyStatus,
        actorId: String,
        now: String,
    ): StoredGitHubKey {
        try {
            neo4jClient
                .query(
                    "CREATE (k:GitHubKey {id: \$id, organizationId: \$org, keyId: \$keyId, name: \$name, nameKey: \$nameKey, " +
                        "token: \$token, maskedToken: \$masked, status: \$status, login: \$login, message: \$message, " +
                        "checkedAt: \$checkedAt, createdAt: \$now, createdBy: \$actor, updatedAt: \$now, updatedBy: \$actor}) " +
                        "RETURN k.keyId AS keyId",
                ).bindAll(
                    mapOf(
                        "id" to keyNodeId(organizationId, keyId),
                        "org" to organizationId,
                        "keyId" to keyId,
                        "name" to name,
                        "nameKey" to nameKey(name),
                        "token" to cipher.encrypt(rawToken),
                        "masked" to GitHubChecksProperties.maskedHint(rawToken),
                        "now" to now,
                        "actor" to actorId,
                    ) + statusParameters(status),
                ).fetch()
                .one()
                .orElseThrow()
        } catch (failure: RuntimeException) {
            throw translateNameConstraint(failure, name)
        }
        return findKey(organizationId, keyId)!!
    }

    /**
     * Creates the key when its id is unknown and leaves an existing one untouched (idempotent: used by the migration
     * of the legacy token, whose key id is deterministic).
     */
    fun ensureKey(
        organizationId: String,
        keyId: String,
        name: String,
        rawToken: String,
        status: GitHubKeyStatus,
        actorId: String,
        now: String,
    ) {
        neo4jClient
            .query(
                "MERGE (k:GitHubKey {id: \$id}) " +
                    "ON CREATE SET k.organizationId = \$org, k.keyId = \$keyId, k.name = \$name, k.nameKey = \$nameKey, " +
                    "k.token = \$token, k.maskedToken = \$masked, k.status = \$status, k.login = \$login, k.message = \$message, " +
                    "k.checkedAt = \$checkedAt, k.createdAt = \$now, k.createdBy = \$actor, k.updatedAt = \$now, k.updatedBy = \$actor " +
                    "RETURN k.keyId AS keyId",
            ).bindAll(
                mapOf(
                    "id" to keyNodeId(organizationId, keyId),
                    "org" to organizationId,
                    "keyId" to keyId,
                    "name" to name,
                    "nameKey" to nameKey(name),
                    "token" to cipher.encrypt(rawToken),
                    "masked" to GitHubChecksProperties.maskedHint(rawToken),
                    "now" to now,
                    "actor" to actorId,
                ) + statusParameters(status),
            ).fetch()
            .one()
            .orElseThrow()
    }

    /**
     * Renames a key and/or replaces its token. A null [rawToken] keeps the stored token and its status; a given one
     * replaces the token together with [status] (its fresh verification). Returns null when the key vanished.
     */
    fun update(
        organizationId: String,
        keyId: String,
        name: String,
        rawToken: String?,
        status: GitHubKeyStatus?,
        actorId: String,
        now: String,
    ): StoredGitHubKey? {
        val replace = rawToken != null && status != null
        val params =
            mutableMapOf<String, Any?>(
                "id" to keyNodeId(organizationId, keyId),
                "name" to name,
                "nameKey" to nameKey(name),
                "replace" to replace,
                "token" to (rawToken?.let(cipher::encrypt) ?: ""),
                "masked" to (rawToken?.let(GitHubChecksProperties::maskedHint) ?: ""),
                "now" to now,
                "actor" to actorId,
            )
        params += statusParameters(status ?: GitHubKeyStatus("", null, null, null))
        val updated =
            try {
                neo4jClient
                    .query(
                        "MATCH (k:GitHubKey {id: \$id}) " +
                            "SET k.name = \$name, k.nameKey = \$nameKey, k.updatedAt = \$now, k.updatedBy = \$actor, " +
                            "k.token = CASE WHEN \$replace THEN \$token ELSE k.token END, " +
                            "k.maskedToken = CASE WHEN \$replace THEN \$masked ELSE k.maskedToken END, " +
                            "k.status = CASE WHEN \$replace THEN \$status ELSE k.status END, " +
                            "k.login = CASE WHEN \$replace THEN \$login ELSE k.login END, " +
                            "k.message = CASE WHEN \$replace THEN \$message ELSE k.message END, " +
                            "k.checkedAt = CASE WHEN \$replace THEN \$checkedAt ELSE k.checkedAt END " +
                            "RETURN k.keyId AS keyId",
                    ).bindAll(params)
                    .fetch()
                    .one()
                    .isPresent
            } catch (failure: RuntimeException) {
                throw translateNameConstraint(failure, name)
            }
        return if (updated) findKey(organizationId, keyId) else null
    }

    /** Stores the result of a live verification. Returns null when the key vanished. */
    fun recordStatus(
        organizationId: String,
        keyId: String,
        status: GitHubKeyStatus,
    ): StoredGitHubKey? {
        val updated =
            neo4jClient
                .query(
                    "MATCH (k:GitHubKey {id: \$id}) " +
                        "SET k.status = \$status, k.login = \$login, k.message = \$message, k.checkedAt = \$checkedAt " +
                        "RETURN k.keyId AS keyId",
                ).bindAll(mapOf("id" to keyNodeId(organizationId, keyId)) + statusParameters(status))
                .fetch()
                .one()
                .isPresent
        return if (updated) findKey(organizationId, keyId) else null
    }

    /** The key id assigned to each workstream of the organization. */
    fun assignments(organizationId: String): Map<String, String> =
        neo4jClient
            .query(
                "MATCH (a:GitHubKeyAssignment {organizationId: \$org}) RETURN a.workstreamId AS workstreamId, a.keyId AS keyId",
            ).bind(organizationId)
            .to("org")
            .fetch()
            .all()
            .associate { (it["workstreamId"] as String) to (it["keyId"] as String) }

    /**
     * Takes the write lock of the key node for the current transaction and tells whether the key exists. Assigning
     * and deleting a key both start with it, so an assignment can never land on a key that is being deleted.
     */
    fun lockKey(
        organizationId: String,
        keyId: String,
    ): Boolean =
        neo4jClient
            .query("MATCH (k:GitHubKey {id: \$id}) SET k.id = k.id RETURN k.keyId AS keyId")
            .bind(keyNodeId(organizationId, keyId))
            .to("id")
            .fetch()
            .one()
            .isPresent

    /**
     * Creates the assignment of [workstreamId] to [keyId] when the workstream has none, and returns the key the
     * workstream is assigned to once its node is locked: [keyId] itself (created or already assigned) or the other
     * key currently holding the workstream, which is left untouched (see [reassign]).
     */
    fun claim(
        organizationId: String,
        workstreamId: String,
        keyId: String,
        actorId: String,
        now: String,
    ): String =
        neo4jClient
            .query(
                "MERGE (a:GitHubKeyAssignment {id: \$id}) " +
                    "ON CREATE SET a.organizationId = \$org, a.workstreamId = \$ws, a.keyId = \$keyId, " +
                    "a.assignedAt = \$now, a.assignedBy = \$actor " +
                    "ON MATCH SET a.organizationId = a.organizationId " +
                    "RETURN a.keyId AS keyId",
            ).bindAll(
                mapOf(
                    "id" to assignmentId(organizationId, workstreamId),
                    "org" to organizationId,
                    "ws" to workstreamId,
                    "keyId" to keyId,
                    "now" to now,
                    "actor" to actorId,
                ),
            ).fetch()
            .one()
            .orElseThrow()["keyId"] as String

    /**
     * Assigns [keyId] to every active or paused workstream of the organization that has no assignment yet. An existing
     * assignment is never overwritten (`ON CREATE` only).
     */
    fun assignUnassignedWorkstreams(
        organizationId: String,
        keyId: String,
        actorId: String,
        now: String,
    ) {
        neo4jClient
            .query(
                "MATCH (w:Workstream {organizationId: \$org}) WHERE w.status IN ['active', 'paused'] " +
                    "MERGE (a:GitHubKeyAssignment {id: \$org + '|' + w.workstreamId}) " +
                    "ON CREATE SET a.organizationId = \$org, a.workstreamId = w.workstreamId, a.keyId = \$keyId, " +
                    "a.assignedAt = \$now, a.assignedBy = \$actor",
            ).bindAll(mapOf("org" to organizationId, "keyId" to keyId, "now" to now, "actor" to actorId))
            .run()
    }

    /** Moves an existing assignment to [keyId] (an explicit transfer). */
    fun reassign(
        organizationId: String,
        workstreamId: String,
        keyId: String,
        actorId: String,
        now: String,
    ) {
        neo4jClient
            .query(
                "MATCH (a:GitHubKeyAssignment {id: \$id}) " +
                    "SET a.keyId = \$keyId, a.assignedAt = \$now, a.assignedBy = \$actor RETURN a.keyId AS keyId",
            ).bindAll(
                mapOf("id" to assignmentId(organizationId, workstreamId), "keyId" to keyId, "now" to now, "actor" to actorId),
            ).fetch()
            .one()
            .orElseThrow()
    }

    /**
     * Removes the assignments of [keyId] whose workstream is not in [keep]; returns the workstreams left without key.
     * The assignment is locked before its key is checked again, so a workstream transferred to another key by a
     * concurrent request is never released by mistake.
     */
    fun releaseExcept(
        organizationId: String,
        keyId: String,
        keep: Collection<String>,
    ): List<String> =
        neo4jClient
            .query(
                "MATCH (a:GitHubKeyAssignment {organizationId: \$org, keyId: \$keyId}) WHERE NOT a.workstreamId IN \$keep " +
                    "SET a.organizationId = a.organizationId " +
                    "WITH a WHERE a.keyId = \$keyId " +
                    "WITH a, a.workstreamId AS workstreamId DELETE a RETURN workstreamId",
            ).bindAll(mapOf("org" to organizationId, "keyId" to keyId, "keep" to keep.toList()))
            .fetch()
            .all()
            .map { it["workstreamId"] as String }

    /** Deletes the key and all its assignments; returns the workstreams left without key. */
    fun deleteKey(
        organizationId: String,
        keyId: String,
    ): List<String> {
        val released = releaseExcept(organizationId, keyId, emptyList())
        neo4jClient
            .query("MATCH (k:GitHubKey {id: \$id}) DELETE k")
            .bind(keyNodeId(organizationId, keyId))
            .to("id")
            .run()
        return released
    }

    private fun statusParameters(status: GitHubKeyStatus): Map<String, Any?> =
        mapOf(
            "status" to status.status,
            "login" to (status.login ?: ""),
            "message" to (status.message ?: ""),
            "checkedAt" to (status.checkedAt ?: ""),
        )

    private fun toKey(row: Map<String, Any?>) =
        StoredGitHubKey(
            organizationId = row["organizationId"] as String,
            keyId = row["keyId"] as String,
            name = row["name"] as String,
            maskedToken = row["maskedToken"] as? String ?: "****",
            status =
                GitHubKeyStatus(
                    status = row["status"] as? String ?: "unreachable",
                    login = (row["login"] as? String)?.takeIf { it.isNotBlank() },
                    message = (row["message"] as? String)?.takeIf { it.isNotBlank() },
                    checkedAt = (row["checkedAt"] as? String)?.takeIf { it.isNotBlank() },
                ),
            createdAt = row["createdAt"] as? String ?: "",
            createdBy = row["createdBy"] as? String ?: "",
            updatedAt = row["updatedAt"] as? String ?: "",
            updatedBy = (row["updatedBy"] as? String)?.takeIf { it.isNotBlank() },
        )

    /** A lost race on the unique `(organizationId, nameKey)` constraint is the same business conflict as a taken name. */
    private fun translateNameConstraint(
        failure: RuntimeException,
        name: String,
    ): RuntimeException {
        val isNameConstraint =
            generateSequence<Throwable>(failure) { it.cause }
                .any { it.message?.contains("github_key_name_unique") == true }
        return if (isNameConstraint) nameConflict(name) else failure
    }

    companion object {
        private const val KEY_COLUMNS =
            "k.organizationId AS organizationId, k.keyId AS keyId, k.name AS name, k.maskedToken AS maskedToken, " +
                "k.status AS status, k.login AS login, k.message AS message, k.checkedAt AS checkedAt, " +
                "k.createdAt AS createdAt, k.createdBy AS createdBy, k.updatedAt AS updatedAt, k.updatedBy AS updatedBy"

        fun keyNodeId(
            organizationId: String,
            keyId: String,
        ): String = "$organizationId|$keyId"

        fun assignmentId(
            organizationId: String,
            workstreamId: String,
        ): String = "$organizationId|$workstreamId"

        /** Normalized name used for the per-organization uniqueness (case-insensitive). */
        fun nameKey(name: String): String = name.trim().lowercase()

        fun nameConflict(name: String) = FactoryHttpException(409, "GITHUB_KEY_NAME_CONFLICT", "A GitHub key named '$name' already exists.")
    }
}
