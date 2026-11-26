package io.whozoss.agentos.plugins.kotlin

import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.SymbolInformation
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceSymbol
import org.eclipse.lsp4j.WorkspaceSymbolParams
import java.nio.file.Path
import kotlin.io.path.readLines

/**
 * Adapter of a live [LanguageServerConnection] for the pure navigation code.
 *
 * Meant to live for one tool call: it caches document symbols and source lines per file,
 * so a result spread over many files does not query the same file twice.
 * Every file it reads or announces goes through [ProjectPaths.checked]: a sensitive file is never read.
 *
 * A workspace symbol is never given a position it does not have: when the server locates one by file only, its real
 * position is looked up in the document symbols of that file (one candidate per matching declaration, so an overloaded
 * name is reported as ambiguous by the locator, with each real position), and a symbol that cannot be placed that way
 * (outside the project, sensitive or unreadable file, no matching declaration) is left out of the results.
 */
internal class ConnectionSymbolSource(
    private val connection: LanguageServerConnection,
    private val paths: ProjectPaths,
) : LspSymbolSource,
    SourceLines,
    EnclosingSymbolNames {
    private val indexes = mutableMapOf<String, DocumentSymbolIndex>()
    private val sources = mutableMapOf<String, List<String>?>()

    override fun documentSymbols(filePath: String): DocumentSymbolIndex =
        indexes.getOrPut(filePath) {
            val uri = connection.syncFile(filePath = paths.checked(filePath = filePath))
            val entries =
                connection.server.textDocumentService
                    .documentSymbol(DocumentSymbolParams(TextDocumentIdentifier(uri)))
                    .awaitResult()
                    .orEmpty()
            DocumentSymbolIndex.from(entries = entries)
        }

    override fun workspaceSymbols(query: String): List<SymbolCandidate> {
        val result =
            connection.server.workspaceService
                .symbol(WorkspaceSymbolParams(query))
                .awaitResult()
        return when {
            result == null -> emptyList()
            result.isLeft -> result.left.map { candidateOf(information = it) }
            else -> result.right.flatMap { candidatesOf(symbol = it) }
        }
    }

    override fun lines(filePath: String): List<String>? =
        sources.getOrPut(filePath) { runCatching { Path.of(paths.checked(filePath = filePath)).readLines() }.getOrNull() }

    override fun linesOf(uri: String): List<String>? = paths.filePathOf(uri = uri)?.let { lines(filePath = it) }

    /**
     * The enclosing name is a nicety: when the server fails, the location is shown without it.
     * An interruption, such as the timeout the agent set for the whole call, is never swallowed.
     */
    override fun nameAt(
        uri: String,
        line: Int,
    ): String? =
        paths.filePathOf(uri = uri)?.let { filePath ->
            try {
                documentSymbols(filePath = filePath).enclosing(line = line)?.qualifiedName
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }

    private fun candidateOf(information: SymbolInformation) =
        SymbolCandidate(
            name = information.name,
            kind = information.kind,
            uri = information.location.uri,
            position = information.location.range.start,
            containerName = information.containerName,
        )

    /** The candidates of [symbol]: the one the server located, or the declarations found in its file when it gave none. */
    private fun candidatesOf(symbol: WorkspaceSymbol): List<SymbolCandidate> {
        val location = symbol.location
        val uri = if (location.isLeft) location.left.uri else location.right.uri
        val positions =
            if (location.isLeft) listOf(location.left.range.start) else declarationStarts(uri = uri, symbol = symbol)
        return positions.map { position ->
            SymbolCandidate(
                name = symbol.name,
                kind = symbol.kind,
                uri = uri,
                position = position,
                containerName = symbol.containerName,
            )
        }
    }

    /**
     * Where [symbol], which the server located by [uri] only, is declared: the name starts of the matching declarations
     * in the document symbols of that file. Empty when the file is not a readable file of the project or declares
     * nothing of that name. An interruption, such as the timeout the agent set for the whole call, is never swallowed.
     */
    private fun declarationStarts(
        uri: String,
        symbol: WorkspaceSymbol,
    ): List<Position> =
        paths
            .filePathOf(uri = uri)
            ?.takeIf { paths.isProjectUri(uri = uri) }
            ?.let { filePath ->
                try {
                    documentSymbols(filePath = filePath)
                        .declarationsOf(name = symbol.name, kind = symbol.kind, containerName = symbol.containerName)
                        .map { it.nameStart }
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    emptyList()
                }
            }.orEmpty()
}
