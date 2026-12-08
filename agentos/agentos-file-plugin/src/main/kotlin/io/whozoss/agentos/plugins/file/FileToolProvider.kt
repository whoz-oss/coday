package io.whozoss.agentos.plugins.file

import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.agentos.plugins.file.image.ImageProcessor
import io.whozoss.agentos.plugins.file.tools.CopyFileTool
import io.whozoss.agentos.plugins.file.tools.EditFilesTool
import io.whozoss.agentos.plugins.file.tools.EmbedImagesTool
import io.whozoss.agentos.plugins.file.tools.ListFilesTool
import io.whozoss.agentos.plugins.file.tools.MoveFileTool
import io.whozoss.agentos.plugins.file.tools.ReadAsImageTool
import io.whozoss.agentos.plugins.file.tools.ReadDocumentTool
import io.whozoss.agentos.plugins.file.tools.ReadFileTool
import io.whozoss.agentos.plugins.file.tools.ReadSpreadsheetTool
import io.whozoss.agentos.plugins.file.tools.RemoveFileTool
import io.whozoss.agentos.plugins.file.tools.SearchFilesTool
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolPlugin
import mu.KLogging
import org.pf4j.Extension
import java.nio.file.Path

/**
 * Tool provider for the FILE_ACCESS integration.
 *
 * Declares [configSchema] so the service exposes it via IntegrationTypeRegistry,
 * and instantiates file tools with the rootPath drawn from the persisted
 * IntegrationConfig parameters.
 *
 * When [readOnly] is true, only the read tools (list, read, readAsImage, readDocument,
 * readSpreadsheet, search) are provided. Write tools (edit, remove, move, copy, embedImages) are not
 * included at all, so the agent is never aware of their existence.
 *
 * The `scopeGuidance` config key, when the config carries one, is appended to the description of
 * the write tools only — see [io.whozoss.agentos.plugins.file.tools.withScopeGuidance] for why the
 * read tools are left alone.
 */
@Extension
class FileToolProvider : ToolPlugin {

    override val integrationType: String = "FILE_ACCESS"

    override val configSchema: JsonNode = CONFIG_SCHEMA

    override fun provideTools(config: JsonNode?, configName: String?, context: ToolContext?): List<StandardTool<*>> {
        if (config == null) return emptyList()

        val rootPath = Path.of(config.get("rootPath")?.asText() ?: error("rootPath is required"))
        val readOnly = config.get("readOnly")?.asBoolean() ?: false
        val readMaxSizeMb = config.get("readMaxSizeMb")?.asLong() ?: 10
        val extraDenyPatterns = config.get("extraDenyPatterns")
            ?.takeIf { it.isArray }
            ?.values()
            ?.map { it.asText() }
            ?: emptyList()

        val imageMaxDimension = config.get("imageMaxDimension")?.asInt() ?: ImageProcessor.MAX_DIMENSION
        val imageJpegQuality = config.get("imageJpegQuality")?.asDouble()?.toFloat() ?: ImageProcessor.JPEG_QUALITY
        val imageMaxSourcePixels = config.get("imageMaxSourcePixels")?.asLong() ?: ImageProcessor.MAX_SOURCE_PIXELS
        val imagePassThroughMaxBytes = config.get("imagePassThroughMaxBytes")?.asLong() ?: ImageProcessor.PASS_THROUGH_MAX_BYTES

        val documentMaxOutputChars = config.get("documentMaxOutputChars")?.asInt() ?: ReadDocumentTool.MAX_OUTPUT_CHARS
        val documentMaxAttachedImages = config.get("documentMaxAttachedImages")?.asInt() ?: ReadDocumentTool.MAX_ATTACHED_IMAGES
        val documentMaxTableColumns = config.get("documentMaxTableColumns")?.asInt() ?: ReadDocumentTool.MAX_TABLE_COLUMNS
        val documentMaxCellChars = config.get("documentMaxCellChars")?.asInt() ?: ReadDocumentTool.MAX_CELL_CHARS

        // One sentence attached to the write tools when they are one of several surfaces the model
        // has to choose between (the AgentOS case / namespace exchanges, whose two tool sets are
        // otherwise described identically). Blank and absent are the same thing: no sentence.
        // `isTextual` before `asText`: Jackson's NullNode.asText() returns the four-letter string
        // "null", which isNotBlank() accepts, and a cleared optional field in a config form is an
        // explicit JSON null. The same guard the array keys above use.
        val scopeGuidance = config.get("scopeGuidance")?.takeIf { it.isTextual }?.asText()?.takeIf { it.isNotBlank() }
        logger.debug {
            "FILE_ACCESS '$configName': scope guidance ${if (scopeGuidance == null) "absent" else "applied to the write tools"}"
        }

        val readMaxSizeBytes = readMaxSizeMb * 1024 * 1024
        val denyPatterns = SensitiveFilePatterns.DEFAULT_PATTERNS + extraDenyPatterns

        val readTools = listOf(
            ListFilesTool(rootPath, configName, denyPatterns),
            ReadFileTool(rootPath, configName, readMaxSizeBytes, denyPatterns),
            ReadAsImageTool(
                rootPath,
                configName,
                readMaxSizeBytes,
                denyPatterns,
                imageMaxDimension = imageMaxDimension,
                imageJpegQuality = imageJpegQuality,
                imageMaxSourcePixels = imageMaxSourcePixels,
                imagePassThroughMaxBytes = imagePassThroughMaxBytes,
            ),
            ReadDocumentTool(
                rootPath,
                configName,
                readMaxSizeBytes,
                denyPatterns,
                imageMaxDimension = imageMaxDimension,
                imageJpegQuality = imageJpegQuality,
                imageMaxSourcePixels = imageMaxSourcePixels,
                documentMaxOutputChars = documentMaxOutputChars,
                documentMaxAttachedImages = documentMaxAttachedImages,
                documentMaxTableColumns = documentMaxTableColumns,
                documentMaxCellChars = documentMaxCellChars,
            ),
            ReadSpreadsheetTool(rootPath, configName, readMaxSizeBytes, denyPatterns),
            SearchFilesTool(rootPath, configName, denyPatterns, readMaxSizeBytes = readMaxSizeBytes),
        )

        val writeTools = listOf(
            EditFilesTool(rootPath, configName, denyPatterns, scopeGuidance),
            RemoveFileTool(rootPath, configName, denyPatterns, scopeGuidance),
            MoveFileTool(rootPath, configName, denyPatterns, scopeGuidance),
            CopyFileTool(rootPath, configName, denyPatterns, scopeGuidance),
            EmbedImagesTool(rootPath, configName, denyPatterns, scopeGuidance),
        )

        return if (readOnly) readTools else readTools + writeTools
    }

