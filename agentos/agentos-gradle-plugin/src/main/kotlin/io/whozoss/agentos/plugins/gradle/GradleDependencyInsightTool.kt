package io.whozoss.agentos.plugins.gradle

import io.whozoss.agentos.sdk.tool.BlockingTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.sdk.tool.ToolSchema
import io.whozoss.agentos.sdk.tool.ToolTimeout
import io.whozoss.agentos.sdk.tool.prefixedToolName
import mu.KLogging
import kotlin.time.Duration.Companion.seconds

/**
 * Tool that answers "why is this dependency on the classpath?" via `./gradlew dependencyInsight`.
 *
 * The raw Gradle report is condensed ([condense]) to the resolved version, the selection reasons and a single
 * path from the configuration to the dependency, so the agent never receives the whole dependency graph.
 *
 * The business logic ([dependencyInsight]) is blocking and returns a [GradleToolResult];
 * [executeBlocking] maps it to a [ToolExecutionResult] (`GRADLE_ERROR` / `GRADLE_FAILURE` error types).
 */
class GradleDependencyInsightTool(
    private val runner: GradleRunner,
    configName: String? = null,
) : BlockingTool<GradleDependencyInsightTool.Input>() {
    /** Input of the tool, as sent by the LLM. Nullable fields with defaults so partial JSON deserializes. */
    data class Input(
        val dependency: String? = null,
        val subproject: String? = null,
        val configuration: String? = null,
        val timeoutSeconds: Int? = null,
        val worktree: String? = null,
    )

    override val name: String = prefixedToolName(configName, TOOL_NAME)

    override val description: String =
        """Explain why a dependency is on a Gradle classpath, using the dependencyInsight task.
Returns the resolved version, the selection reasons and ONE path from the configuration to the dependency.
The full dependency graph is never returned.

Targeting:
  - 'dependency' is a group, a module name or 'group:name' substring (e.g. 'thymeleaf', 'org.thymeleaf:thymeleaf').
  - 'subproject' selects the Gradle module. ${GradleRunner.SUBPROJECT_NAME_HINT} Leave null for the root project.
  - 'configuration' defaults to '$DEFAULT_CONFIGURATION' (e.g. 'compileClasspath', 'testRuntimeClasspath').
'timeoutSeconds' is mandatory (1 to ${ToolTimeout.MAX_SECONDS}): the run is killed when it is exceeded.

Returns: the condensed report (at most $MAX_LINES lines), or FAILURE (exit N) followed by the condensed Gradle output.""" +
            runner.worktreeDescription()

    override val version: String = "1.0.0"

    override val paramType: Class<Input> = Input::class.java

    override val inputSchema: String =
        ToolSchema.schema(
            required = listOf("dependency", "timeoutSeconds"),
            properties =
                mapOf(
                    "dependency" to
                        ToolSchema.string(
                            "Dependency to look for: group, module name or 'group:name' substring. Required.",
                        ),
                    "subproject" to
                        ToolSchema.string(
                            "Optional Gradle subproject name. ${GradleRunner.SUBPROJECT_NAME_HINT} " +
                                "Leave null to inspect the root project.",
                        ),
                    "configuration" to
                        ToolSchema.string(
                            "Optional configuration to inspect. Defaults to '$DEFAULT_CONFIGURATION'.",
                        ),
                    "timeoutSeconds" to
                        ToolSchema.integer(
                            TIMEOUT_PARAM_DESCRIPTION +
                                "Size it to the scope: about 60 for one module.",
                        ),
                ) + runner.worktreeSchemaProperty(),
        )

    override fun executeBlocking(
        input: Input?,
        context: ToolContext,
    ): ToolExecutionResult {
        val params = input ?: return missingTimeoutResult()
        val timeoutSeconds = params.timeoutSeconds ?: return missingTimeoutResult()
        val dependency = params.dependency ?: return GradleToolResult.Error(BLANK_DEPENDENCY).toToolExecutionResult()
        return dependencyInsight(
            dependency = dependency,
            subproject = params.subproject,
            configuration = params.configuration,
            timeoutSeconds = timeoutSeconds,
            worktree = params.worktree,
        ).toToolExecutionResult()
    }

    /**
     * @param worktree name of a Git worktree to inspect instead of the project, only when the integration enables
     * worktrees (see [GradleRunner.forWorktree]).
     */
    fun dependencyInsight(
        dependency: String,
        subproject: String? = null,
        configuration: String? = null,
        timeoutSeconds: Int,
        worktree: String? = null,
    ): GradleToolResult {
        ToolTimeout.validate(timeoutSeconds)?.let { return GradleToolResult.Error(it) }
        if (dependency.isBlank()) return GradleToolResult.Error(BLANK_DEPENDENCY)
        val buildRunner =
            runner.selectFor(worktree = worktree).getOrElse { return GradleToolResult.Error("${it.message}") }

        val gradlew =
            try {
                buildRunner.resolveGradlew()
            } catch (e: GradlewNotFoundException) {
                return GradleToolResult.Error("${e.message}")
            }
        val command =
            buildCommand(
                gradlew = gradlew,
                dependency = dependency.trim(),
                subproject = subproject?.takeIf { it.isNotBlank() },
                configuration = configuration?.takeIf { it.isNotBlank() } ?: DEFAULT_CONFIGURATION,
            )
        logger.info {
            "[GradleDependencyInsightTool] dir='${buildRunner.projectDir}' gradleDir='${buildRunner.gradleDir}' " +
                "worktree='${worktree ?: "<none>"}' command='${command.joinToString(" ")}'"
        }

        return try {
            val result = buildRunner.run(command, workDir = buildRunner.workDirFor(gradlew), timeout = timeoutSeconds.seconds)
            if (result.timedOut) {
                return GradleToolResult.Error(
                    "dependencyInsight timed out after $timeoutSeconds seconds. " +
                        "Retry with a larger timeoutSeconds (max ${ToolTimeout.MAX_SECONDS}).\n\n${condense(result.rawOutput)}",
                )
            }
            val report = condense(result.rawOutput)
            if (result.exitCode == 0) {
                GradleToolResult.Success(report)
            } else {
                val hint = buildRunner.compositeBuildHint(result.exitCode, !subproject.isNullOrBlank(), gradlew, result.rawOutput)
                GradleToolResult.Failure("FAILURE (exit ${result.exitCode})\n$report" + (hint?.let { "\n\n$it" } ?: ""))
            }
        } catch (e: InterruptedException) {
            // GradleRunner already killed the process tree and re-set the interrupt flag
            logger.warn { "[GradleDependencyInsightTool] interrupted" }
            GradleToolResult.Error("dependencyInsight interrupted.")
        } catch (e: Exception) {
            // The exception message goes to the model (below), not to the logs above DEBUG: class name, throwable at DEBUG.
            logger.error { "Failed to run dependencyInsight (${e::class.simpleName})" }
            logger.debug(e) { "Failed to run dependencyInsight" }
            GradleToolResult.Error("${e.message}")
        }
    }

    // Options are glued to their value (`--opt=value`) so a value can never be parsed by Gradle as another option.
    internal fun buildCommand(
        gradlew: String,
        dependency: String,
        subproject: String?,
        configuration: String,
    ): List<String> {
        val task = subproject?.let { ":${it.trimStart(':')}:dependencyInsight" } ?: ":dependencyInsight"
        return listOf(
            gradlew,
            task,
            "--dependency=$dependency",
            "--configuration=$configuration",
            "--single-path",
            "--quiet",
            "--console=plain",
        )
    }

    /**
     * Keeps the resolved coordinates, the selection reasons and the reverse tree. Drops `Variant` blocks with their
     * attribute tables, blank lines, consecutive duplicates and the scan advert; caps at [MAX_LINES] lines.
     */
    internal fun condense(raw: String): String {
        val kept =
            raw
                .lines()
                .filterNot { it.isBlank() || VARIANT_LINE.matches(it) || TABLE_ROW.matches(it) || it.startsWith(SCAN_ADVERT) }
                .let { lines -> lines.filterIndexed { i, line -> i == 0 || line != lines[i - 1] } }
        if (kept.size <= MAX_LINES) return kept.joinToString("\n")
        return kept.take(MAX_LINES).joinToString("\n") + "\n[truncated: ${kept.size - MAX_LINES} more lines]"
    }

    companion object : KLogging() {
        const val TOOL_NAME = "gradle_dependency_insight"
        private const val DEFAULT_CONFIGURATION = "runtimeClasspath"
        private const val MAX_LINES = 60
        private const val BLANK_DEPENDENCY = "'dependency' must not be blank."
        private const val SCAN_ADVERT = "A web-based, searchable dependency report"
        private val VARIANT_LINE = Regex("""^\s*Variant .*:$""")
        private val TABLE_ROW = Regex("""^\s*\|.*""")
    }
}
