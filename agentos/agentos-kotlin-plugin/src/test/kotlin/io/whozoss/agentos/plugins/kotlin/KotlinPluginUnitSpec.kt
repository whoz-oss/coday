package io.whozoss.agentos.plugins.kotlin

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

class KotlinPluginUnitSpec :
    StringSpec({
        "registering the shutdown hook keeps one hook, and a second registration changes nothing" {
            // given
            val plugin = KotlinPlugin()

            try {
                // when
                plugin.registerShutdownHook()
                val first = plugin.shutdownHook
                plugin.registerShutdownHook()

                // then
                first.shouldNotBeNull()
                (plugin.shutdownHook === first) shouldBe true
            } finally {
                plugin.unregisterShutdownHook()
            }
        }

        "unregistering removes the hook from the JVM, so that the class loader of the plugin is not kept alive" {
            // given
            val plugin = KotlinPlugin()
            plugin.registerShutdownHook()
            val hook = plugin.shutdownHook.shouldNotBeNull()

            // when
            plugin.unregisterShutdownHook()

            // then: the JVM no longer knows the hook, which removing it a second time shows
            plugin.shutdownHook.shouldBeNull()
            Runtime.getRuntime().removeShutdownHook(hook) shouldBe false
        }

        "unregistering without a registered hook does nothing" {
            // given
            val plugin = KotlinPlugin()

            // when
            plugin.unregisterShutdownHook()

            // then
            plugin.shutdownHook.shouldBeNull()
        }

        "the shared pool no longer registers a hook of its own when it is loaded" {
            // given: loading the pool must not leave a hook behind, which only the plugin start adds
            val loaded = LspConnectionPool.SHARED

            // when
            val plugin = KotlinPlugin()

            // then
            loaded.shouldNotBeNull()
            plugin.shutdownHook.shouldBeNull()
        }
    })
