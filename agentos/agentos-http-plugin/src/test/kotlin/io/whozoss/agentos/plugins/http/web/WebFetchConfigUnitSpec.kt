package io.whozoss.agentos.plugins.http.web

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.IsolationMode
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import tools.jackson.databind.node.BooleanNode
import io.whozoss.agentos.plugins.http.openapi.json

class DomainAllowlistUnitSpec : StringSpec({
    isolationMode = IsolationMode.InstancePerLeaf

    "an empty list restricts nothing" {
        val list = DomainAllowlist.of(emptyList())
        list.isRestricting shouldBe false
        list.permits("anything.example.com") shouldBe true
    }

    "an exact host matches itself only, ignoring case, brackets and a trailing dot" {
        val list = DomainAllowlist.of(listOf("Docs.Example.com"))
        list.permits("docs.example.com") shouldBe true
        list.permits("DOCS.EXAMPLE.COM.") shouldBe true
        list.permits("example.com") shouldBe false
        list.permits("a.docs.example.com") shouldBe false
        list.permits("docs.example.com.other.test") shouldBe false
    }

    "a wildcard matches every host below the domain and not the domain nor a similar name" {
        val list = DomainAllowlist.of(listOf("*.example.com"))
        list.permits("docs.example.com") shouldBe true
        list.permits("a.b.example.com") shouldBe true
        list.permits("example.com") shouldBe false
        list.permits("badexample.com") shouldBe false
        list.permits("example.com.other.test") shouldBe false
    }

    "the domain and its subdomains are allowed by listing both" {
        val list = DomainAllowlist.of(listOf("example.com", "*.example.com"))
        list.permits("example.com") shouldBe true
        list.permits("www.example.com") shouldBe true
    }

    "the fail-closed list permits nothing and still counts as restricting" {
        DomainAllowlist.NONE.isRestricting shouldBe true
        DomainAllowlist.NONE.permits("example.com") shouldBe false
    }

    listOf("*", "*.com", "*example.com", "exa mple.com", "https://example.com", "example.com/path", "a..b.com", "-a.com")
        .forEach { pattern ->
            "refuses the pattern '$pattern'" {
                shouldThrow<IllegalArgumentException> { DomainAllowlist.of(listOf(pattern)) }
            }
        }

    "a refused pattern is not echoed" {
        val message = shouldThrow<IllegalArgumentException> { DomainAllowlist.of(listOf("ok.example.com", "bad entry")) }.message
        message shouldContain "#2"
        (message?.contains("bad entry") ?: false) shouldBe false
    }

    "splits a setting on commas, semicolons and white space" {
        DomainAllowlist.split("a.com, b.com;c.com\nd.com  ") shouldBe listOf("a.com", "b.com", "c.com", "d.com")
    }
})

class WebFetchConfigParserUnitSpec : StringSpec({
    isolationMode = IsolationMode.InstancePerLeaf

    "a missing or empty config gives the defaults" {
        WebFetchConfigParser.parse(null) shouldBe WebFetchConfig()
        WebFetchConfigParser.parse(json("{}")) shouldBe WebFetchConfig()
    }

    "the defaults are the documented ones" {
        val config = WebFetchConfig()
        config.maxRedirects shouldBe 5
        config.maxResponseBytes shouldBe 5L * 1024 * 1024
        config.allowedDomains shouldBe emptyList()
    }

    "reads every key and ignores blank form fields" {
        val config = WebFetchConfigParser.parse(
            json(
                """{"allowedDomains": ["a.example.com", "*.b.example.com"], "maxRedirects": 2, "maxResponseBytes": 2048,
                   "timeoutSeconds": 20, "connectTimeoutSeconds": 3, "readTimeoutSeconds": 4}""",
            ),
        )
        config shouldBe WebFetchConfig(
            allowedDomains = listOf("a.example.com", "*.b.example.com"),
            maxRedirects = 2,
            maxResponseBytes = 2048,
            timeoutSeconds = 20,
            connectTimeoutSeconds = 3,
            readTimeoutSeconds = 4,
        )
        WebFetchConfigParser.parse(json("""{"timeoutSeconds": ""}""")).timeoutSeconds shouldBe 30
    }

    "refuses a key it does not declare" {
        val message = shouldThrow<IllegalArgumentException> { WebFetchConfigParser.parse(json("""{"allowPrivate": true}""")) }.message
        message shouldContain "unknown key 'allowPrivate'"
    }

    listOf(
        """{"maxRedirects": -1}""",
        """{"maxRedirects": 11}""",
        """{"maxResponseBytes": 10}""",
        """{"maxResponseBytes": 999999999999}""",
        """{"timeoutSeconds": 0}""",
        """{"timeoutSeconds": 301}""",
        """{"connectTimeoutSeconds": 0}""",
        """{"readTimeoutSeconds": 121}""",
        """{"allowedDomains": ["*"]}""",
        """{"maxRedirects": "many"}""",
    ).forEach { config ->
        "refuses $config" {
            shouldThrow<IllegalArgumentException> { WebFetchConfigParser.parse(json(config)) }
        }
    }
})

