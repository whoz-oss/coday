package io.whozoss.agentos.plugins.kotlin

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.eclipse.lsp4j.CreateFile
import org.eclipse.lsp4j.DeleteFile
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.RenameFile
import org.eclipse.lsp4j.ResourceOperation
import org.eclipse.lsp4j.SnippetTextEdit
import org.eclipse.lsp4j.StringValue
import org.eclipse.lsp4j.TextDocumentEdit
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either
import java.nio.file.Path

private val paths = ProjectPaths(root = Path.of("/project"))

private fun textDocumentEdit(
    uri: String,
    vararg entries: Either<TextEdit, SnippetTextEdit>,
): Either<TextDocumentEdit, ResourceOperation> =
    Either.forLeft(TextDocumentEdit(VersionedTextDocumentIdentifier(uri, null), entries.toList()))

private fun resource(operation: ResourceOperation): Either<TextDocumentEdit, ResourceOperation> = Either.forRight(operation)

class LspFormattingUnitSpec :
    StringSpec({
        "a dry run lists the resource operations as readable lines, with project relative paths" {
            // given
            val edit =
                WorkspaceEdit(
                    listOf(
                        resource(CreateFile("file:///project/sub/New.kt")),
                        resource(RenameFile("file:///project/Old.kt", "file:///project/sub/Moved.kt")),
                    ),
                )

            // when
            val text = describeEdits(edit = edit, paths = paths)

            // then
            text shouldBe "create sub/New.kt\nrename Old.kt -> sub/Moved.kt"
        }

        "a dry run flags a deletion as refused, the project root included" {
            // given
            val edit =
                WorkspaceEdit(
                    listOf(resource(DeleteFile("file:///project/Gone.kt")), resource(DeleteFile("file:///project"))),
                )

            // when
            val text = describeEdits(edit = edit, paths = paths)

            // then
            text shouldBe "delete Gone.kt (refused)\ndelete . (refused)"
        }

        "a dry run lists the text edits and the resource operations in the order of the server" {
            // given
            val textEdit = TextEdit(Range(Position(4, 6), Position(4, 9)), "New")
            val edit =
                WorkspaceEdit(
                    listOf(
                        textDocumentEdit("file:///project/A.kt", Either.forLeft(textEdit)),
                        resource(RenameFile("file:///project/A.kt", "file:///project/New.kt")),
                    ),
                )

            // when
            val text = describeEdits(edit = edit, paths = paths)

            // then
            text shouldBe "A.kt:5:7-5:10 → New\nrename A.kt -> New.kt"
        }

        "a dry run flags an edit that is not a plain text edit as refused instead of hiding it" {
            // given
            val snippet = SnippetTextEdit(Range(Position(0, 0), Position(0, 3)), StringValue("snippet", "New"))
            val edit = WorkspaceEdit(listOf(textDocumentEdit("file:///project/A.kt", Either.forRight(snippet))))

            // when
            val text = describeEdits(edit = edit, paths = paths)

            // then
            text shouldBe "SnippetTextEdit on A.kt (refused)"
        }

        "a dry run still lists the simple changes of the edit" {
            // given
            val edit = WorkspaceEdit(mapOf("file:///project/B.kt" to listOf(TextEdit(Range(Position(0, 0), Position(0, 1)), "x"))))

            // when
            val text = describeEdits(edit = edit, paths = paths)

            // then
            text shouldBe "B.kt:1:1-1:2 → x"
        }
    })
