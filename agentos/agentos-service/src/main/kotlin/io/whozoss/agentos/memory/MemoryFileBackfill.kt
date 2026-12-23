package io.whozoss.agentos.memory

import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.project.ProjectService
import io.whozoss.agentos.logging.warnSafe
import mu.KLogging
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import kotlin.concurrent.thread

/**
 * Gives the namespaces and the projects that exist their empty `MEMORY.md`, once the application is ready.
 *
 * It only ever creates missing empty files, so it can run at every startup: [MemoryFileProvisioner] leaves an existing
 * file untouched. A memory file somebody deleted comes back empty at the next restart, which changes nothing, since an
 * empty memory is never given to an agent.
 *
 * It runs on a background thread so that a slow disk never delays the boot, and a failure on one namespace is logged and
 * does not stop the others. Does nothing when [MemoryConfigProperties.provisionFiles] is off.
 */
@Component
class MemoryFileBackfill(
    private val namespaceService: NamespaceService,
    private val projectService: ProjectService,
    private val provisioner: MemoryFileProvisioner,
    private val config: MemoryConfigProperties,
) {
    @EventListener(ApplicationReadyEvent::class)
    fun onReady() {
        if (config.provisionFiles) {
            thread(name = "memory-file-backfill", isDaemon = true) {
                runCatching { run() }.onFailure { logger.warnSafe(it) { "The memory files backfill failed" } }
            }
        }
    }

    /** Creates the missing memory files of every namespace and project. Returns how many it created. */
    fun run(): Int {
        val namespaces = namespaceService.findAll().filter { !it.metadata.removed }
        val created =
            namespaces.sumOf { namespace ->
                runCatching {
                    val namespaceFile = if (provisioner.ensureNamespaceMemory(namespace.id)) 1 else 0
                    namespaceFile + projectService.findByNamespace(namespace.id).count { provisioner.ensureProjectMemory(namespace.id, it.id) }
                }.onFailure { logger.warnSafe(it) { "The memory files backfill failed for namespace ${namespace.id}" } }
                    .getOrDefault(0)
            }
        logger.info { "Memory files backfill: ${namespaces.size} namespace(s) checked, $created file(s) created" }
        return created
    }

    companion object : KLogging()
}
