package io.whozoss.factory.settings

import io.whozoss.factory.Neo4jDomainIntegrationTest
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workstream.WorkstreamService
import io.whozoss.factory.workstream.web.CreateWorkstreamRequest
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.neo4j.core.Neo4jClient
import org.springframework.transaction.PlatformTransactionManager

/** [GitHubKeyMigration]: the legacy instance-wide token becomes one `Historique` key per organization, replayable. */
class GitHubKeyMigrationIntegrationTest : Neo4jDomainIntegrationTest() {

    @Autowired private lateinit var neo4jClient: Neo4jClient
    @Autowired private lateinit var workstreams: WorkstreamService
    @Autowired private lateinit var transactionManager: PlatformTransactionManager

    private val org1 = "org-1"
    private val org2 = "org-2"
    private val cipherKey = "a-strong-key-for-tests"
    private val cipherSalt = "0123456789abcdef"
    private val legacyToken = "ghp_legacylegacylegacylegacylegacy0001"

    private fun cipher() = SecretCipher(cipherKey, cipherSalt)
    private fun store() = GitHubKeyStore(neo4jClient, cipher())
    private fun migration(cipher: SecretCipher = cipher()) =
        GitHubKeyMigration(neo4jClient, GitHubKeyStore(neo4jClient, cipher), cipher, transactionManager)

    private fun workstream(org: String, slug: String, status: String = "active") {
        workstreams.create(
            TenantScope(org, slug),
            CreateWorkstreamRequest(slug = slug, name = "WS $slug", status = status, namespaceId = UUID.randomUUID().toString()),
        )
    }

    private fun legacy(value: String?) {
        neo4jClient.query("MERGE (s:FactorySetting {id: 'github.token'}) SET s.stringValue = \$v, s.updatedBy = 'alice'")
            .bind(value?.let { cipher().encrypt(it) }).to("v").run()
    }

    private fun legacyValue(): String? =
        neo4jClient.query("MATCH (s:FactorySetting {id: 'github.token'}) RETURN s.stringValue AS v")
            .fetch().one().orElse(null)?.get("v") as? String

    private fun markerExists() =
        neo4jClient.query("MATCH (s:FactorySetting {id: 'github.keys.migrated'}) RETURN count(s) AS n")
            .fetch().one().get()["n"] as Long == 1L

    private fun removeMarker() {
        neo4jClient.query("MATCH (s:FactorySetting {id: 'github.keys.migrated'}) DELETE s").run()
    }

    private fun assignments(org: String) = store().assignments(org)

    @Test
    fun `each organization gets one Historique key assigned to its unassigned active and paused workstreams`() {
        workstream(org1, "a1"); workstream(org1, "a2", "paused"); workstream(org1, "a3", "archived"); workstream(org1, "kept")
        workstream(org2, "b1")
        legacy(legacyToken)
        val own = store().insert(org1, UUID.randomUUID().toString(), "Own", "tok-own", GitHubKeyStatus("connected", null, null, null), "alice", "2026-01-01T00:00:00Z")
        store().claim(org1, "kept", own.keyId, "alice", "2026-01-01T00:00:00Z")

        assertThat(migration().migrate()).isEqualTo(2)

        val historique1 = GitHubKeyMigration.historiqueKeyId(org1)
        val historique2 = GitHubKeyMigration.historiqueKeyId(org2)
        assertThat(store().listKeys(org1).map { it.name }).containsExactlyInAnyOrder("Historique", "Own")
        assertThat(store().listKeys(org2).map { it.name }).containsExactly("Historique")
        assertThat(assignments(org1)).containsOnly(
            org.assertj.core.api.Assertions.entry("a1", historique1),
            org.assertj.core.api.Assertions.entry("a2", historique1),
            org.assertj.core.api.Assertions.entry("kept", own.keyId),
        )
        assertThat(assignments(org2)).containsOnly(org.assertj.core.api.Assertions.entry("b1", historique2))
        assertThat(store().readToken(org1, historique1)).isEqualTo(legacyToken)
        assertThat(store().readToken(org2, historique2)).isEqualTo(legacyToken)
        assertThat(store().findKey(org1, historique1)!!.status.status).isEqualTo("unreachable")
        assertThat(store().findKey(org1, historique1)!!.createdBy).isEqualTo("migration")
        assertThat(legacyValue()).isNull()
        assertThat(markerExists()).isTrue()
    }

    @Test
    fun `a second run changes nothing`() {
        workstream(org1, "a1")
        legacy(legacyToken)
        migration().migrate()
        val before = store().listKeys(org1) to assignments(org1)

        assertThat(migration().migrate()).isZero()

        assertThat(store().listKeys(org1) to assignments(org1)).isEqualTo(before)
    }

    @Test
    fun `replaying with the marker removed creates no duplicate and overwrites no assignment`() {
        workstream(org1, "a1"); workstream(org1, "a2")
        legacy(legacyToken)
        migration().migrate()
        val other = store().insert(org1, UUID.randomUUID().toString(), "Other", "tok-other", GitHubKeyStatus("connected", null, null, null), "alice", "2026-01-01T00:00:00Z")
        store().reassign(org1, "a1", other.keyId, "alice", "2026-01-02T00:00:00Z")
        legacy(legacyToken)
        removeMarker()

        migration().migrate()

        assertThat(store().listKeys(org1).map { it.name }).containsExactlyInAnyOrder("Historique", "Other")
        assertThat(assignments(org1)).containsEntry("a1", other.keyId).containsEntry("a2", GitHubKeyMigration.historiqueKeyId(org1))
    }

    @Test
    fun `a taken Historique name is not overwritten and the migrated key is named apart`() {
        workstream(org1, "a1")
        legacy(legacyToken)
        store().insert(org1, UUID.randomUUID().toString(), "historique", "tok-own", GitHubKeyStatus("connected", null, null, null), "alice", "2026-01-01T00:00:00Z")

        migration().migrate()

        assertThat(store().listKeys(org1).map { it.name }).containsExactlyInAnyOrder("historique", "Historique (migration)")
    }

    @Test
    fun `without a legacy token only the marker is written`() {
        workstream(org1, "a1")

        assertThat(migration().migrate()).isZero()

        assertThat(store().listKeys(org1)).isEmpty()
        assertThat(assignments(org1)).isEmpty()
        assertThat(markerExists()).isTrue()
    }

    @Test
    fun `a legacy token sealed with another server key is not migrated`() {
        workstream(org1, "a1")
        legacy(legacyToken)

        assertThat(migration(SecretCipher("another-key", cipherSalt)).migrate()).isZero()

        assertThat(store().listKeys(org1)).isEmpty()
        assertThat(markerExists()).isTrue()
    }

    @Test
    fun `with no workstream yet the legacy token is kept and the migration is retried later`() {
        legacy(legacyToken)

        assertThat(migration().migrate()).isZero()

        assertThat(legacyValue()).isNotNull()
        assertThat(markerExists()).isFalse()
        workstream(org1, "a1")
        assertThat(migration().migrate()).isEqualTo(1)
        assertThat(assignments(org1)).containsKey("a1")
    }

    @Test
    fun `a set GitHub environment variable is warned about by name and never used`() {
        val migration = migration().also { it.environment = { name -> if (name == "GH_TOKEN") "gh-secret-value" else null } }
        workstream(org1, "a1")

        migration.run()

        assertThat(store().listKeys(org1)).isEmpty()
    }
}
