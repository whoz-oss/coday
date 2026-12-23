package io.whozoss.agentos.plugins.bash

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.WorkspaceExecutor
import io.whozoss.agentos.sdk.tool.WorkspaceResult
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.UUID

class SandboxExecutionSpec : StringSpec({
    val context = ToolContext(UUID.randomUUID(), UUID.randomUUID(), null, emptyList())
    val config = jacksonObjectMapper().readTree("""{"workingDirectory":"/workspace","tools":[{"name":"Where","description":"location","command":"pwd"}]}""")
    fun tool(executor: WorkspaceExecutor) = BashToolProvider().provideExecutionTools(config, "BOX", context, executor).single() as BashTool

    "routes only through the supplied executor and never retries locally" {
        val remote = tool { command, dir, timeout ->
            command shouldBe "pwd"
            dir shouldBe "/workspace"
            timeout shouldBe 30L
            WorkspaceResult(0, "remote-only", "", false)
        }
        remote.execute(null, context).output shouldBe "remote-only"
        tool { _, _, _ -> error("unavailable") }.execute(null, context).errorType shouldBe "EXECUTION_ERROR"
        tool { _, _, _ -> WorkspaceResult(1, "", "", false) }.execute(null, context).errorType shouldBe "NONZERO_EXIT"
        tool { _, _, _ -> WorkspaceResult(137, "", "", true) }.execute(null, context).errorType shouldBe "TIMEOUT"
    }

    "a host path is invalid for a sandbox" {
        shouldThrow<IllegalArgumentException> {
            BashConfigParser.parse(jacksonObjectMapper().readTree("""{"workingDirectory":"/tmp"}"""), sandbox = true)
        }
    }
})
