package io.whozoss.agentos.git.core

import io.whozoss.agentos.sdk.logging.cutForLog
import io.whozoss.agentos.sdk.logging.errorSafe
import io.whozoss.agentos.sdk.logging.warnSafe
import mu.KLogging
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.concurrent.TimeoutException

/**
 * Runs git server-side under an execution contract the repository contents cannot influence.
 *
 * ## Why this exists
 *
 * Every worktree of a managed clone shares one git directory: its `config`, its `hooks/` and the
 * per-worktree `gitdir` pointers all live in the same place, and an agent — which runs unsandboxed
 * by design — can write there. Running a bare `git -C <worktree> …` from the service therefore
 * means running with attacker-influenced configuration: a `hooks/reference-transaction` script
 * planted in the common directory executes under the **service account** on the next `fetch`, a
 * `credential.helper` entry captures the push token, and a rewritten `.git` pointer file makes a
 * cleanup inspection report a *different* worktree's state — which is how a destructive
 * `worktree remove --force` ends up deleting unpushed work.
 *
 * This runner closes those paths by construction. Every invocation:
 * - **clears the environment** before adding a minimal allow-list, so `AGENTOS_ENCRYPTION_KEY`,
 *   provider API keys and any other service secret are absent from git and from anything git spawns;
 * - **neutralises hooks** (`core.hooksPath` points at an empty directory), **credential helpers**
 *   (`credential.helper=` resets the list), the filesystem monitor, the pager and the editor,
 *   all through `-c` options, which outrank repository configuration;
 * - **disarms signing and signature verification programs**: `gpg.program`, `gpg.ssh.program` and
 *   `gpg.x509.program` point at a private file that cannot be executed, and `merge.verifySignatures`,
 *   `commit.gpgSign` and `tag.gpgSign` are off, so no program named by the repository configuration runs;
 * - **restricts transports** to [GitExecutionProperties.allowedRemoteProtocols], which also
 *   disarms `ext::` command execution and `url.<base>.insteadOf` rewrites to exotic schemes;
 * - **isolates network commands** in a temporary Git directory that never reads shared local
 *   configuration; fetch and push publish their ref only after credentials have left the process;
 * - **ignores global and system configuration** (`GIT_CONFIG_GLOBAL` / `GIT_CONFIG_SYSTEM`);
 * - **pins the repository** with explicit `--git-dir` / `--work-tree` from [GitInvocation], so the
 *   worktree's own `.git` pointer file is never an authority.
 *
 * The runner is POSIX only: its askpass helper is a `/bin/sh` script and its support directory
 * relies on POSIX permissions. AgentOS runs it on Linux (the service image) or macOS.
 *
 * ## Residual risk, stated plainly
 *
 * This runner protects *server-side* git from repository configuration. It does not sandbox the
 * agent: a BASH tool still runs as the same OS user and can read and write shared files directly.
 * [assertNoHostileLocalConfig] remains a guard for local/destructive operations; credentialed
 * network operations do not rely on that denylist. Full isolation would
 * require either one clone per case family or a sandboxed shell; both are product decisions
 * recorded in `agentos/docs/git-workspaces.md`.
 */
