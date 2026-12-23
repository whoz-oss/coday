package io.whozoss.agentos.plugins.gradle

import tools.jackson.databind.JsonNode
import java.io.File
import java.io.IOException
import java.nio.file.Path

/**
 * Configuration of the GRADLE integration.
 *
 * @property projectDirectory Absolute path of the project (the repository or workspace root). Nothing outside it is
 *   ever run by the tools.
 * @property gradlewDirectory Directory that contains `gradlew`, relative to [projectDirectory] or absolute, and inside
 *   it. Null means [projectDirectory] itself.
 * @property javaHome Absolute path of the JDK Gradle runs on, passed as `JAVA_HOME`. Null leaves the environment of
 *   the AgentOS service as it is.
 * @property inheritEnvironment Names of the variables of the AgentOS service environment to pass to Gradle on top of
 *   the default set (see [GradleRunner.isInheritedVariable]). Empty by default: a build sees no secret of the service.
 * @property worktreesDirectory Opt-in to building Git worktrees of the project: the directory that holds them, one
 *   direct subdirectory per worktree, relative to [projectDirectory] or absolute, strictly inside it. Null (the
 *   default) turns the feature off: the tools take no `worktree` and only ever build the project itself.
 */
data class GradleIntegrationConfig(
    val projectDirectory: String,
    val gradlewDirectory: String? = null,
    val javaHome: String? = null,
    val inheritEnvironment: Set<String> = emptySet(),
    val worktreesDirectory: String? = null,
) {
    /** The directory that contains `gradlew`: [gradlewDirectory] resolved against [projectDirectory], else [projectDirectory]. */
    val gradleDirectory: File
        get() = GradleConfigParser.resolveGradlewDirectory(projectDirectory, gradlewDirectory)

    /** The directory that holds the worktrees: [worktreesDirectory] resolved against [projectDirectory], null when the feature is off. */
    val worktreesDirectoryFile: File?
        get() = worktreesDirectory?.let { GradleConfigParser.resolveDirectory(projectDirectory, it) }
}

/**
 * Parses and validates a [JsonNode] config into a [GradleIntegrationConfig].
 *
 * Validation rules:
 * - `projectDirectory` must be present, non-blank, and an absolute path.
 * - `gradlewDirectory` is optional (absent, JSON null and blank all mean unset); when set it is resolved against
 *   `projectDirectory` and the result must be inside it (no `..` that climbs out, no absolute path elsewhere).
 * - `worktreesDirectory` is optional (absent, JSON null and blank all mean unset: the feature is off); when set it is
 *   resolved against `projectDirectory` and the result must be strictly inside it, both lexically and once symbolic
 *   links are resolved. It does not have to exist yet.
 * - `javaHome` is optional (absent, JSON null and blank all mean unset); when set it must be an absolute path.
 * - `inheritEnvironment` is optional; when set it must be an array of valid environment variable names.
 *
 * Throws [IllegalArgumentException] with a descriptive message on any violation.
 */
