package io.whozoss.agentos.config

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.MutablePropertySources
import org.springframework.core.io.ClassPathResource

/**
 * What the `whoz` profile states for itself: usage tracking and the run-cost threshold.
 *
 * `application-whoz.yml` is loaded alone, without `application.yml`, so these specs fail if the hosted profile
 * only gets its values from the shared default. The environment variables that switch them stay honoured.
 */
class WhozProfileConfigSpec :
    StringSpec({
        fun sources(
            environment: Map<String, Any>,
            vararg files: String,
        ): MutablePropertySources {
            val sources = MutablePropertySources()
            sources.addFirst(MapPropertySource("environment", environment))
            files.forEach { file ->
                YamlPropertySourceLoader().load(file, ClassPathResource(file)).forEach { sources.addLast(it) }
            }
            return sources
        }

        fun <T : Any> bind(
            prefix: String,
            type: Class<T>,
            sources: MutablePropertySources,
        ): T =
            Binder(ConfigurationPropertySources.from(sources), PropertySourcesPlaceholdersResolver(sources))
                .bind(prefix, Bindable.of(type))
                .get()

        fun whozOnly(environment: Map<String, Any> = emptyMap()) = sources(environment, "application-whoz.yml")

        // The way Spring Boot layers a profile: its file wins over application.yml.
        fun whozOverShared(environment: Map<String, Any> = emptyMap()) =
            sources(environment, "application-whoz.yml", "application.yml")

        "the whoz profile enables usage tracking by itself" {
            bind("agentos.usage", UsageConfigProperties::class.java, whozOnly()).enabled shouldBe true
        }

        "the whoz profile sets the run cost threshold by itself" {
            whozOnly().let { sources ->
                bind("agentos.limits", LimitsConfigProperties::class.java, sources).runCostThreshold shouldBe 2.0
            }
        }

        "the whoz profile keeps usage tracking and the threshold when layered over the shared configuration" {
            whozOverShared().let { sources ->
                bind("agentos.usage", UsageConfigProperties::class.java, sources).enabled shouldBe true
                bind("agentos.limits", LimitsConfigProperties::class.java, sources).runCostThreshold shouldBe 2.0
            }
        }

        "the whoz profile leaves the other limits to the shared configuration" {
            bind("agentos.limits", LimitsConfigProperties::class.java, whozOverShared()).let { limits ->
                limits.caseMaxIterations shouldBe 100
                limits.agentMaxIterations shouldBe 1000
            }
        }

        "AGENTOS_USAGE_ENABLED=false still switches usage tracking off under the whoz profile" {
            val sources = whozOverShared(mapOf("AGENTOS_USAGE_ENABLED" to "false"))

            bind("agentos.usage", UsageConfigProperties::class.java, sources).enabled shouldBe false
        }

        "AGENTOS_LIMITS_RUN_COST_THRESHOLD still overrides the threshold under the whoz profile" {
            val sources = whozOverShared(mapOf("AGENTOS_LIMITS_RUN_COST_THRESHOLD" to "7.5"))

            bind("agentos.limits", LimitsConfigProperties::class.java, sources).runCostThreshold shouldBe 7.5
        }

        // A hosted instance never runs in `local` mode.
        "the whoz profile still requires the gateway (auth) security mode" {
            val sources = whozOnly()

            Binder(ConfigurationPropertySources.from(sources), PropertySourcesPlaceholdersResolver(sources))
                .bind("agentos.security.mode", Bindable.of(String::class.java))
                .get() shouldBe "auth"
        }
    })
