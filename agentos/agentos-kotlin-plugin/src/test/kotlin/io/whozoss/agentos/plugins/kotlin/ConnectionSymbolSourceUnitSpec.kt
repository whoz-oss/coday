package io.whozoss.agentos.plugins.kotlin

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SymbolInformation
import org.eclipse.lsp4j.SymbolKind
import org.eclipse.lsp4j.WorkspaceSymbol
import org.eclipse.lsp4j.WorkspaceSymbolLocation
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.services.LanguageServer
import org.eclipse.lsp4j.services.TextDocumentService
import org.eclipse.lsp4j.services.WorkspaceService
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

private fun symbolRange(line: Int) = Range(Position(line, 0), Position(line + 2, 0))

private fun declaration(
    name: String,
    kind: SymbolKind,
    line: Int,
    column: Int,
    children: List<DocumentSymbol> = emptyList(),
) = DocumentSymbol(name, kind, symbolRange(line), Range(Position(line, column), Position(line, column + name.length)), null, children)

/** A language server stub answering the document symbols per file and the workspace symbols of a query. */
private class StubServer(
    documentSymbols: Map<String, List<DocumentSymbol>> = emptyMap(),
    workspaceSymbols: List<WorkspaceSymbol> = emptyList(),
) {
    val textDocument = mockk<TextDocumentService>()
    private val workspace = mockk<WorkspaceService>()
    private val languageServer = mockk<LanguageServer>()

    init {
        every { languageServer.textDocumentService } returns textDocument
        every { languageServer.workspaceService } returns workspace
        every { workspace.symbol(any()) } returns CompletableFuture.completedFuture(Either.forRight(workspaceSymbols))
        every { textDocument.documentSymbol(any()) } answers {
            val uri = firstArg<org.eclipse.lsp4j.DocumentSymbolParams>().textDocument.uri
            CompletableFuture.completedFuture(
                documentSymbols[uri].orEmpty().map { Either.forRight<SymbolInformation, DocumentSymbol>(it) },
            )
        }
    }

    val connection =
        object : LanguageServerConnection {
            override val server: LanguageServer = languageServer

            override fun isAlive(): Boolean = true

            override fun syncFile(filePath: String): String = Path.of(filePath).toUri().toString()

            override fun closeFile(filePath: String) = Unit

            override fun close() = Unit
        }
}

private fun uriOnly(
    name: String,
    kind: SymbolKind,
    uri: String,
    containerName: String? = null,
) = WorkspaceSymbol(name, kind, Either.forRight(WorkspaceSymbolLocation(uri))).also { it.containerName = containerName }

private fun located(
    name: String,
    kind: SymbolKind,
    uri: String,
    line: Int,
    column: Int,
) = WorkspaceSymbol(name, kind, Either.forLeft(Location(uri, Range(Position(line, column), Position(line, column + name.length)))))

