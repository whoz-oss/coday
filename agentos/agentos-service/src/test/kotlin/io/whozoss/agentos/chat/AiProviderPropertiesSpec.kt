package io.whozoss.agentos.chat

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import java.time.Duration

class AiProviderPropertiesSpec :
    StringSpec({
        val contextRunner = ApplicationContextRunner().withUserConfiguration(AiProviderPropertiesTestConfiguration::class.java)

        fun properties(context: org.springframework.context.ApplicationContext) = context.getBean(AiProviderProperties::class.java)

        "the code default is 10 minutes, so a class built without configuration has a bounded timeout" {
            AiProviderProperties().requestTimeout shouldBe Duration.ofMinutes(10)
            contextRunner.run { context ->
                properties(context).requestTimeout shouldBe Duration.ofMinutes(10)
            }
        }

        "the shipped application.yml sets 10 minutes" {
            contextRunner.withInitializer(ConfigDataApplicationContextInitializer()).run { context ->
                properties(context).requestTimeout shouldBe Duration.ofMinutes(10)
            }
        }

        "the shipped application.yml can be overridden with AGENTOS_AI_PROVIDER_REQUEST_TIMEOUT" {
            contextRunner
                .withInitializer(ConfigDataApplicationContextInitializer())
                .withInitializer { context ->
                    context.environment.propertySources.addFirst(
                        SystemEnvironmentPropertySource(
                            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                            mapOf<String, Any>("AGENTOS_AI_PROVIDER_REQUEST_TIMEOUT" to "45s"),
                        ),
                    )
                }.run { context ->
                    properties(context).requestTimeout shouldBe Duration.ofSeconds(45)
                }
        }

        "the timeout is bound from the agentos.ai-provider prefix, in human readable durations" {
            mapOf("30s" to Duration.ofSeconds(30), "20m" to Duration.ofMinutes(20), "1h" to Duration.ofHours(1)).forEach { (value, expected) ->
                contextRunner.withPropertyValues("agentos.ai-provider.request-timeout=$value").run { context ->
                    properties(context).requestTimeout shouldBe expected
                }
            }
        }

        "zero removes the limit" {
            contextRunner.withPropertyValues("agentos.ai-provider.request-timeout=0").run { context ->
                properties(context).requestTimeout shouldBe Duration.ZERO
            }
        }

        "a negative timeout is refused" {
            shouldThrow<IllegalArgumentException> { AiProviderProperties(requestTimeout = Duration.ofSeconds(-1)) }
            contextRunner.withPropertyValues("agentos.ai-provider.request-timeout=-5s").run { context ->
                (context.startupFailure != null) shouldBe true
            }
        }
    })

@Configuration
@EnableConfigurationProperties(AiProviderProperties::class)
private class AiProviderPropertiesTestConfiguration
