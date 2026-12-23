package io.whozoss.agentos.chatbridge

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.MutablePropertySources
import org.springframework.core.io.ClassPathResource

/** How `agentos.chat-bridge.signature` binds from the shipped `application.yml`: a typo in a key or placeholder must show. */
class ChatBridgePropertiesBindingSpec :
    StringSpec({
        fun bind(environment: Map<String, Any> = emptyMap()): ChatBridgeProperties {
            val sources = MutablePropertySources()
            sources.addFirst(MapPropertySource("environment", environment))
            YamlPropertySourceLoader().load("application", ClassPathResource("application.yml")).forEach { sources.addLast(it) }
            return Binder(ConfigurationPropertySources.from(sources), PropertySourcesPlaceholdersResolver(sources))
                .bind("agentos.chat-bridge", Bindable.of(ChatBridgeProperties::class.java))
                .get()
        }

        "the shipped configuration gives the default scheme, and a disabled bridge, without environment variables" {
            bind().signature shouldBe ChatBridgeProperties.SignatureScheme()
            bind().enabled shouldBe false
        }

        "the environment variables declared by the shipped configuration set the four fields" {
            val environment =
                mapOf(
                    "AGENTOS_CHAT_BRIDGE_SIGNATURE_VERSION" to "v1",
                    "AGENTOS_CHAT_BRIDGE_SIGNATURE_ALGORITHM" to "HmacSHA512",
                    "AGENTOS_CHAT_BRIDGE_TIMESTAMP_HEADER" to "X-Bridge-Time",
                    "AGENTOS_CHAT_BRIDGE_SIGNATURE_HEADER" to "X-Bridge-Sig",
                )

            bind(environment).signature shouldBe ChatBridgeProperties.SignatureScheme("v1", "HmacSHA512", "X-Bridge-Time", "X-Bridge-Sig")
        }

        "a partial override keeps the other three defaults" {
            bind(mapOf("AGENTOS_CHAT_BRIDGE_SIGNATURE_VERSION" to "v1")).signature shouldBe
                ChatBridgeProperties.SignatureScheme().copy(version = "v1")
        }

        "the property path form binds as well" {
            val bound =
                Binder(MapConfigurationPropertySource(mapOf("agentos.chat-bridge.signature.timestamp-header" to "X-Bridge-Time")))
                    .bind("agentos.chat-bridge", Bindable.of(ChatBridgeProperties::class.java))
                    .get()

            bound.signature shouldBe ChatBridgeProperties.SignatureScheme().copy(timestampHeader = "X-Bridge-Time")
        }
    })