object GradleConfigParser {
    private val ENV_NAME = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    fun parse(config: JsonNode): GradleIntegrationConfig {
        val projectDirectory =
            config
                .get("projectDirectory")
                ?.takeIf { !it.isNull }
                ?.asString()
                ?.trim()
        require(!projectDirectory.isNullOrBlank()) {
            "GRADLE integration config: 'projectDirectory' is required and must not be blank"
        }
        require(File(projectDirectory).isAbsolute) {
            "GRADLE integration config: 'projectDirectory' must be an absolute path, got: $projectDirectory"
        }
        val gradlewDirectory =
            config
                .get("gradlewDirectory")
                ?.takeIf { !it.isNull }
                ?.asString()
                ?.trim()
                ?.takeIf { it.isNotBlank() }
        if (gradlewDirectory != null) {
            val project = File(projectDirectory).toPath().normalize()
            require(resolveGradlewDirectory(projectDirectory, gradlewDirectory).toPath().startsWith(project)) {
                "GRADLE integration config: 'gradlewDirectory' must be inside 'projectDirectory' ($projectDirectory), " +
                    "got: $gradlewDirectory"
            }
        }
        val worktreesDirectory =
            config
                .get("worktreesDirectory")
                ?.takeIf { !it.isNull }
                ?.asText()
                ?.trim()
                ?.takeIf { it.isNotBlank() }
        require(worktreesDirectory == null || isStrictlyInsideProject(projectDirectory, worktreesDirectory)) {
            "GRADLE integration config: 'worktreesDirectory' must be inside 'projectDirectory' ($projectDirectory), " +
                "not the project directory itself and not through a symbolic link that leaves it, got: $worktreesDirectory"
        }
        val javaHome =
            config
                .get("javaHome")
                ?.takeIf { !it.isNull }
                ?.asString()
                ?.trim()
                ?.takeIf { it.isNotBlank() }
        require(javaHome == null || File(javaHome).isAbsolute) {
            "GRADLE integration config: 'javaHome' must be an absolute path, got: $javaHome"
        }
        return GradleIntegrationConfig(
            projectDirectory = projectDirectory,
            gradlewDirectory = gradlewDirectory,
            javaHome = javaHome,
            inheritEnvironment = parseInheritEnvironment(config.get("inheritEnvironment")),
            worktreesDirectory = worktreesDirectory,
        )
    }

    /** [gradlewDirectory] resolved against [projectDirectory] and normalized, or [projectDirectory] itself when null. */
    internal fun resolveGradlewDirectory(
        projectDirectory: String,
        gradlewDirectory: String?,
    ): File = resolveDirectory(projectDirectory, gradlewDirectory)

    /** [directory] resolved against [projectDirectory] and normalized, or [projectDirectory] itself when null or blank. */
    internal fun resolveDirectory(
        projectDirectory: String,
        directory: String?,
    ): File {
        val project = File(projectDirectory).toPath().normalize()
        val given = directory?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            given == null -> project.toFile()
            File(given).isAbsolute -> File(given).toPath().normalize().toFile()
            else -> project.resolve(given).normalize().toFile()
        }
    }

    /**
     * True when [directory] resolves to a place strictly under [projectDirectory], by its normalized path and by its
     * canonical path (symbolic links resolved, also in the part that exists when the directory does not yet).
     */
    private fun isStrictlyInsideProject(
        projectDirectory: String,
        directory: String,
    ): Boolean {
        val lexicalProject = File(projectDirectory).toPath().normalize()
        val lexicalDirectory = resolveDirectory(projectDirectory, directory).toPath()
        val canonicalProject = canonicalPathOrNull(File(projectDirectory))
        val canonicalDirectory = canonicalPathOrNull(resolveDirectory(projectDirectory, directory))
        return lexicalDirectory.startsWith(lexicalProject) &&
            lexicalDirectory != lexicalProject &&
            canonicalProject != null &&
            canonicalDirectory != null &&
            canonicalDirectory.startsWith(canonicalProject) &&
            canonicalDirectory != canonicalProject
    }

    private fun canonicalPathOrNull(file: File): Path? =
        try {
            file.canonicalFile.toPath()
        } catch (e: IOException) {
            null
        }

    private fun parseInheritEnvironment(node: JsonNode?): Set<String> {
        val array = node?.takeIf { !it.isNull }
        require(array == null || array.isArray) {
            "GRADLE integration config: 'inheritEnvironment' must be an array of variable names"
        }
        val names =
            array
                ?.asArray()
                ?.toList()
                ?.map { it.asString().trim() }
                ?.filter { it.isNotBlank() }
                ?.toSet()
                .orEmpty()
        names.forEach { name ->
            require(ENV_NAME.matches(name)) {
                "GRADLE integration config: 'inheritEnvironment' has an invalid variable name: '$name'"
            }
        }
        return names
    }
}
