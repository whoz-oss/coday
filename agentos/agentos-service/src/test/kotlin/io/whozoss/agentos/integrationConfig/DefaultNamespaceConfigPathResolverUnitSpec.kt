package io.whozoss.agentos.integrationConfig

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.util.UUID

/** Unit tests for [DefaultNamespaceConfigPathResolver]: the namespace's `configPath`, or nothing. */
class DefaultNamespaceConfigPathResolverUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val context = AgentExecutionContext(namespaceId = namespaceId, caseId = UUID.randomUUID())

        fun resolverFor(namespace: Namespace?): DefaultNamespaceConfigPathResolver {
            val namespaceService = mockk<NamespaceService>()
            every { namespaceService.findById(namespaceId) } returns namespace
            return DefaultNamespaceConfigPathResolver(namespaceService)
        }

        fun namespace(configPath: String?) = Namespace(metadata = EntityMetadata(id = namespaceId), name = "ns", configPath = configPath)

        "resolves to the configPath of the namespace" {
            resolverFor(namespace("/repos/project/.agentos")).resolve(context) shouldBe
                NamespaceConfigPathResolution.Resolved("/repos/project/.agentos")
        }

        "is the same value for a run with a case and for one without" {
            val resolver = resolverFor(namespace("/repos/project/.agentos"))

            resolver.resolve(AgentExecutionContext(namespaceId = namespaceId)) shouldBe resolver.resolve(context)
        }

        "is unavailable when the namespace has no configPath" {
            resolverFor(namespace(null)).resolve(context).shouldBeInstanceOf<NamespaceConfigPathResolution.Unavailable>()
        }

        "is unavailable when the configPath is blank" {
            resolverFor(namespace("  ")).resolve(context).shouldBeInstanceOf<NamespaceConfigPathResolution.Unavailable>()
        }

        "is unavailable when the namespace is unknown" {
            resolverFor(null).resolve(context).shouldBeInstanceOf<NamespaceConfigPathResolution.Unavailable>()
        }
    })
