package io.whozoss.agentos.plugins.git

/**
 * Merge a fetched remote branch into the current branch, or abandon a merge left in progress.
 * The merge commit is attributed like any commit of [GitCommitTool]: no identity is an input.
 */
internal class GitMergeTool(
    prefix: String,
    private val workspace: GitWorkspace,
    private val access: GitForgeAccess,
) : GitTool<GitMergeTool.Input>(prefix, "git_merge") {
    data class Input(val branch: String? = null, val message: String? = null, val abort: Boolean? = null)

    override val description: String =
        """
        Merge origin/<branch>, as last fetched, into the current branch. Fetch the branch first.
        Defaults to the main branch. Refused with local changes. The merge commit is authored by the user who
        started the run and committed by the running agent; neither can be chosen.
        On conflicts the merge stays in progress: resolve the files, then call the commit tool without paths to
        conclude it, or call this tool with abort to give it up.
        """.trimIndent()

    override val paramType: Class<Input> = Input::class.java

    override val inputSchema: String =
        """
        {
            "type": "object",
            "properties": {
                "branch": {"type": "string", "description": "Remote branch to merge, as last fetched; defaults to the main branch"},
                "message": {"type": "string", "description": "Merge commit message; defaults to Git's"},
                "abort": {"type": "boolean", "description": "Give up the merge in progress instead of merging"}
            },
            "additionalProperties": false
        }
        """.trimIndent()

    override fun run(input: Input?): String {
        workspace.requireBranch("merge")
        return when {
            input?.abort == true -> {
                workspace.abortMerge()
                "Merge aborted"
            }
            else -> merge(input)
        }
    }

    private fun merge(input: Input?): String {
        val branch = input?.branch?.trim()?.takeIf { it.isNotEmpty() } ?: workspace.mainBranch
        val message = input?.message?.takeIf { it.isNotBlank() }
        // Both identities are resolved before Git runs: an unresolved one refuses the merge.
        val author = access.author(workspace.commitAuthor, workspace.repositoryUrl)
        val committer = access.committer()
        return when (val outcome = workspace.merge(branch, message, author, committer)) {
            is MergeOutcome.Merged -> "Merged origin/$branch, the branch is at ${outcome.head} (author ${author.name}, committer ${committer.name})"
            is MergeOutcome.Conflicts ->
                throw GitToolException(
                    "Merging origin/$branch conflicts in: ${outcome.paths.joinToString(", ")}. Resolve them, then call the commit " +
                        "tool without paths to conclude the merge, or call this tool with abort to give it up.",
                )
        }
    }
}
