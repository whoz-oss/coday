package io.whozoss.factory.settings

import io.whozoss.factory.persistence.Neo4jTransientRetry
import mu.KotlinLogging
import org.springframework.data.neo4j.core.Neo4jClient
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import java.time.Instant
import java.util.UUID

/**
 * Explicit, idempotent migration of the legacy instance-wide GitHub token (`:FactorySetting {id: 'github.token'}`)
 * to named keys.
 *
 * The old token served every workstream, so each organization that owns workstreams gets one key named
 * `Historique` holding it, assigned to its active and paused workstreams that have no key yet. Nothing is ever
 * overwritten: the key id is deterministic (`MERGE`) and an existing assignment is kept. New workstreams are never
 * assigned automatically, and the environment variables are not read as a token any more.
 *
 * It is called by [io.whozoss.factory.config.Neo4jSchemaInitializer] once the schema exists, in one transaction, once:
 * a `github.keys.migrated` marker records that it ran. It is fail-soft: an error is logged and the migration is
 * retried at the next start, it never prevents Factory from starting. The legacy `stringValue` is removed when the
 * migration succeeds, so the secret does not stay in two places.
 */
@Component
class GitHubKeyMigration(
    private val neo4jClient: Neo4jClient,
    private val store: GitHubKeyStore,
    private val cipher: SecretCipher,
    transactionManager: PlatformTransactionManager,
) {
    private val logger = KotlinLogging.logger {}
    private val transactions = Neo4jTransientRetry(transactionManager)

    /** Replaceable in tests. */
    internal var environment: (String) -> String? = System::getenv

    /** Startup entry point: never throws. */
    fun run() {
        warnAboutIgnoredEnvironment()
        runCatching { migrate() }
            .onFailure { logger.warn { "GitHub key migration failed, it will be retried at the next start: ${it.javaClass.simpleName}" } }
    }

    /** Runs the migration unless its marker exists. Returns the number of organizations migrated. */
    fun migrate(): Int =
        transactions.inTransaction {
            if (markerExists()) return@inTransaction 0
            val legacy = readLegacyValue()?.takeIf { it.isNotBlank() }
            val token = legacy?.let(cipher::decrypt)?.takeIf { it.isNotBlank() }
            if (legacy != null && token == null) {
                logger.warn { "The legacy GitHub token cannot be decrypted, not migrated: create a GitHub key in the Admin page" }
            }
            var migrated = 0
            if (token != null) {
                val organizations = organizationsWithWorkstreams()
                if (organizations.isEmpty()) {
                    // Nobody to give the key to yet: keep the legacy token and retry at the next start.
                    logger.info { "GitHub key migration postponed: no workstream yet to give the legacy token to" }
                    return@inTransaction 0
                }
                val now = Instant.now().toString()
                for (organizationId in organizations) {
                    val keyId = historiqueKeyId(organizationId)
                    if (store.findKey(organizationId, keyId) == null) {
                        val taken = store.nameTaken(organizationId, GitHubKeyStore.nameKey(HISTORIQUE), null)
                        store.ensureKey(
                            organizationId,
                            keyId,
                            if (taken) HISTORIQUE_FALLBACK else HISTORIQUE,
                            token,
                            GitHubKeyStatus("unreachable", null, "Migrated, not verified yet", null),
                            "migration",
                            now,
                        )
                    }
                    store.assignUnassignedWorkstreams(organizationId, keyId, "migration", now)
                    logger.info { "GitHub key migration: organization $organizationId uses its historical GitHub key" }
                    migrated++
                }
                removeLegacyValue()
            }
            writeMarker()
            migrated
        }

    private fun warnAboutIgnoredEnvironment() {
        IGNORED_VARIABLES.filter { !environment(it).isNullOrBlank() }.forEach {
            logger.warn { "$it is set but ignored: Factory uses the GitHub keys of the Admin page" }
        }
    }

    private fun markerExists(): Boolean =
        neo4jClient
            .query("MATCH (s:FactorySetting {id: \$id}) RETURN s.id AS id")
            .bind(MARKER_ID)
            .to("id")
            .fetch()
            .one()
            .isPresent

    private fun readLegacyValue(): String? =
        neo4jClient
            .query("MATCH (s:FactorySetting {id: \$id}) RETURN s.stringValue AS value")
            .bind(LEGACY_SETTING_ID)
            .to("id")
            .fetch()
            .one()
            .orElse(null)
            ?.get("value") as? String

    private fun removeLegacyValue() {
        neo4jClient
            .query("MATCH (s:FactorySetting {id: \$id}) REMOVE s.stringValue RETURN s.id AS id")
            .bind(LEGACY_SETTING_ID)
            .to("id")
            .run()
    }

    private fun writeMarker() {
        neo4jClient
            .query("MERGE (s:FactorySetting {id: \$id}) SET s.migratedAt = \$now RETURN s.id AS id")
            .bindAll(mapOf("id" to MARKER_ID, "now" to Instant.now().toString()))
            .fetch()
            .one()
            .orElseThrow()
    }

    private fun organizationsWithWorkstreams(): List<String> =
        neo4jClient
            .query("MATCH (w:Workstream) RETURN DISTINCT w.organizationId AS organizationId")
            .fetch()
            .all()
            .mapNotNull { it["organizationId"] as? String }
            .sorted()

    companion object {
        const val LEGACY_SETTING_ID = "github.token"
        const val MARKER_ID = "github.keys.migrated"
        const val HISTORIQUE = "Historique"
        const val HISTORIQUE_FALLBACK = "Historique (migration)"
        private val IGNORED_VARIABLES = listOf("FACTORY_GITHUB_TOKEN", "GITHUB_TOKEN", "GH_TOKEN")

        /** Deterministic, so a replayed migration finds its key instead of creating a second one. */
        fun historiqueKeyId(organizationId: String): String =
            UUID.nameUUIDFromBytes("github-key-historique:$organizationId".toByteArray()).toString()
    }
}
