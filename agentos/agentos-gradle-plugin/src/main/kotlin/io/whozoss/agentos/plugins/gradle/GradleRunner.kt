package io.whozoss.agentos.plugins.gradle

import java.io.File
import java.io.IOException
import kotlin.time.Duration

/**
 * Shared Gradle process launcher used by all Gradle tools.
 *
 * Handles:
 * - `gradlew` resolution: the one that sits in [gradleDir], the `gradlewDirectory` of the integration (the project
 *   directory itself when it has none). Nothing is searched elsewhere and the agent cannot name another location.
 * - the Gradle specifics of a launch: a minimal environment (see [isInheritedVariable]), optional JAVA_HOME,
 *   bounded output, `--quiet` noise filtering
 * - the hint to give when a run that targeted no module fails on a composite build ([compositeBuildHint])
 * - the opt-in build of a Git worktree of the project ([forWorktree]): the agent only names a direct subdirectory of
 *   the `worktreesDirectory` of the integration, and gets a runner re-rooted on it that reuses every rule above
 *
 * Timeout, process tree kill (also on interruption) and bounded output drain are done by [ProcessLauncher],
 * shared with every tool of the plugin that launches a process.
 *
 * [run] is safe to call from any thread: each call owns its process.
 */
class GradleRunner(
    /** Root of the project: nothing outside it is ever run. File paths given by the agent are relative to it. */
    val projectDir: File,
    /** Max time to wait for the stdout drain to finish once the process exited or was killed. */
    private val drainGrace: Duration = ProcessSpec.DEFAULT_DRAIN_GRACE,
    /**
     * JDK Gradle runs on, passed as `JAVA_HOME`. Null leaves the `JAVA_HOME` of the service as it is (it is one of
     * the inherited variables), else the `java` found on its `PATH`.
     */
    private val javaHome: String? = null,
    /**
     * Names of the variables of the service environment to pass to Gradle on top of the default set. Everything
     * else is hidden from the build: the environment of the service holds secrets (LLM keys, tokens) that a build
     * and the tests it runs must not see.
     */
    private val inheritedEnvironment: Set<String> = emptySet(),
    /** The directory that contains `gradlew`, inside [projectDir]. Null means [projectDir] itself. */
    gradlewDirectory: File? = null,
    /**
     * The `worktreesDirectory` of the integration, which holds the Git worktrees of the project, one direct
     * subdirectory each. Null (the default) turns [forWorktree] off. A runner derived by [forWorktree] has none.
     */
    private val worktreesDirectory: File? = null,
) {
    /** The directory that contains `gradlew`, where the Gradle build starts. */
    val gradleDir: File = gradlewDirectory ?: projectDir

    /** True when the integration allows building a worktree: the tools then offer their `worktree` parameter. */
    val worktreesEnabled: Boolean = worktreesDirectory != null

    /**
     * A runner re-rooted on the Git worktree named [name], so that everything else (`gradlew` resolution, module
     * detection, relative file paths, test reports, environment, JDK) applies to the worktree unchanged.
     *
     * [name] is never a path: it must be one plain directory name (`[A-Za-z0-9][A-Za-z0-9._-]*`, no `..`) of a direct
     * subdirectory of the `worktreesDirectory`. That directory must itself be inside [projectDir], the worktree must
     * be a directory that stays under it once symbolic links are resolved, and it must hold a `.git` entry (file or
     * directory), so a random directory is not taken for a worktree. The derived runner runs the `gradlew` found in
     * the same place relative to the worktree as [gradleDir] is relative to [projectDir], and refuses any `gradlew`
     * that resolves outside the worktree.
     *
     * @param name the name of the worktree directory, e.g. `pagination` (a branch `feature/x/issue-1` has its worktree
     * directory named `feature-x-issue-1`).
     * @throws WorktreeResolutionException when the feature is off or the worktree cannot be used. The message says why
     * and is meant for the agent.
     */
    fun forWorktree(name: String): GradleRunner {
        val worktreesRoot = worktreesDirectory ?: throw WorktreeResolutionException(WORKTREES_NOT_ENABLED)
        if (!isPlainWorktreeName(name)) {
            throw WorktreeResolutionException(
                "Invalid worktree name '$name': give the name of one directory of the worktrees directory, " +
                    "made of letters, digits, '.', '_' and '-', starting with a letter or a digit, never a path.",
            )
        }
        if (!worktreesRoot.isDirectory) {
            throw WorktreeResolutionException(
                "The worktreesDirectory '$worktreesRoot' does not exist: there is no worktree to build. " +
                    "This is a configuration issue, not something to retry.",
            )
        }
        if (!isStrictlyUnder(child = worktreesRoot, parent = projectDir)) {
            throw WorktreeResolutionException(
                "The worktreesDirectory '$worktreesRoot' resolves outside the project directory '$projectDir': refused.",
            )
        }
        val worktreeRoot = File(worktreesRoot, name)
        when {
            !worktreeRoot.exists() -> {
                throw WorktreeResolutionException(
                    "Worktree '$name' not found in the worktreesDirectory '$worktreesRoot'. ${availableWorktrees(worktreesRoot)}",
                )
            }

            !worktreeRoot.isDirectory -> {
                throw WorktreeResolutionException("'$name' in the worktreesDirectory '$worktreesRoot' is not a directory: refused.")
            }

            !isStrictlyUnder(child = worktreeRoot, parent = worktreesRoot) -> {
                throw WorktreeResolutionException(
                    "Worktree '$name' resolves outside the worktreesDirectory '$worktreesRoot': refused.",
                )
            }

            !File(worktreeRoot, GIT_ENTRY).exists() -> {
                throw WorktreeResolutionException(
                    "'$name' in the worktreesDirectory '$worktreesRoot' is not a Git worktree: it has no $GIT_ENTRY entry.",
                )
            }
        }
        return GradleRunner(
            projectDir = worktreeRoot,
            drainGrace = drainGrace,
            javaHome = javaHome,
            inheritedEnvironment = inheritedEnvironment,
            gradlewDirectory = gradlewDirectoryIn(worktreeRoot),
        )
    }

    /** [gradleDir] moved from [projectDir] to [worktreeRoot]: same relative path, so `backend` stays `backend`. */
    private fun gradlewDirectoryIn(worktreeRoot: File): File {
        val projectPath = projectDir.absoluteFile.toPath().normalize()
        val gradlePath = gradleDir.absoluteFile.toPath().normalize()
        if (!gradlePath.startsWith(projectPath)) {
            throw WorktreeResolutionException(
                "'gradlewDirectory' ('$gradleDir') resolves outside the project directory '$projectDir': refused.",
            )
        }
        return worktreeRoot.toPath().resolve(projectPath.relativize(gradlePath)).toFile()
    }

    /** The worktrees that exist, to tell the agent what it can ask for. Bounded, since the directory is not ours. */
    private fun availableWorktrees(worktreesRoot: File): String {
        val names =
            worktreesRoot
                .listFiles { f -> f.isDirectory && File(f, GIT_ENTRY).exists() && isPlainWorktreeName(f.name) }
                .orEmpty()
                .map { it.name }
                .sorted()
        return when {
            names.isEmpty() -> {
                "There is no worktree there."
            }

            else -> {
                "Available worktrees: ${names.take(MAX_LISTED_WORKTREES).joinToString(", ")}" +
                    (if (names.size > MAX_LISTED_WORKTREES) ", ... (${names.size - MAX_LISTED_WORKTREES} more)" else "") + "."
            }
        }
    }

    /** True when [child] is under [parent] and not [parent] itself, both with symbolic links resolved. */
    private fun isStrictlyUnder(
        child: File,
        parent: File,
    ): Boolean =
        try {
            val canonicalChild = child.canonicalFile.toPath()
            val canonicalParent = parent.canonicalFile.toPath()
            canonicalChild.startsWith(canonicalParent) && canonicalChild != canonicalParent
        } catch (e: IOException) {
            false
        }

    /**
     * Resolves the `gradlew` executable: the file named `gradlew` in [gradleDir]. Both the directory and the file must
     * be inside [projectDir] once symbolic links are resolved, so the plugin never runs an executable that lives
     * elsewhere on the machine.
     *
     * @throws GradlewNotFoundException when there is none or it resolves outside [projectDir]. The message points at
     * the `gradlewDirectory` of the integration and lists the direct subdirectories of [projectDir] that hold one.
     */
    fun resolveGradlew(): String {
        val dir = gradleDir.absoluteFile.normalize()
        if (!isInsideProject(dir)) {
            throw GradlewNotFoundException(
                "'gradlewDirectory' ('$gradleDir') resolves outside the project directory '$projectDir': refused.",
            )
        }
        val gradlew = File(dir, GRADLEW)
        if (!gradlew.isFile) throw GradlewNotFoundException(notFoundMessage())
        if (!isInsideProject(gradlew)) {
            throw GradlewNotFoundException(
                "The gradlew of '$gradleDir' resolves outside the project directory '$projectDir': refused.",
            )
        }
        return gradlew.path
    }

    /** True when [file], once symbolic links are resolved, is [projectDir] or lies under it. */
    private fun isInsideProject(file: File): Boolean =
        try {
            file.canonicalFile.toPath().startsWith(projectDir.canonicalFile.toPath())
        } catch (e: IOException) {
            false
        }

    /** Directory the Gradle process runs in for [gradlew]: the one that contains it, where the build starts. */
    fun workDirFor(gradlew: String): File = File(gradlew).absoluteFile.parentFile ?: projectDir

    private fun notFoundMessage(): String {
        val base = "gradlew not found in '$gradleDir'. "
        val candidates =
            projectDir
                .listFiles { f -> f.isDirectory && !f.name.startsWith(".") }
                .orEmpty()
                .filter { File(it, GRADLEW).isFile }
                .map { it.absolutePath }
                .sorted()
        val where =
            if (candidates.isEmpty()) {
                "None in the direct subdirectories of '$projectDir' either. "
            } else {
                "Found in subdirectories of '$projectDir': ${candidates.joinToString(", ")}. "
            }
        return base + where +
            "Set 'gradlewDirectory' in the GRADLE integration to the directory that contains gradlew " +
            "(relative to 'projectDirectory'). This is a configuration issue, not something to retry."
    }

    /**
     * Names (directory names) of the builds that the `settings.gradle(.kts)` of the directory [from] includes with
     * `includeBuild(...)`. Commented lines are ignored. Only [from] is read, never its parents. Empty when there is
     * no settings file there or no included build.
     */
    fun includedBuilds(from: File): List<String> {
        val settings =
            SETTINGS_FILES.map { name -> File(from.absoluteFile, name) }.firstOrNull { it.isFile }
                ?: return emptyList()
        val text =
            try {
                settings.readLines().filterNot { it.trim().startsWith("//") }.joinToString("\n")
            } catch (e: IOException) {
                return emptyList()
            }
        return INCLUDE_BUILD
            .findAll(text)
            .map { File(it.groupValues[1]).name }
            .distinct()
            .toList()
    }

    /**
     * Hint to append to a run that failed because Gradle could not find the task or project asked for, when the run
     * targeted no module ([targetsModule] false) while the build includes other builds: a task run without a module
     * may target the root build only, so the agent must name the module. A plain compile or test failure gets no
     * hint: the module is not the problem.
     * Null when the run succeeded, targeted a module, did not fail on a missing task or project (see [output]), or
     * the build includes nothing.
     */
    fun compositeBuildHint(
        exitCode: Int,
        targetsModule: Boolean,
        gradlew: String,
        output: String,
    ): String? {
        if (exitCode == 0 || targetsModule || !TASK_NOT_FOUND.containsMatchIn(output)) return null
        val included = includedBuilds(workDirFor(gradlew))
        if (included.isEmpty()) return null
        return "Note: this build includes other builds (${included.joinToString(", ")}). " +
            "A task run without 'subproject' may target the root build only, not the included ones: " +
            "retry with 'subproject' set to the one to target (e.g. '${included.first()}')."
    }

    /**
     * Launches [command] inside [workDir] (default [gradleDir]), merging stderr into stdout.
     *
     * The process gets the variables [isInheritedVariable] lets through, then `JAVA_HOME` when a JDK is configured,
     * then [extraEnv] on top.
     *
     * Timeout, kill and interruption behave as in [ProcessLauncher.run]. The output is bounded to
     * [MAX_OUTPUT_CHARS]: its beginning and its end are kept, a marker tells how many chars were omitted between.
     *
     * @param timeout no default: every caller states how long the build may run.
     * @throws InterruptedException when the calling thread is interrupted while waiting.
     * @return [RunResult] — raw stdout+stderr text, exit code, whether process finished before timeout.
     */
    fun run(
        command: List<String>,
        timeout: Duration,
        extraEnv: Map<String, String> = emptyMap(),
        workDir: File = gradleDir,
    ): RunResult {
        val env: Map<String, String> =
            buildMap {
                if (javaHome != null) put("JAVA_HOME", javaHome)
                putAll(extraEnv)
            }
        val result =
            ProcessLauncher.run(
                ProcessSpec(
                    command = command,
                    timeout = timeout,
                    workDir = workDir,
                    env = env,
                    maxOutputChars = MAX_OUTPUT_CHARS,
                    drainGrace = drainGrace,
                    inheritEnvironment = { name -> isInheritedVariable(name, inheritedEnvironment) },
                    label = "gradle",
                ),
            )
        return RunResult(
            rawOutput = result.output.filterJvmNoise(),
            exitCode = result.exitCode,
            timedOut = result.timedOut,
        )
    }

    data class RunResult(
        val rawOutput: String,
        val exitCode: Int,
        /** true when the process was killed because it exceeded the timeout */
        val timedOut: Boolean,
    )

    companion object {
        /**
         * Max chars of Gradle output kept (beginning and end): roomy for a compile failure or a test log, and far
         * below the agent context. The test results themselves come from the XML reports, not from this output.
         */
        const val MAX_OUTPUT_CHARS = 200_000

        private const val GRADLEW = "gradlew"

        private const val GIT_ENTRY = ".git"

        private const val MAX_LISTED_WORKTREES = 20

        /** What the agent is told when it names a worktree but the integration did not opt in. */
        const val WORKTREES_NOT_ENABLED =
            "worktrees are not enabled in this GRADLE integration: set worktreesDirectory"

        /** One plain directory name: no separator, no leading dot or dash, so never a path nor a hidden entry. */
        private val WORKTREE_NAME = Regex("""[A-Za-z0-9][A-Za-z0-9._-]*""")

        private fun isPlainWorktreeName(name: String): Boolean = WORKTREE_NAME.matches(name) && !name.contains("..")

        private val SETTINGS_FILES = listOf("settings.gradle.kts", "settings.gradle")

        /** `includeBuild("x")` (Kotlin DSL) and `includeBuild 'x'` / `includeBuild('x')` (Groovy DSL). */
        private val INCLUDE_BUILD = Regex("""includeBuild\s*\(?\s*["']([^"']+)["']""")

        /**
         * What Gradle says when the task or the project of a selector does not exist: `Task 'x' not found in root
         * project 'y'`, `Project 'x' not found in root project 'y'`, `Cannot locate tasks that match ':x:test'...`.
         */
        private val TASK_NOT_FOUND = Regex("""(?:Task|Project) '[^']*' not found in|Cannot locate tasks that match""")

        /**
         * Variables of the service environment that Gradle gets by default: what a build needs to start and to reach
         * its dependencies (path, home, JDK, locale, proxies, certificates, Gradle's own settings). Every secret of
         * the service (LLM keys, tokens, database settings) is left out. A proxy variable may carry credentials in
         * its URL: it is the one default that can.
         */
        private val INHERITED_NAMES =
            setOf(
                "PATH",
                "HOME",
                "USER",
                "LOGNAME",
                "SHELL",
                "TMPDIR",
                "TMP",
                "TEMP",
                "TZ",
                "LANG",
                "LANGUAGE",
                "TERM",
                "JAVA_HOME",
                "HTTP_PROXY",
                "HTTPS_PROXY",
                "NO_PROXY",
                "ALL_PROXY",
                "http_proxy",
                "https_proxy",
                "no_proxy",
                "all_proxy",
                "SSL_CERT_FILE",
                "SSL_CERT_DIR",
                "GRADLE_USER_HOME",
                "GRADLE_OPTS",
                "GRADLE_RO_DEP_CACHE",
            )

        /** Locale variables (`LC_ALL`, `LC_CTYPE`...). */
        private const val LOCALE_PREFIX = "LC_"

        /**
         * True when the variable [name] of the service environment reaches Gradle: it is in the default set, it is a
         * locale variable, or the integration lists it in [extra].
         */
        internal fun isInheritedVariable(
            name: String,
            extra: Set<String> = emptySet(),
        ): Boolean = name in INHERITED_NAMES || name.startsWith(LOCALE_PREFIX) || name in extra

        /** Single source of truth for how the agent must name a subproject, shared by all Gradle tools. */
        const val SUBPROJECT_NAME_HINT =
            "Gradle project path of the module, without the leading ':': 'cli' for a top-level module, " +
                "'feature:core' for a nested module (folder 'feature/core' by default). " +
                "In a composite build (includeBuild), an included build is addressed by its name, e.g. 'agentos-service'."
    }
}

/**
 * Raised by [GradleRunner.resolveGradlew] when no usable `gradlew` is found.
 * The message tells that it is a configuration issue: the agent cannot fix it by retrying.
 */
class GradlewNotFoundException(
    message: String,
) : RuntimeException(message)

/**
 * Raised by [GradleRunner.forWorktree] when the worktree asked for cannot be used: the feature is off, the name is not
 * a plain directory name, or the directory is missing, escapes the worktrees directory or is not a Git worktree.
 * The message is written for the agent.
 */
class WorktreeResolutionException(
    message: String,
) : RuntimeException(message)
