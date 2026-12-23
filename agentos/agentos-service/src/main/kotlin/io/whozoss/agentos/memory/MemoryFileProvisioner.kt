package io.whozoss.agentos.memory

import io.whozoss.agentos.exchange.ExchangeScopeGuidance
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.exchange.FileExistsException
import io.whozoss.agentos.sdk.api.exchange.ExchangeScope
import io.whozoss.agentos.logging.warnSafe
import mu.KLogging
import org.springframework.stereotype.Component
import java.nio.file.Path
import java.util.UUID

/**
 * Creates the empty `MEMORY.md` at the root of the files of a namespace or of a project.
 *
 * It never blocks its caller: a file that already exists is left untouched, and any other failure is logged and
 * swallowed. A missing memory is a normal state (a user may delete the file), never a broken namespace or project, so
 * nothing that creates one fails because the disk would not take an empty file.
 *
 * The root of a namespace is the one every consumer resolves ([ExchangeStorageService.namespaceRoot]), so a namespace
 * whose shared files live in a directory its super-admin configured gets its memory there.
 *
 * Does nothing when [MemoryConfigProperties.provisionFiles] is off.
 */
@Component
class MemoryFileProvisioner(
    private val exchangeStorageService: ExchangeStorageService,
    private val config: MemoryConfigProperties,
) {
    /** Returns true when the file was created, false when it existed, when the feature is off or when it failed. */
    fun ensureNamespaceMemory(namespaceId: UUID): Boolean =
        ensure("namespace $namespaceId", ExchangeScope.NAMESPACE) { exchangeStorageService.namespaceRoot(namespaceId) }

    /** Returns true when the file was created, false when it existed, when the feature is off or when it failed. */
    fun ensureProjectMemory(
        namespaceId: UUID,
        projectId: UUID,
    ): Boolean = ensure("project $projectId", ExchangeScope.PROJECT) { exchangeStorageService.projectRoot(namespaceId, projectId) }

    private fun ensure(
        owner: String,
        scope: ExchangeScope,
        root: () -> Path,
    ): Boolean =
        when {
            !config.provisionFiles -> false
            else ->
                try {
                    exchangeStorageService.writeNew(root(), ExchangeScopeGuidance.MEMORY_FILE, ByteArray(0), scope)
                    logger.debug { "Created the memory file of $owner" }
                    true
                } catch (e: FileExistsException) {
                    false
                } catch (e: Exception) {
                    logger.warnSafe(e) { "Could not create the memory file of $owner: it will be created by the first write" }
                    false
                }
        }

    companion object : KLogging()
}