class WebFetchConfigSchemaUnitSpec : StringSpec({
    isolationMode = IsolationMode.InstancePerLeaf

    val schema = WebFetchConfigSchema.schema
    val properties = schema.path("properties")

    "declares exactly the keys of the config" {
        val declared = properties.propertyNames().toSet()
        val fields = WebFetchConfig::class.java.declaredFields.filter { !it.isSynthetic && !java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .map { it.name }.toSet()
        declared shouldBe fields
    }

    "refuses undeclared keys, like the parser" {
        schema.path("additionalProperties") shouldBe BooleanNode.FALSE
    }

    "schema defaults equal the Kotlin defaults" {
        properties.path("maxRedirects").path("default").intValue() shouldBe WebFetchConfig.DEFAULT_MAX_REDIRECTS
        properties.path("maxResponseBytes").path("default").longValue() shouldBe WebFetchConfig.DEFAULT_MAX_RESPONSE_BYTES
        properties.path("timeoutSeconds").path("default").intValue() shouldBe WebFetchConfig.DEFAULT_TIMEOUT_SECONDS
        properties.path("connectTimeoutSeconds").path("default").intValue() shouldBe WebFetchConfig.DEFAULT_CONNECT_TIMEOUT_SECONDS
        properties.path("readTimeoutSeconds").path("default").intValue() shouldBe WebFetchConfig.DEFAULT_READ_TIMEOUT_SECONDS
    }

    "the integration type is WEB_FETCH and its schema is the one the provider publishes" {
        val provider = WebFetchToolProvider { throw IllegalStateException("not started") }
        provider.integrationType shouldBe "WEB_FETCH"
        provider.configSchema.shouldBeInstanceOf<tools.jackson.databind.node.ObjectNode>() shouldBe schema
    }
})

class WebFetchPlatformSettingsUnitSpec : StringSpec({
    isolationMode = IsolationMode.InstancePerLeaf

    fun load(vararg values: Pair<String, String>): WebFetchPlatformSettings {
        val byEnv = values.toMap()
        return WebFetchPlatformSettings.load(property = { null }, env = { byEnv[it] })
    }

    "everything is off and unrestricted by default" {
        val settings = load()
        settings.allowedDomains.isRestricting shouldBe false
        settings.allowPlainHttp shouldBe false
        settings.allowPrivateAddresses shouldBe false
    }

    "reads the platform allowlist" {
        val settings = load(WebFetchPlatformSettings.ALLOWED_DOMAINS_ENV to "a.example.com, *.b.example.com")
        settings.allowedDomains.permits("a.example.com") shouldBe true
        settings.allowedDomains.permits("x.b.example.com") shouldBe true
        settings.allowedDomains.permits("c.example.com") shouldBe false
    }

    "an unreadable platform allowlist denies every host rather than widening access" {
        val settings = load(WebFetchPlatformSettings.ALLOWED_DOMAINS_ENV to "a.example.com, not a host!")
        settings.allowedDomains.isRestricting shouldBe true
        settings.allowedDomains.permits("a.example.com") shouldBe false
    }

    "only an explicit true turns a flag on" {
        load(WebFetchPlatformSettings.ALLOW_PLAIN_HTTP_ENV to "true").allowPlainHttp shouldBe true
        load(WebFetchPlatformSettings.ALLOW_PRIVATE_ADDRESSES_ENV to "TRUE").allowPrivateAddresses shouldBe true
        listOf("1", "yes", "false", "", " ").forEach { value ->
            load(WebFetchPlatformSettings.ALLOW_PLAIN_HTTP_ENV to value).allowPlainHttp shouldBe false
            load(WebFetchPlatformSettings.ALLOW_PRIVATE_ADDRESSES_ENV to value).allowPrivateAddresses shouldBe false
        }
    }

    "the property is read before the environment variable" {
        val settings = WebFetchPlatformSettings.load(
            property = { name -> if (name == WebFetchPlatformSettings.ALLOWED_DOMAINS_PROPERTY) "p.example.com" else null },
            env = { name -> if (name == WebFetchPlatformSettings.ALLOWED_DOMAINS_ENV) "e.example.com" else null },
        )
        settings.allowedDomains.permits("p.example.com") shouldBe true
        settings.allowedDomains.permits("e.example.com") shouldBe false
    }
})
