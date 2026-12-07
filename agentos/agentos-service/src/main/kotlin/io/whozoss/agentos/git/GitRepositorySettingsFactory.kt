package io.whozoss.agentos.git

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.git.core.GitRefNames
import io.whozoss.agentos.git.core.GitRemoteUrlValidator
import io.whozoss.agentos.git.core.InvalidGitRemoteException
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.util.trimmedTextOrNull
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Turns a `GIT_REPOSITORY` configuration row into a validated [GitRepositorySettings].
 *
 * Saving validates the remote URL as well as the stored shape. Reading a saved association may
 * skip DNS and transport validation: the runner repeats those checks before actual network I/O.
 */
@Component
class GitRepositorySettingsFactory(
    private val urlValidator: GitRemoteUrlValidator,
) {
    /**
     * @throws BadRequestException when the row is not a usable namespace Git association.
     */
    fun fromConfig(
        config: IntegrationConfig,
        validateRemote: Boolean = true,
    ): GitRepositorySettings {
        val namespaceId =
            config.namespaceId
                ?: throw BadRequestException("A ${GitRepositoryIntegration.TYPE} configuration must be namespace-scoped")
        if (config.userId != null) {
            throw BadRequestException(
                "A ${GitRepositoryIntegration.TYPE} configuration must be namespace-shared, not scoped to a user",
            )
        }

        val parameters =
            config.parameters
                ?: throw BadRequestException("A ${GitRepositoryIntegration.TYPE} configuration requires parameters")

        val repositoryUrl =
            parameters.trimmedTextOrNull(GitRepositoryIntegration.PARAM_REPOSITORY_URL)
                ?: throw BadRequestException("'${GitRepositoryIntegration.PARAM_REPOSITORY_URL}' is required")
        if (validateRemote) {
            try {
                urlValidator.validate(repositoryUrl)
            } catch (e: InvalidGitRemoteException) {
                throw BadRequestException(e.message ?: "The repository URL is not allowed")
            }
        }

        val mainBranch =
            parameters.trimmedTextOrNull(GitRepositoryIntegration.PARAM_MAIN_BRANCH)
                ?: GitRepositoryIntegration.DEFAULT_MAIN_BRANCH
        if (!GitRefNames.isValidBranchName(mainBranch)) {
            throw BadRequestException("'$mainBranch' is not a valid branch name")
        }

        val serviceAuthSettingName =
            parameters.trimmedTextOrNull(GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_NAME)
        // The name wins over a legacy id left in the same row: saving by name drops the id.
        val serviceAuthSettingId =
            when (serviceAuthSettingName) {
                null -> {
                    legacyServiceAuthSettingId(parameters)
                }

                else -> {
                    validateAuthSettingName(serviceAuthSettingName)
                    null
                }
            }

        val setupCommand = parameters.trimmedTextOrNull(GitRepositoryIntegration.PARAM_SETUP_COMMAND)
        if (setupCommand != null && setupCommand.length > MAX_SETUP_COMMAND_LENGTH) {
            throw BadRequestException("'${GitRepositoryIntegration.PARAM_SETUP_COMMAND}' exceeds $MAX_SETUP_COMMAND_LENGTH characters")
        }

        val gitRootPath = locationExpression(parameters, GitRepositoryIntegration.PARAM_GIT_ROOT_PATH)
        val worktreesPath = locationExpression(parameters, GitRepositoryIntegration.PARAM_WORKTREES_PATH)

        return GitRepositorySettings(
            configId = config.id,
            namespaceId = namespaceId,
            repositoryUrl = repositoryUrl,
            mainBranch = mainBranch,
            serviceAuthSettingId = serviceAuthSettingId,
            serviceAuthSettingName = serviceAuthSettingName,
            autoWorktreeForRootCases = GitRepositoryIntegration.autoWorktree(parameters),
            setupCommand = setupCommand,
            gitRootPath = gitRootPath,
            worktreesPath = worktreesPath,
        )
    }

    /**
     * The path expression stored under [name], trimmed, or null when absent or blank.
     *
     * Shape only: a length limit and no control characters. Whether it resolves to a usable directory
     * depends on the namespace and on the host's filesystem, so it is checked on save by
     * [GitWorkspaceLocationValidator] and never when an association is read, like the remote URL.
     */
    private fun locationExpression(
        parameters: JsonNode,
        name: String,
    ): String? {
        val expression = parameters.trimmedTextOrNull(name)
        if (expression != null && expression.length > MAX_PATH_EXPRESSION_LENGTH) {
            throw BadRequestException("'$name' exceeds $MAX_PATH_EXPRESSION_LENGTH characters")
        }
        if (expression != null && expression.any(Character::isISOControl)) {
            throw BadRequestException("'$name' must not contain control characters")
        }
        return expression
    }

    private fun validateAuthSettingName(name: String) {
        if (name.length > MAX_AUTH_SETTING_NAME_LENGTH) {
            throw BadRequestException(
                "'${GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_NAME}' exceeds $MAX_AUTH_SETTING_NAME_LENGTH characters",
            )
        }
        if (name.any(Character::isISOControl)) {
            throw BadRequestException(
                "'${GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_NAME}' must not contain control characters",
            )
        }
    }

    /** The legacy reference: a UUID, required when the association does not name its setting. */
    private fun legacyServiceAuthSettingId(parameters: JsonNode): UUID {
        val raw =
            parameters.trimmedTextOrNull(GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_ID)
                ?: throw BadRequestException(
                    "'${GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_NAME}' is required: the auth setting " +
                        "used for the association's Git operations",
                )
        return try {
            UUID.fromString(raw)
        } catch (e: IllegalArgumentException) {
            throw BadRequestException(
                "'${GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_ID}' must be the UUID of an auth setting; " +
                    "use '${GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_NAME}' to reference one by name (${e.message})",
            )
        }
    }

    companion object {
        /** Longest accepted auth setting name. */
        const val MAX_AUTH_SETTING_NAME_LENGTH: Int = 255

        /** Keeps an accidental paste (or a whole script) out of a configuration field. */
        const val MAX_SETUP_COMMAND_LENGTH: Int = 4_000

        /** Longest accepted `gitRootPath` or `worktreesPath` expression. */
        const val MAX_PATH_EXPRESSION_LENGTH: Int = 1_024
    }
}
