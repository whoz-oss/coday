package io.whozoss.agentos.persistence.neo4j

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.whozoss.agentos.encryption.FieldEncryptor
import io.whozoss.agentos.notification.admin.Neo4jNotificationSettingRepository
import io.whozoss.agentos.notification.admin.NotificationChannelSetting
import io.whozoss.agentos.notification.admin.NotificationChannelSettingNodeNeo4jRepository
import io.whozoss.agentos.notification.admin.NotificationSettingRepository
import io.whozoss.agentos.notification.admin.NotificationTypeSetting
import io.whozoss.agentos.notification.admin.NotificationTypeSettingNodeNeo4jRepository
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.time.Instant
import java.util.UUID

/**
 * [NotificationSettingRepository] against the embedded Neo4j harness: the round trip of both settings, the one row per
 * channel and per type, and the encryption at rest of the channel configuration.
 *
 * The encryption is proved with a mocked [FieldEncryptor] rather than the encryptor of the test profile, so that the
 * check does not depend on how the test profile is configured: the stored value is what `encrypt` returned, and
 * `encrypt` received the plaintext.
 *
 * The settings are instance-wide on a database shared with other specs: the ids used here are generated, and every
 * node this spec creates is removed.
 */
@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class Neo4jNotificationSettingRepositorySpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var repository: NotificationSettingRepository

    @Autowired lateinit var channelNodes: NotificationChannelSettingNodeNeo4jRepository

    @Autowired lateinit var typeNodes: NotificationTypeSettingNodeNeo4jRepository

    @Autowired lateinit var driver: Driver

    private val mapper = ObjectMapper()
    private val now = Instant.parse("2026-12-01T10:00:00Z")
    private val createdChannels = mutableListOf<String>()
    private val createdTypes = mutableListOf<String>()

    private fun channelSetting(
        channelId: String,
        enabled: Boolean = true,
        json: String = "{}",
    ) = NotificationChannelSetting(
        NotificationChannelId(channelId),
        enabled,
        mapper.readTree(json) as ObjectNode,
        now,
        "admin@example.com",
    ).also { createdChannels += channelId }

    private fun typeSetting(
        typeId: String,
        enabled: Boolean = true,
        defaults: Map<NotificationChannelId, Boolean> = emptyMap(),
    ) = NotificationTypeSetting(NotificationTypeId(typeId), enabled, defaults, now, "admin@example.com")
        .also { createdTypes += typeId }

    private fun countNodes(
        label: String,
        key: String,
        value: String,
    ): Long =
        driver.session().use { session ->
            session.run("MATCH (s:$label {$key: \$v}) RETURN count(s) AS n", mapOf("v" to value)).single()["n"].asLong()
        }

    init {
        afterSpec {
            driver.session().use { session ->
                session.run("MATCH (s:NotificationChannelSetting) WHERE s.channelId IN \$ids DETACH DELETE s", mapOf("ids" to createdChannels)).consume()
                session.run("MATCH (s:NotificationTypeSetting) WHERE s.typeId IN \$ids DETACH DELETE s", mapOf("ids" to createdTypes)).consume()
            }
        }

        "a channel setting survives a round trip, secrets included" {
            val id = "ch-${UUID.randomUUID()}"
            repository.saveChannelSetting(channelSetting(id, enabled = false, json = """{"host":"smtp","token":"t-1"}"""))

            val read = repository.findChannelSettings().single { it.channelId.value == id }

            read.enabled shouldBe false
            read.configuration.get("host").asText() shouldBe "smtp"
            read.configuration.get("token").asText() shouldBe "t-1"
            read.modifiedBy shouldBe "admin@example.com"
            read.modifiedAt shouldBe now
        }

        "a type setting survives a round trip, with its defaults per channel" {
            val id = "ty.${UUID.randomUUID()}"
            repository.saveTypeSetting(
                typeSetting(id, enabled = false, defaults = mapOf(NotificationChannelId("in-app") to false, NotificationChannelId("email") to true)),
            )

            val read = repository.findTypeSettings().single { it.typeId.value == id }

            read.enabled shouldBe false
            read.defaultByChannel shouldBe mapOf(NotificationChannelId("in-app") to false, NotificationChannelId("email") to true)
        }

        "saving twice keeps one row per channel and per type, with the last values" {
            val channel = "ch-${UUID.randomUUID()}"
            val type = "ty.${UUID.randomUUID()}"
            repository.saveChannelSetting(channelSetting(channel, enabled = false))
            repository.saveChannelSetting(channelSetting(channel, enabled = true, json = """{"host":"b"}"""))
            repository.saveTypeSetting(typeSetting(type, enabled = false))
            repository.saveTypeSetting(typeSetting(type, enabled = true))

            countNodes("NotificationChannelSetting", "channelId", channel) shouldBe 1
            countNodes("NotificationTypeSetting", "typeId", type) shouldBe 1
            repository.findChannelSettings().single { it.channelId.value == channel }.enabled shouldBe true
            repository.findTypeSettings().single { it.typeId.value == type }.enabled shouldBe true
        }

        "the stored configuration is the encrypted value, and the encryptor received the plaintext" {
            val encryptor = mockk<FieldEncryptor>()
            val plain = slot<String>()
            every { encryptor.encrypt(capture(plain)) } returns "ENCRYPTED-BLOB"
            every { encryptor.decrypt("ENCRYPTED-BLOB") } answers { plain.captured }
            val encrypting = Neo4jNotificationSettingRepository(channelNodes, typeNodes, encryptor, mapper)
            val id = "ch-${UUID.randomUUID()}"

            encrypting.saveChannelSetting(channelSetting(id, json = """{"token":"plain-secret-1885"}"""))

            plain.captured shouldNotBe null
            plain.captured.contains("plain-secret-1885") shouldBe true
            val raw = channelNodes.findAllSettings().single { it.channelId == id }.configurationJson
            raw shouldBe "ENCRYPTED-BLOB"
            raw shouldNotContain "plain-secret-1885"
            verify(exactly = 1) { encryptor.encrypt(any()) }
            encrypting.findChannelSettings().single { it.channelId.value == id }.configuration.get("token").asText() shouldBe
                "plain-secret-1885"
        }

        "a configuration that cannot be decrypted reads as empty instead of failing" {
            val encryptor = mockk<FieldEncryptor>()
            every { encryptor.encrypt(any()) } returns "garbage"
            every { encryptor.decrypt(any()) } throws IllegalStateException("bad key")
            val repo = Neo4jNotificationSettingRepository(channelNodes, typeNodes, encryptor, mapper)
            val id = "ch-${UUID.randomUUID()}"
            repo.saveChannelSetting(channelSetting(id, json = """{"token":"x"}"""))

            val read = repo.findChannelSettings().single { it.channelId.value == id }

            read.configuration.size() shouldBe 0
            repo.findChannelSettings().filter { it.channelId.value == id } shouldHaveSize 1
        }
    }
}
