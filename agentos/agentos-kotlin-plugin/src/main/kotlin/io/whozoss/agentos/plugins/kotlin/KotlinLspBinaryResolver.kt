package io.whozoss.agentos.plugins.kotlin

import java.nio.file.Files
import java.nio.file.Path

/**
 * Environment variable naming the Kotlin LSP server binary, so that it can live outside the project: the binary weighs
 * over 1 GB.
 */
internal const val ENV_SERVER_BINARY = "AGENTOS_KOTLIN_LSP_BINARY"

private const val BINARY_RELATIVE = "server/bin/intellij-server"

/**
 * Finds the Kotlin LSP server binary, first match wins:
 * 1. the environment variable [ENV_SERVER_BINARY] of the service;
 * 2. the user install `~/kotlin-lsp`.
 *
 * The service executes the binary with its own rights, so it is chosen by whoever operates the service and never by an
 * integration config, which a namespace administrator can write (the binary is deliberately not an integration
 * parameter). No default location lies inside the project: an agent able to write there could otherwise have the
 * service run its file.
 *
 * The environment variable is explicit: when set but unusable, resolution fails rather than silently using another
 * binary. Depends on nothing but its inputs (no class location, no real file system), so it is testable as is.
 */
internal class KotlinLspBinaryResolver(
    private val env: (String) -> String? = System::getenv,
    private val userHome: String = System.getProperty("user.home"),
    private val isExecutable: (Path) -> Boolean = Files::isExecutable,
) {
    /**
     * The binary to start.
     *
     * @throws IllegalStateException when the environment variable names an unusable binary, or when nothing is found
     */
    fun resolve(): Path {
        val fromEnvironment = env(ENV_SERVER_BINARY)?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val userInstall = Path.of(userHome, "kotlin-lsp", BINARY_RELATIVE)
        return when {
            fromEnvironment != null -> {
                usable(path = fromEnvironment, origin = "environment variable $ENV_SERVER_BINARY")
            }

            isExecutable(userInstall) -> {
                userInstall
            }

            else -> {
                error(
                    "Kotlin LSP binary not found. Tried: $userInstall. " +
                        "Set the environment variable $ENV_SERVER_BINARY of the AgentOS service, or install it at $userInstall.",
                )
            }
        }
    }

    private fun usable(
        path: Path,
        origin: String,
    ): Path =
        path.also {
            check(isExecutable(it)) { "Kotlin LSP binary from $origin is missing or not executable: $it" }
        }
}
