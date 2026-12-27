package io.whozoss.agentos.plugins.git

/**
 * Stage and commit changes. The author and the committer are never inputs: in a case Git workspace the
 * author is the run initiator and the committer the running agent.
 */
internal class GitCommitTool(
    prefix: String,
    private val workspace: GitWorkspace,
    private val access: GitForgeAccess,
) : GitTool<GitCommitTool.Input>(prefix, "git_commit") {
    data class Input(val message: String? = null, val paths: List<String>? = null)

    override val description: String =
        """
        Commit changes of the repository on the current branch. In a case Git workspace the commit is authored by
        the user who started the run and committed by the running agent; neither can be chosen.
        Stages and commits only the given paths, or every change when none is given. Refused on a detached HEAD.
        While a merge is in progress, it concludes the merge: give no paths.
        """.trimIndent()

    override val paramType: Class<Input> = Input::class.java

    override val inputSchema: String =
        """
        {
            "type": "object",
            "properties": {
                "message": {"type": "string", "description": "Commit message"},
                "paths": {"type": "array", "items": {"type": "string"}, "description": "Paths relative to the repository root; omit to commit every change"}
            },
            "required": ["message"],
            "additionalProperties": false
        }
        """.trimIndent()

    override fun run(input: Input?): String {
        val message = input?.message?.takeIf { it.isNotBlank() } ?: throw GitToolException("A commit message is required")
        val branch = workspace.requireBranch("commit")
        val paths = input.paths.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
        // Both identities are resolved before anything is staged: an unresolved one refuses the commit.
        val author = access.author(workspace.commitAuthor, workspace.repositoryUrl)
        val committer = access.committer()
        val commit = workspace.commit(message, paths, author, committer)
        return "Committed $commit on $branch (author ${author.name}, committer ${committer.name})"
    }
}
