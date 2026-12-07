package io.whozoss.agentos.plugins.google

import java.nio.charset.Charset

/**
 * What a Drive file is and how it is handed over: text the agent reads inline, or a file saved to the case exchange.
 *
 * The text-or-binary rule is the one of the HTTP plugin's `ResponseShaper.isTextual`, so that a file reads the same
 * through `HTTP_API` and through this plugin. It is copied rather than imported: `ResponseShaper` is not part of the
 * HTTP plugin's public `net` package this plugin depends on.
 */
internal object GoogleContent {
    const val FOLDER = "application/vnd.google-apps.folder"
    const val SHORTCUT = "application/vnd.google-apps.shortcut"
    const val GOOGLE_TYPE_PREFIX = "application/vnd.google-apps."
    const val SPREADSHEET = "application/vnd.google-apps.spreadsheet"
    const val XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"

    /** A bare MIME type: what an agent may give as a list filter or an export format. Never quoted, so never escaped. */
    val MIME_TYPE = Regex("[A-Za-z0-9][A-Za-z0-9.+-]{0,126}/[A-Za-z0-9][A-Za-z0-9.+-]{0,126}")

    private const val DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    private const val PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"

    /**
     * The export formats offered for each Google type, the default first. The defaults are the text an agent reads
     * best: Markdown for a Doc, CSV for a Sheet (its first sheet; xlsx carries them all), plain text for Slides. A
     * Drawing has no text, so its default is an image.
     */
    val EXPORTS: Map<String, List<String>> = mapOf(
        "application/vnd.google-apps.document" to listOf(
            "text/markdown", "text/plain", "text/html", "application/pdf", DOCX, "application/rtf",
            "application/vnd.oasis.opendocument.text", "application/epub+zip",
        ),
        "application/vnd.google-apps.spreadsheet" to listOf(
            "text/csv", "text/tab-separated-values", "application/pdf", XLSX, "application/vnd.oasis.opendocument.spreadsheet",
        ),
        "application/vnd.google-apps.presentation" to listOf(
            "text/plain", "application/pdf", PPTX, "application/vnd.oasis.opendocument.presentation",
        ),
        "application/vnd.google-apps.drawing" to listOf("image/png", "image/jpeg", "image/svg+xml", "application/pdf"),
        "application/vnd.google-apps.script" to listOf("application/vnd.google-apps.script+json"),
    )

    private val EXTENSIONS = mapOf(
        "text/markdown" to ".md", "text/plain" to ".txt", "text/html" to ".html", "text/csv" to ".csv",
        "text/tab-separated-values" to ".tsv", "text/xml" to ".xml", "application/xml" to ".xml",
        "application/json" to ".json", "application/vnd.google-apps.script+json" to ".json",
        "application/x-yaml" to ".yaml", "application/yaml" to ".yaml",
        "application/pdf" to ".pdf", "application/rtf" to ".rtf", "application/epub+zip" to ".epub",
        DOCX to ".docx", XLSX to ".xlsx", PPTX to ".pptx",
        "application/msword" to ".doc", "application/vnd.ms-excel" to ".xls", "application/vnd.ms-powerpoint" to ".ppt",
        "application/vnd.oasis.opendocument.text" to ".odt", "application/vnd.oasis.opendocument.spreadsheet" to ".ods",
        "application/vnd.oasis.opendocument.presentation" to ".odp",
        "image/png" to ".png", "image/jpeg" to ".jpg", "image/gif" to ".gif", "image/webp" to ".webp",
        "image/svg+xml" to ".svg", "application/zip" to ".zip",
    )

    fun extension(mimeType: String): String? = EXTENSIONS[mimeType.lowercase()]

    /** The MIME type of a file name by its extension (the first type of [EXTENSIONS] that uses it), null when unknown. */
    fun mimeTypeOf(name: String): String? {
        val dot = name.lastIndexOf('.')
        if (dot < 0) return null
        val extension = name.substring(dot).lowercase()
        return EXTENSIONS.entries.firstOrNull { it.value == extension }?.key
    }

    /** True when content of this type is text an agent can read; blank is treated as text, as the HTTP plugin does. */
    fun isTextual(contentType: String?): Boolean {
        val mediaType = contentType?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return true
        return mediaType.startsWith("text/") ||
            TEXTUAL_SUFFIXES.any { mediaType.endsWith(it) } ||
            mediaType in TEXTUAL_MEDIA_TYPES
    }

    fun charsetOf(contentType: String): Charset =
        CHARSET.find(contentType)?.groupValues?.get(1)?.trim()
            ?.let { name -> runCatching { Charset.forName(name) }.getOrNull() }
            ?: Charsets.UTF_8

    /**
     * The name a downloaded file gets in the download directory: the Drive ID (unique, and bare by construction)
     * then the file name reduced to safe characters, with the extension of what was saved. It never holds a path
     * separator and never starts with a dot, so it cannot leave the directory or hide in it.
     */
    fun fileName(id: String, name: String, extension: String?): String {
        val clean = name.replace(UNSAFE, "_").trim().trimStart('.').take(MAX_NAME).trim().ifEmpty { "file" }
        val named = if (extension != null && !clean.lowercase().endsWith(extension)) clean + extension else clean
        return "${id.take(MAX_ID)}-$named"
    }

    private val UNSAFE = Regex("[^A-Za-z0-9._ -]")
    private const val MAX_NAME = 100
    private const val MAX_ID = 64
    private val CHARSET = Regex("charset=\"?([^\";]+)", RegexOption.IGNORE_CASE)
    private val TEXTUAL_SUFFIXES = listOf("+json", "+xml", "+yaml")
    private val TEXTUAL_MEDIA_TYPES = setOf(
        "application/json", "application/xml", "application/yaml", "application/x-yaml", "application/javascript",
        "application/x-www-form-urlencoded",
    )
}
