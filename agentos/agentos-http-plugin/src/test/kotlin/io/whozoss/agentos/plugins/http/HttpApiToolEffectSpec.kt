package io.whozoss.agentos.plugins.http

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.plugins.http.net.HttpClientHolder
import io.whozoss.agentos.plugins.http.openapi.HttpMethod
import io.whozoss.agentos.plugins.http.testing.ExecutionFixture
import io.whozoss.agentos.sdk.tool.ToolEffect

class HttpApiToolEffectSpec :
    StringSpec({
        val holder = HttpClientHolder(ExecutionFixture.policy)
        afterSpec { holder.shutdown() }
        val config = ExecutionFixture.config(baseUrl = "http://localhost/api")
        val tools = ExecutionFixture.tools(config, ExecutionFixture.runtime(config, holder.client))

        fun effect(operationId: String) = checkNotNull(tools[operationId]).getEffect()

        "the effect follows the HTTP method" {
            HttpApiTool.effectOf(HttpMethod.GET) shouldBe ToolEffect.READ
            HttpApiTool.effectOf(HttpMethod.POST) shouldBe ToolEffect.WRITE
            HttpApiTool.effectOf(HttpMethod.PUT) shouldBe ToolEffect.WRITE
            HttpApiTool.effectOf(HttpMethod.PATCH) shouldBe ToolEffect.WRITE
            HttpApiTool.effectOf(HttpMethod.DELETE) shouldBe ToolEffect.DELETE
        }

        "the operations of an API carry the effect of their method" {
            effect("listItems") shouldBe ToolEffect.READ
            effect("showItem") shouldBe ToolEffect.READ
            effect("createItem") shouldBe ToolEffect.WRITE
            effect("updateItem") shouldBe ToolEffect.WRITE
            effect("deleteItem") shouldBe ToolEffect.DELETE
        }

        "only the GET operations return content from outside the platform" {
            listOf("listItems", "showItem", "tenantInfo", "nestedOp").forEach {
                checkNotNull(tools[it]).externalContent shouldBe true
            }
            listOf("createItem", "updateItem", "deleteItem", "createToken").forEach {
                checkNotNull(tools[it]).externalContent shouldBe false
            }
        }
    })
