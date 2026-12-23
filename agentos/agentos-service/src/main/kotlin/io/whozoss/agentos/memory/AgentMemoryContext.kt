package io.whozoss.agentos.memory

import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.exchange.ExchangeCapabilityService
import io.whozoss.agentos.exchange.ExchangeScopeGuidance
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.project.ProjectAccessPolicy
import io.whozoss.agentos.logging.warnSafe
import mu.KLogging
import org.springframework.stereotype.Component
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/**
 * The memories that go in the context of an agent run: the namespace memory for every case of the namespace, then the
 * project memory for a case of a project. Each is `MEMORY.md` at the root of the files of its owner, read at every run
 * (never cached: a member or an agent may have edited it since the last turn).
 *
 * Each memory follows the right to read the files it comes from, so the agent never knows more than the user could
 * read: Namespace READ for the namespace memory (the gate of the namespace files), Project READ for the project memory
 * (the gate of the project files). A project guest therefore gets the project memory and never the namespace one. A run
 * without an identified user gets none.
 *
 * A memory that is missing, empty or blank adds nothing, so a run whose memories are empty has exactly the context it had
 * before memories existed. One that cannot be read (not valid UTF-8, larger than the read limit, a storage error) is
 * skipped and logged, and never fails the run. One longer than [MemoryConfigProperties.maxChars] is cut, with a line that
 * tells the agent to read the file for the rest.
 *
 * The text is framed as notes kept by the people of the place, to take into account: it is not presented as
 * instructions that override the agent's own.
 */
@Component
class AgentMemoryContext(
    private val exchangeStorageService: ExchangeStorageService,
    private val exchangeCapabilityService: ExchangeCapabilityService,
    private val projectAccessPolicy: ProjectAccessPolicy,
    private val config: MemoryConfigProperties,
) {
    /** The sections to append to the system prompt of the run, joined by a blank line, or null when there are none. */
    fun sectionsFor(context: AgentExecutionContext): String? {
        val userId = context.userId
        val sections =
            when (userId) {
                null -> emptyList()
                else ->
                    listOfNotNull(
                        namespaceSection(context, userId.toString()),
                        projectSection(context),
                    )
            }
        return sections.takeIf { it.isNotEmpty() }?.joinToString("\n\n")
    }

    private fun namespaceSection(
        context: AgentExecutionContext,
        userId: String,
    ): String? =
        when {
            !exchangeCapabilityService.canRead(userId, EntityType.NAMESPACE, context.namespaceId.toString()) -> null
            else ->
                section(
                    heading = NAMESPACE_HEADING,
                    origin = "the namespace files, shared by every case of the namespace",
                    owner = "namespace ${context.namespaceId}",
                    scopeName = "namespace",
                ) { exchangeStorageService.namespaceRoot(context.namespaceId) }
        }

    private fun projectSection(context: AgentExecutionContext): String? {
        val projectId = context.projectId
        val userId = context.userId
        return when {
            projectId == null || userId == null -> null
            !projectAccessPolicy.canRead(userId, projectId) -> null
            else ->
                section(
                    heading = PROJECT_HEADING,
                    origin = "the project files, shared by the members of this project",
                    owner = "project $projectId",
                    scopeName = "project",
                ) { exchangeStorageService.projectRoot(context.namespaceId, projectId) }
        }
    }

    private fun section(
        heading: String,
        origin: String,
        owner: String,
        scopeName: String,
        root: () -> Path,
    ): String? =
        read(owner, root)?.let { memory ->
            val shown = memory.take(config.maxChars)
            buildString {
                appendLine(heading)
                appendLine()
                appendLine("Notes kept in `${ExchangeScopeGuidance.MEMORY_FILE}` at the root of $origin. Take them into account.")
                appendLine()
                append(shown)
                if (shown.length < memory.length) {
                    appendLine()
                    appendLine()
                    append(
                        "(This memory is longer than what is shown: read `${ExchangeScopeGuidance.MEMORY_FILE}` in the " +
                            "$scopeName files for the rest.)",
                    )
                }
            }
        }

    /** The trimmed content of the memory, or null when it is missing, blank or unreadable. */
    private fun read(
        owner: String,
        root: () -> Path,
    ): String? =
        try {
            exchangeStorageService.readContent(root(), ExchangeScopeGuidance.MEMORY_FILE).content.trim().takeIf { it.isNotEmpty() }
        } catch (e: NoSuchFileException) {
            null
        } catch (e: Exception) {
            // The memory file is the namespace's own text, and its path holds the OS user name: DEBUG only.
            logger.warnSafe(e) { "The memory of $owner could not be read: it is left out of the context of the run" }
            null
        }

    companion object : KLogging() {
        const val NAMESPACE_HEADING = "## Namespace memory"
        const val PROJECT_HEADING = "## Project memory"
    }
}