class ConnectionSymbolSourceUnitSpec :
    StringSpec({
        fun withProject(block: (root: Path, paths: ProjectPaths) -> Unit) {
            val root = Files.createTempDirectory("kotlin-plugin-symbols").toRealPath()
            try {
                block(root, ProjectPaths(root = root))
            } finally {
                root.toFile().deleteRecursively()
            }
        }

        "a symbol located by file only gets its real position from the document symbols of that file" {
            withProject { root, paths ->
                // given
                val uri = root.resolve("A.kt").toUri().toString()
                val loader =
                    declaration(
                        name = "AgentLoader",
                        kind = SymbolKind.Class,
                        line = 0,
                        column = 6,
                        children = listOf(declaration("load", SymbolKind.Function, line = 5, column = 8)),
                    )
                val stub =
                    StubServer(
                        documentSymbols = mapOf(uri to listOf(loader)),
                        workspaceSymbols =
                            listOf(
                                uriOnly(name = "load", kind = SymbolKind.Function, uri = uri, containerName = "AgentLoader"),
                            ),
                    )

                // when
                val candidates = ConnectionSymbolSource(connection = stub.connection, paths = paths).workspaceSymbols(query = "load")

                // then
                candidates.map { it.position } shouldContainExactly listOf(Position(5, 8))
                candidates.single().uri shouldBe uri
            }
        }

        "a symbol with a location of its own keeps it and costs no document symbols request" {
            withProject { root, paths ->
                // given
                val uri = root.resolve("A.kt").toUri().toString()
                val stub =
                    StubServer(
                        workspaceSymbols = listOf(located(name = "load", kind = SymbolKind.Function, uri = uri, line = 7, column = 4)),
                    )

                // when
                val candidates = ConnectionSymbolSource(connection = stub.connection, paths = paths).workspaceSymbols(query = "load")

                // then
                candidates.map { it.position } shouldContainExactly listOf(Position(7, 4))
                verify(exactly = 0) { stub.textDocument.documentSymbol(any()) }
            }
        }

        "a symbol located by file only in a file outside the project is left out, never placed at 0:0" {
            withProject { _, paths ->
                // given
                val stub =
                    StubServer(
                        workspaceSymbols = listOf(uriOnly(name = "load", kind = SymbolKind.Function, uri = "file:///elsewhere/B.kt")),
                    )

                // when
                val candidates = ConnectionSymbolSource(connection = stub.connection, paths = paths).workspaceSymbols(query = "load")

                // then
                candidates.shouldBeEmpty()
                verify(exactly = 0) { stub.textDocument.documentSymbol(any()) }
            }
        }

        "a symbol located by file only in a sensitive file is left out without reading it" {
            withProject { root, paths ->
                // given
                val uri = root.resolve(".env").toUri().toString()
                val stub = StubServer(workspaceSymbols = listOf(uriOnly(name = "KEY", kind = SymbolKind.Variable, uri = uri)))

                // when
                val candidates = ConnectionSymbolSource(connection = stub.connection, paths = paths).workspaceSymbols(query = "KEY")

                // then
                candidates.shouldBeEmpty()
                verify(exactly = 0) { stub.textDocument.documentSymbol(any()) }
            }
        }

        "a symbol located by file only that the file does not declare is left out, never placed at 0:0" {
            withProject { root, paths ->
                // given
                val uri = root.resolve("A.kt").toUri().toString()
                val stub =
                    StubServer(
                        documentSymbols = mapOf(uri to listOf(declaration(name = "Other", kind = SymbolKind.Class, line = 0, column = 6))),
                        workspaceSymbols = listOf(uriOnly(name = "load", kind = SymbolKind.Function, uri = uri)),
                    )

                // when
                val candidates = ConnectionSymbolSource(connection = stub.connection, paths = paths).workspaceSymbols(query = "load")

                // then
                candidates.shouldBeEmpty()
            }
        }

        "a symbol located by file only whose document symbols fail is left out" {
            withProject { root, paths ->
                // given
                val uri = root.resolve("A.kt").toUri().toString()
                val stub = StubServer(workspaceSymbols = listOf(uriOnly(name = "load", kind = SymbolKind.Function, uri = uri)))
                every { stub.textDocument.documentSymbol(any()) } returns
                    CompletableFuture.failedFuture(IllegalStateException("index not ready"))

                // when
                val candidates = ConnectionSymbolSource(connection = stub.connection, paths = paths).workspaceSymbols(query = "load")

                // then
                candidates.shouldBeEmpty()
            }
        }

        "overloads of a symbol located by file only are all kept, each at its own real position" {
            withProject { root, paths ->
                // given
                val uri = root.resolve("A.kt").toUri().toString()
                val loader =
                    declaration(
                        name = "AgentLoader",
                        kind = SymbolKind.Class,
                        line = 0,
                        column = 6,
                        children =
                            listOf(
                                declaration("load(path: String)", SymbolKind.Function, line = 3, column = 8),
                                declaration("load(file: File)", SymbolKind.Function, line = 9, column = 8),
                            ),
                    )
                val stub =
                    StubServer(
                        documentSymbols = mapOf(uri to listOf(loader)),
                        workspaceSymbols =
                            listOf(
                                uriOnly(name = "load", kind = SymbolKind.Function, uri = uri, containerName = "AgentLoader"),
                            ),
                    )

                // when
                val candidates = ConnectionSymbolSource(connection = stub.connection, paths = paths).workspaceSymbols(query = "load")

                // then
                candidates.map { it.position } shouldContainExactly listOf(Position(3, 8), Position(9, 8))
            }
        }

        "the locator resolves a symbol located by file only on its declaration, not on the first line of the file" {
            withProject { root, paths ->
                // given
                val file = root.resolve("A.kt")
                Files.writeString(file, "package demo\n\n\n\n\nclass AgentLoader {\n    fun load() = Unit\n}\n")
                val uri = file.toUri().toString()
                val loader =
                    declaration(
                        name = "AgentLoader",
                        kind = SymbolKind.Class,
                        line = 5,
                        column = 6,
                        children = listOf(declaration("load", SymbolKind.Function, line = 6, column = 8)),
                    )
                val stub =
                    StubServer(
                        documentSymbols = mapOf(uri to listOf(loader)),
                        workspaceSymbols =
                            listOf(
                                uriOnly(name = "load", kind = SymbolKind.Function, uri = uri, containerName = "AgentLoader"),
                            ),
                    )
                val source = ConnectionSymbolSource(connection = stub.connection, paths = paths)

                // when
                val resolution =
                    SymbolLocator(
                        source = source,
                        paths = paths,
                    ).resolve(symbol = "AgentLoader.load", file = null, line = null)

                // then
                resolution shouldBe Resolution.Resolved(filePath = file.toString(), position = Position(6, 8), label = "AgentLoader.load")
            }
        }

        "the locator reports overloads located by file only as ambiguous, each with its real line" {
            withProject { root, paths ->
                // given
                val file = root.resolve("A.kt")
                Files.writeString(file, "class AgentLoader {\n    fun load(path: String) = Unit\n    fun load(file: Int) = Unit\n}\n")
                val uri = file.toUri().toString()
                val loader =
                    declaration(
                        name = "AgentLoader",
                        kind = SymbolKind.Class,
                        line = 0,
                        column = 6,
                        children =
                            listOf(
                                declaration("load(path: String)", SymbolKind.Function, line = 1, column = 8),
                                declaration("load(file: Int)", SymbolKind.Function, line = 2, column = 8),
                            ),
                    )
                val stub =
                    StubServer(
                        documentSymbols = mapOf(uri to listOf(loader)),
                        workspaceSymbols =
                            listOf(
                                uriOnly(name = "load", kind = SymbolKind.Function, uri = uri, containerName = "AgentLoader"),
                            ),
                    )
                val source = ConnectionSymbolSource(connection = stub.connection, paths = paths)

                // when
                val resolution = SymbolLocator(source = source, paths = paths).resolve(symbol = "load", file = null, line = null)

                // then
                val message = (resolution as Resolution.Unresolved).message
                message shouldContain "'load' is ambiguous (2 matches)"
                message shouldContain "A.kt:2"
                message shouldContain "A.kt:3"
            }
        }

        "the locator finds nothing for a symbol located by file only that cannot be placed" {
            withProject { root, paths ->
                // given
                val uri = root.resolve("A.kt").toUri().toString()
                val stub = StubServer(workspaceSymbols = listOf(uriOnly(name = "load", kind = SymbolKind.Function, uri = uri)))
                val source = ConnectionSymbolSource(connection = stub.connection, paths = paths)

                // when
                val resolution = SymbolLocator(source = source, paths = paths).resolve(symbol = "load", file = null, line = null)

                // then
                (resolution as Resolution.Unresolved).message shouldContain "No project symbol matches 'load'"
                source.workspaceSymbols(query = "load") shouldHaveSize 0
            }
        }
    })
