package io.whozoss.agentos.auth

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.MutablePropertySources
import org.springframework.core.io.ClassPathResource

/**
 * The default posture of the shipped connection policy: read-only, the write services opt-in at deployment through the
 * `google-workspace-write` profile. The shipped YAML files are loaded for real, so that a regression is noticed.
 */
class ShippedConnectionPolicyUnitSpec : StringSpec({
    fun bind(vararg files: String): ConnectionPolicyProperties {
        val sources = MutablePropertySources()
        // A later file overrides an earlier one, as a profile overrides application.yml.
        files.reversed().forEach { file ->
            YamlPropertySourceLoader().load(file, ClassPathResource(file)).forEach { sources.addLast(it) }
        }
        return Binder(ConfigurationPropertySources.from(sources), PropertySourcesPlaceholdersResolver(sources))
            .bind("agentos.connections", Bindable.of(ConnectionPolicyProperties::class.java)).get()
    }
    val reads = setOf("DRIVE", "CALENDAR", "GMAIL")
    val writes = setOf("GMAIL_DRAFTS", "CALENDAR_WRITE", "DRIVE_WRITE")

    "the shipped Google policy is read-only: no write scope, no write endpoint" {
        val google = bind("application.yml").policies.getValue("google-workspace")
        google.serviceScopes.keys shouldBe reads
        google.serviceEndpoints.keys shouldBe reads
        google.serviceScopes.values.flatten().none { it.endsWith("gmail.compose") || it.endsWith("calendar.events") || it.endsWith("drive.file") } shouldBe true
    }

    "the google-workspace-write profile adds the write services and keeps the read ones" {
        val google = bind("application.yml", "application-google-workspace-write.yml").policies.getValue("google-workspace")
        google.serviceScopes.keys shouldBe reads + writes
        google.serviceEndpoints.keys shouldBe reads + "GMAIL_DRAFTS"
        google.resourceOrigins shouldBe setOf("https://www.googleapis.com")
        ConnectionPolicyRegistry(ConnectionPolicyProperties(policies = mapOf("google-workspace" to google))).policies().keys shouldBe setOf("google-workspace")
    }
})