class GitCommandRunner(
    private val properties: GitExecutionProperties,
) {
    /**
     * Private support directory holding the empty hooks sink, a scratch HOME and the askpass
     * helper. Created on first use with owner-only permissions and kept for the JVM lifetime.
     */
    private val supportDirectory: Path by lazy { createSupportDirectory() }

    private val hooksSink: Path by lazy { supportDirectory.resolve("hooks").also { Files.createDirectories(it) } }

    private val homeSink: Path by lazy { supportDirectory.resolve("home").also { Files.createDirectories(it) } }

    /** An empty file nobody can execute: where every signing or verification program is pointed. */
    private val noGpgProgram: Path by lazy { createNonExecutableFile("no-gpg") }

    private val askpassHelper: Path by lazy { createAskpassHelper() }

    private val networkCommands: GitNetworkCommands by lazy {
        GitNetworkCommands(properties, supportDirectory, ::runProcess)
    }

    /**
     * Execute [invocation] and return its outcome. Never throws for a non-zero exit code.
     */
    fun run(invocation: GitInvocation): GitCommandResult {
        val networkCommand = ManagedNetworkCommand.of(invocation)
        return when {
            networkCommand != null -> networkCommands.run(networkCommand, invocation)
            invocation.credentials !is GitCredentials.None ->
                GitCommandResult.Failed("Credentials are only permitted for managed network commands")
            else -> runProcess(invocation)
        }
    }

    private fun runProcess(
        invocation: GitInvocation,
        extraEnvironment: Map<String, String> = emptyMap(),
    ): GitCommandResult {
        val command = buildCommand(invocation)
        val timeout = invocation.timeout ?: properties.defaultTimeout

        logger.debug { "Running: ${commandLine(command)}" }

        val builder = ProcessBuilder(command).redirectErrorStream(false)
        invocation.workingDirectory?.let { builder.directory(it.toFile()) }
        applyEnvironment(builder, invocation)
        builder.environment().putAll(extraEnvironment)

        val process =
            try {
                builder.start()
            } catch (e: IOException) {
                // The command line carries commit messages, remote URLs and paths: it is the detail, never the message.
                logger.errorSafe(e, detail = { commandLine(command) }) { "Failed to start git: ${commandSummary(invocation)}" }
                return GitCommandResult.Failed(e.message ?: e.javaClass.simpleName)
            }

        return try {
            val output = BoundedProcessOutput.await(process, timeout, properties.maxOutputChars)
            GitCommandResult.Completed(
                exitCode = output.exitCode,
                stdout = output.stdout,
                stderr = output.stderr,
                truncated = output.truncated,
            )
        } catch (e: TimeoutException) {
            logger.warnSafe(e, detail = { commandLine(command) }) { "git timed out after $timeout: ${commandSummary(invocation)}" }
            GitCommandResult.TimedOut(timeout)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            logger.debug(e) { "git was interrupted: ${commandLine(command)}" }
            GitCommandResult.Failed("Git execution was interrupted")
        } catch (e: Exception) {
            logger.errorSafe(e, detail = { commandLine(command) }) { "Failed to read git output: ${commandSummary(invocation)}" }
            GitCommandResult.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Execute [invocation] and return trimmed stdout, raising [GitCommandException] unless git
     * exited with 0.
     */
    fun runOrThrow(invocation: GitInvocation): String =
        when (val result = run(invocation)) {
            is GitCommandResult.Completed ->
                when {
                    result.truncated -> throw GitCommandException("git output was incomplete; refusing to use a truncated result")
                    result.successful -> result.stdout.trim()
                    else -> throw GitCommandException(
                        "git ${invocation.args.firstOrNull() ?: ""} failed (exit ${result.exitCode}): " +
                            result.diagnostics,
                    )
                }

            is GitCommandResult.TimedOut ->
                throw GitCommandException("git ${invocation.args.firstOrNull() ?: ""} timed out after ${result.timeout}")

            is GitCommandResult.Failed ->
                throw GitCommandException("git ${invocation.args.firstOrNull() ?: ""} could not run: ${result.message}")
        }

    /**
     * The Git binary's `major.minor`, read once, or null when `git --version` is unreadable.
     * Used by callers that rely on a feature of a recent Git.
     */
    fun version(): GitVersion? = gitVersion

    private val gitVersion: GitVersion? by lazy {
        (run(GitInvocation(args = listOf("--version"))) as? GitCommandResult.Completed)
            ?.takeIf { it.successful && !it.truncated }
            ?.let { GitVersion.parse(it.stdout) }
    }

    /**
     * Reject local settings that can execute a program during checkout or file inspection.
     * Network configuration is harmless here: credentialed commands use a private repository.
     *
     * Worktree-specific files are inspected too: once `extensions.worktreeConfig` is enabled, a
     * worktree's `config.worktree` is read by every command running in it, including service
     * status and diff. Query only relevant keys, with includes disabled; matched values are
     * compared with [ALLOWED_EXECUTABLE_CONFIG] and never copied into failure messages.
     */
    fun assertNoHostileLocalConfig(gitDir: Path) {
        val common = commonGitDirectory(gitDir)
        assertNoHostileConfigEntries(listOf("--local"), gitDir)
        worktreeConfigFiles(common).forEach { file -> assertNoHostileConfigEntries(listOf("--file", file.toString()), gitDir) }
    }

    /**
     * Reject a custom merge driver (`merge.<name>.driver`) in the repository or worktree configuration: a
     * `.gitattributes` `merge=<name>` would make `git merge` run that program with the service account.
     * Kept apart from [assertNoHostileLocalConfig] so that a repository with a merge driver keeps every other
     * Git tool; only merging is refused. Values are never copied into the failure message.
     */
    fun assertNoMergeDrivers(gitDir: Path) {
        val common = commonGitDirectory(gitDir)
        val scopes = listOf(listOf("--local")) + worktreeConfigFiles(common).map { listOf("--file", it.toString()) }
        scopes.forEach { scope ->
            val result = run(
                GitInvocation(
                    args = listOf("config") + scope + listOf("--no-includes", "-z", "--name-only", "--get-regexp", MERGE_DRIVER_PATTERN),
                    gitDir = gitDir,
                ),
            )
            when {
                result is GitCommandResult.Completed && result.exitCode == CONFIG_KEY_NOT_FOUND && !result.truncated -> Unit
                result is GitCommandResult.Completed && result.successful && !result.truncated -> throw GitCommandException(
                    "Repository configuration defines custom merge drivers. Inspect the repository configuration before retrying.",
                )
                else -> throw GitCommandException("Cannot inspect the local Git configuration; refusing to proceed")
            }
        }
    }

    private fun assertNoHostileConfigEntries(
        scope: List<String>,
        gitDir: Path,
    ) {
        val result = run(
            GitInvocation(
                args = listOf("config") + scope + listOf("--no-includes", "-z", "--get-regexp", HOSTILE_CONFIG_PATTERN),
                gitDir = gitDir,
            ),
        )
        when {
            result is GitCommandResult.Completed && result.exitCode == CONFIG_KEY_NOT_FOUND && !result.truncated -> Unit
            result is GitCommandResult.Completed && result.successful && !result.truncated &&
                configEntries(result.stdout).all { it in ALLOWED_EXECUTABLE_CONFIG } -> Unit
            result is GitCommandResult.Completed && result.successful -> throw GitCommandException(
                "Repository configuration contains executable filters, diff drivers or includes. " +
                    "Inspect the repository configuration before retrying.",
            )
            else -> throw GitCommandException("Cannot inspect the local Git configuration; refusing to proceed")
        }
    }

    /** `config -z` prints `name\nvalue\0`, or `name\0` for a key without a value. */
    private fun configEntries(output: String): List<Pair<String, String?>> =
        output.split(GitOutputFormat.NUL).filter { it.isNotEmpty() }.map { entry ->
            if (CONFIG_NAME_VALUE_SEPARATOR in entry) {
                entry.substringBefore(CONFIG_NAME_VALUE_SEPARATOR) to entry.substringAfter(CONFIG_NAME_VALUE_SEPARATOR)
            } else {
                entry to null
            }
        }

    /** A linked worktree's administrative directory names its common directory in `commondir`. */
    private fun commonGitDirectory(gitDir: Path): Path {
        val pointer = gitDir.resolve(GitLayout.COMMON_DIR_FILE)
        return if (Files.isRegularFile(pointer)) gitDir.resolve(Files.readString(pointer).trim()).normalize() else gitDir
    }

    private fun worktreeConfigFiles(common: Path): List<Path> {
        val registrations = common.resolve(GitLayout.WORKTREES_DIR)
        val linked = if (Files.isDirectory(registrations)) {
            Files.newDirectoryStream(registrations).use { entries -> entries.map { it.resolve(WORKTREE_CONFIG) } }
        } else {
            emptyList()
        }
        return (listOf(common.resolve(WORKTREE_CONFIG)) + linked).filter { Files.exists(it) }
    }

    // -------------------------------------------------------------------------
    // Command assembly
    // -------------------------------------------------------------------------

    private fun buildCommand(invocation: GitInvocation): List<String> =
        buildList {
            add(properties.binary)
            addAll(hardeningOptions())
            // Absolute, always: a relative repository path would be resolved against the child's
            // working directory, which is frequently *not* the JVM's — the exchange mount root is
            // configured relative to the JVM cwd, so the same string means two different places.
            invocation.gitDir?.let { add("--git-dir=${it.absolute()}") }
            invocation.workTree?.let { add("--work-tree=${it.absolute()}") }
            addAll(invocation.args)
        }

    private fun Path.absolute(): Path = toAbsolutePath().normalize()

    /**
     * Options that must outrank whatever the shared repository configuration says. They are passed
     * on every invocation, including read-only ones, because a poisoned `hooks/` directory fires on
     * plumbing commands too (`reference-transaction` runs on any ref update).
     */
    private fun hardeningOptions(): List<String> =
        buildList {
            addConfig("core.hooksPath", hooksSink.toString())
            addConfig("credential.helper", "")
            addConfig("core.askPass", "")
            addConfig("core.fsmonitor", "false")
            addConfig("core.pager", "cat")
            addConfig("core.editor", "true")
            // A repository could name a program to sign or to verify signatures (`commit.gpgSign`,
            // `merge.verifySignatures`, `gpg.program`, `gpg.format` with `gpg.ssh.program` or
            // `gpg.x509.program`): Git would then run it. Pointed at a file that cannot be executed, none runs.
            addConfig("gpg.program", noGpgProgram.toString())
            addConfig("gpg.ssh.program", noGpgProgram.toString())
            addConfig("gpg.x509.program", noGpgProgram.toString())
            addConfig("commit.gpgSign", "false")
            addConfig("tag.gpgSign", "false")
            addConfig("merge.verifySignatures", "false")
            addConfig("protocol.allow", "never")
            properties.allowedRemoteProtocols.forEach { addConfig("protocol.$it.allow", "always") }
            addConfig("advice.detachedHead", "false")
            addConfig("gc.auto", "0")
            // Validate exactly the configured endpoint: redirects may bypass its host policy.
            addConfig("http.followRedirects", "false")
        }

    private fun MutableList<String>.addConfig(
        key: String,
        value: String,
    ) {
        add("-c")
        add("$key=$value")
    }

    private fun applyEnvironment(
        builder: ProcessBuilder,
        invocation: GitInvocation,
    ) {
        val env = builder.environment()

        // The service environment carries AGENTOS_ENCRYPTION_KEY, provider API keys and database
        // credentials. Nothing git (or a hook that somehow survived) does should be able to read
        // them, so the child starts from an empty environment rather than an inherited one.
        env.clear()
        env.putAll(buildEnvironment(invocation))
    }

    /**
     * The complete environment handed to git: an explicit allow-list, never the inherited one.
     *
     * Exposed for tests, which assert the absence of inherited service secrets directly — a
     * property a child process cannot demonstrate once hooks and external commands are disabled.
     */
    internal fun buildEnvironment(invocation: GitInvocation): Map<String, String> =
        buildMap {
            put("PATH", System.getenv("PATH") ?: DEFAULT_PATH)
            put("HOME", homeSink.toString())
            put("LANG", "C")
            put("LC_ALL", "C")
            put("GIT_CONFIG_GLOBAL", GitOutputFormat.NULL_DEVICE)
            put("GIT_CONFIG_SYSTEM", GitOutputFormat.NULL_DEVICE)
            put("GIT_TERMINAL_PROMPT", "0")
            put("GIT_FLUSH", "1")
            // An accepted git-lfs filter must never download content with the service identity.
            // Checkouts keep pointer files; the setup command decides whether to fetch LFS objects.
            put("GIT_LFS_SKIP_SMUDGE", "1")

            // Without a pinned git-dir, stop git from discovering a repository above the directory
            // we pointed it at.
            if (invocation.gitDir == null) {
                invocation.workingDirectory?.parent?.let { put("GIT_CEILING_DIRECTORIES", it.toString()) }
            }

            when (val credentials = invocation.credentials) {
                is GitCredentials.None -> Unit
                is GitCredentials.UsernamePassword -> {
                    put("GIT_ASKPASS", askpassHelper.toString())
                    put(ASKPASS_USERNAME_VAR, credentials.username)
                    put(ASKPASS_SECRET_VAR, credentials.secret)
                }
            }
        }

    // -------------------------------------------------------------------------
    // Support files
    // -------------------------------------------------------------------------

    private fun createSupportDirectory(): Path {
        val directory = Files.createTempDirectory("agentos-git-")
        restrictToOwner(directory)
        directory.toFile().deleteOnExit()
        // A temp directory under the OS user's temp root: a path, so DEBUG only.
        logger.debug { "Git execution support directory: $directory" }
        return directory
    }

    /**
     * Write the askpass helper git calls when it needs credentials. It echoes values taken from
     * the invocation's environment, which keeps the secret out of `argv` and out of the file.
     */
    private fun createAskpassHelper(): Path {
        val script = supportDirectory.resolve("askpass.sh")
        val body =
            $$"""
            #!/bin/sh
            # Generated by AgentOS. Feeds git the credentials of the current invocation from the
            # process environment: no secret in argv, in .git/config, or in this file.
            case "$1" in
                Username*) printf '%s' "$$$ASKPASS_USERNAME_VAR" ;;
                *)         printf '%s' "$$$ASKPASS_SECRET_VAR" ;;
            esac
            """.trimIndent()
        Files.writeString(script, body + System.lineSeparator())
        makeOwnerExecutable(script)
        return script
    }

    private fun createNonExecutableFile(name: String): Path {
        val file = supportDirectory.resolve(name)
        Files.writeString(file, "")
        runCatching { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")) }
            .onFailure { logger.debug(it) { "POSIX permissions unsupported for $file; relying on default filesystem ACLs" } }
        return file
    }

    private fun restrictToOwner(path: Path) {
        runCatching {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(OWNER_ONLY))
        }.onFailure {
            logger.debug(it) { "POSIX permissions unsupported for $path; relying on default filesystem ACLs" }
        }
    }

    private fun makeOwnerExecutable(path: Path) {
        runCatching {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(OWNER_ONLY))
        }.onFailure {
            // Without the executable bit git cannot invoke the helper, so a credentialed call
            // would hang on a prompt. GIT_TERMINAL_PROMPT=0 turns that into a clean failure.
            // The path holds the OS user name: it is the detail, DEBUG only.
            logger.warnSafe(it, detail = { path }) { "Could not mark the askpass helper executable; credentialed git calls will fail fast" }
        }
    }

    /**
     * The whole command line, hardening options included, bounded for a log line: each argument is cut (a commit message
     * is the long one) and so is the line, which starts with about 400 characters of hardening options. It is NOT
     * redacted: it carries commit messages, remote URLs and paths, so it belongs to DEBUG only. Above DEBUG use
     * [commandSummary].
     */
    private fun commandLine(command: List<String>): String =
        command.joinToString(" ") { it.cutForLog(LOGGED_ARGUMENT_CHARS) }.cutForLog(LOGGED_COMMAND_CHARS)

    /**
     * What can be said of [invocation] above DEBUG: the git subcommand and the number of its arguments. The subcommand is
     * the first argument that is not an option (`-C <path>` and `-c <key=value>` take a value, which is skipped), and is
     * one of git's own names, never user content.
     */
    private fun commandSummary(invocation: GitInvocation): String {
        val args = invocation.args
        var index = 0
        while (index < args.size && args[index].startsWith("-")) {
            index += if (args[index] in OPTIONS_WITH_VALUE) 2 else 1
        }
        val subcommand = args.getOrNull(index)?.takeIf { SUBCOMMAND.matches(it) } ?: "?"
        return "git $subcommand (${args.size} args)"
    }

    companion object : KLogging() {
        private const val DEFAULT_PATH = "/usr/local/bin:/usr/bin:/bin"

        /** Bounds of a logged command line: one argument, and the whole line (hardening options included). */
        private const val LOGGED_ARGUMENT_CHARS = 200
        private const val LOGGED_COMMAND_CHARS = 2000

        /** Options taking a separate value, to skip when looking for the subcommand. */
        private val OPTIONS_WITH_VALUE = setOf("-C", "-c", "--git-dir", "--work-tree", "--namespace")

        /** A git subcommand name: letters and dashes, so that a path or a message is never taken for one. */
        private val SUBCOMMAND = Regex("[a-z][a-z-]{0,30}")
        internal const val ASKPASS_USERNAME_VAR = "AGENTOS_GIT_USERNAME"
        internal const val ASKPASS_SECRET_VAR = "AGENTOS_GIT_SECRET"

        // Hooks, fsmonitor, editor and pager are overridden on every invocation. Aliases cannot
        // replace the built-in commands used here. Credential/URL/HTTP/protocol settings are read
        // only by the isolated network context. Includes remain forbidden because they can hide
        // a filter driver; filters run even during status or non-forced worktree removal.
        private const val HOSTILE_CONFIG_PATTERN =
            "^(include\\.path|includeif\\..*\\.path|filter\\..*\\.(clean|smudge|process)|diff\\.(external|.*\\.(command|textconv)))$"

        private const val WORKTREE_CONFIG = "config.worktree"

        /** A custom merge driver: the program `git merge` runs for a path whose attributes name it. */
        private const val MERGE_DRIVER_PATTERN = "^merge\\..*\\.driver$"

        /** Read, write and execute for the service user only: the support directory holds the askpass helper. */
        private const val OWNER_ONLY = "rwx------"

        /** `git config --get-regexp` exits with 1 when no key matches, which is the clean case here. */
        private const val CONFIG_KEY_NOT_FOUND = 1

        /** Within a `git config -z` entry, a newline separates the key name from its value. */
        private const val CONFIG_NAME_VALUE_SEPARATOR = '\n'

        /**
         * Exactly what `git lfs install` writes. The program is resolved through the service PATH;
         * any other value for these keys, even one that also mentions git-lfs, stays refused.
         */
        private val ALLOWED_EXECUTABLE_CONFIG: Set<Pair<String, String?>> =
            setOf(
                "filter.lfs.clean" to "git-lfs clean -- %f",
                "filter.lfs.smudge" to "git-lfs smudge -- %f",
                "filter.lfs.process" to "git-lfs filter-process",
            )
    }
}
