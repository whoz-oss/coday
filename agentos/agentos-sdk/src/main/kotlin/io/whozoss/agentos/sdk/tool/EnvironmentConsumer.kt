package io.whozoss.agentos.sdk.tool

import tools.jackson.databind.JsonNode

/** Opt-in only: existing ToolPlugin implementations keep their ABI and local behaviour. */
interface EnvironmentConsumer : ToolPlugin {
    val requiredCapability: EnvironmentOperation
}

enum class EnvironmentOperation { HTTP, EXECUTION }

/** Separate dispatch so a missing binding can never invoke the plugin's local factory. */
interface ExecutionConsumer : EnvironmentConsumer {
    override val requiredCapability get() = EnvironmentOperation.EXECUTION
    fun provideExecutionTools(
        config: JsonNode,
        configName: String,
        context: ToolContext,
        executor: WorkspaceExecutor,
    ): List<StandardTool<*>>
}

/** Bound by the host to one run, integration and personal workspace. No infrastructure secrets. */
fun interface WorkspaceExecutor {
    suspend fun execute(command: String, directory: String, timeoutSeconds: Long): WorkspaceResult
}

data class WorkspaceResult(val exitCode: Int, val stdout: String, val stderr: String, val timedOut: Boolean)
