package io.whozoss.agentos.exchange

import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.MessageFileEraser
import io.whozoss.agentos.logging.warnSafe
import mu.KLogging
import org.springframework.stereotype.Component
import java.io.IOException
import java.nio.file.NoSuchFileException

/** [MessageFileEraser] over the case exchange of [ExchangeStorageService]: the same containment rules as any file delete. */
@Component
class ExchangeMessageFileEraser(
    private val exchangeStorageService: ExchangeStorageService,
) : MessageFileEraser {
    override fun erase(
        case: Case,
        relativePaths: Collection<String>,
    ) {
        val root = exchangeStorageService.caseRoot(case.namespaceId, case.id, case.metadata.created)
        relativePaths.forEach { path ->
            try {
                exchangeStorageService.delete(root, path)
            } catch (e: NoSuchFileException) {
                // Already gone, or the case never had a directory: nothing left to erase.
                logger.debug { "A file of a deleted message of case ${case.id} was already gone" }
            } catch (e: InvalidExchangePathException) {
                // The path came from a stored message and is not ours to explain: the case id is enough.
                logger.warnSafe(e) { "A file of a deleted message of case ${case.id} was refused and kept" }
            } catch (e: IOException) {
                // The message is already deleted: a file that cannot be removed is reported, never thrown back at the caller.
                logger.warnSafe(e) { "A file of a deleted message of case ${case.id} could not be removed" }
            }
        }
    }

    private companion object : KLogging()
}