    companion object : KLogging() {
        private val CONFIG_SCHEMA: JsonNode = jacksonObjectMapper().readTree(
            """
            {
                "type": "object",
                "title": "File Access Configuration",
                "description": "Configuration for the File Access integration.",
                "properties": {
                    "rootPath": {
                        "type": "string",
                        "title": "Root Path",
                        "description": "Absolute path to the root directory to expose."
                    },
                    "readOnly": {
                        "type": "boolean",
                        "title": "Read Only",
                        "description": "If true, only list/read/search tools are provided.",
                        "default": false
                    },
                    "readMaxSizeMb": {
                        "type": "integer",
                        "title": "Read Max Size (MB)",
                        "description": "Maximum file size in megabytes that readFile, readAsImage, readDocument and readSpreadsheet will read. Default is 10 MB.",
                        "default": 10
                    },
                    "imageMaxDimension": {
                        "type": "integer",
                        "title": "Image Max Dimension (px)",
                        "description": "Longest-edge size, in pixels, that readAsImage and readDocument send to the LLM; larger images are downscaled. Default is 1024.",
                        "default": 1024
                    },
                    "imageJpegQuality": {
                        "type": "number",
                        "title": "Image JPEG Quality",
                        "description": "JPEG re-encoding quality for readAsImage and readDocument, between 0 and 1. Default is 0.80.",
                        "default": 0.80
                    },
                    "imageMaxSourcePixels": {
                        "type": "integer",
                        "title": "Image Max Source Pixels",
                        "description": "Decode-bomb guard: readAsImage and readDocument refuse to decode any source or embedded image above this pixel count. Default is 50000000.",
                        "default": 50000000
                    },
                    "imagePassThroughMaxBytes": {
                        "type": "integer",
                        "title": "Image Pass-Through Max Size (bytes)",
                        "description": "Originals at or below this byte size that already fit the max dimension are sent untouched instead of re-encoded. Default is 1048576 (1 MB).",
                        "default": 1048576
                    },
                    "documentMaxOutputChars": {
                        "type": "integer",
                        "title": "Document Max Output Chars",
                        "description": "Markdown character budget per readDocument call; a longer document is paged via startElement. Default is 100000.",
                        "default": 100000
                    },
                    "documentMaxAttachedImages": {
                        "type": "integer",
                        "title": "Document Max Attached Images",
                        "description": "Maximum embedded pictures readDocument attaches as images per call. Default is 10.",
                        "default": 10
                    },
                    "documentMaxTableColumns": {
                        "type": "integer",
                        "title": "Document Max Table Columns",
                        "description": "Table columns beyond this are dropped when readDocument renders a .docx table to Markdown. Default is 64.",
                        "default": 64
                    },
                    "documentMaxCellChars": {
                        "type": "integer",
                        "title": "Document Max Cell Chars",
                        "description": "A single table cell longer than this is cut by readDocument. Default is 5000.",
                        "default": 5000
                    },
                    "scopeGuidance": {
                        "type": "string",
                        "maxLength": 400,
                        "title": "Scope Guidance",
                        "description": "One sentence appended to the description of the write tools (editFiles, remove, moveFile, copyFile, embedImages), telling the model which surface they write to. Set it when the agent holds several file integrations it has to choose between. Only the write tools carry it: providers cap a tool description and the read tools are already close to that cap."
                    },
                    "extraDenyPatterns": {
                        "type": "array",
                        "title": "Extra Deny Patterns",
                        "description": "Additional glob patterns to block on top of the built-in sensitive file list (.env, *.key, *.pem, etc.). Cannot remove built-in patterns. A JSON null value is treated as an empty list.",
                        "items": { "type": "string" },
                        "default": []
                    }
                },
                "required": ["rootPath"],
                "additionalProperties": false
            }
            """.trimIndent(),
        )
    }
}
