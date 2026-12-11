package io.whozoss.agentos.configFile

import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.events.AliasEvent
import org.yaml.snakeyaml.events.DocumentStartEvent
import org.yaml.snakeyaml.events.NodeEvent
import org.yaml.snakeyaml.nodes.MappingNode
import org.yaml.snakeyaml.nodes.ScalarNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.io.StringReader

/*
 * What Write to file leaves in a config file: the file as it is, except the fields that the database copy
 * changes. A field is one of the file's top-level keys: the copy decides only the fields it shares with
 * the file ([written]), compared in the file model. A field the copy leaves as the file says keeps its
 * lines, comments and style; a changed one takes the copy's lines; one the copy no longer has goes; one
 * the file lacks comes last. What the copy cannot hold (what AgentOS does not read, an agent's docs)
 * stays as it is, so that the file's history only shows what the copy changed.
 *
 * Only a plain block mapping can be edited this way. Another file (anchors, several documents, a flow
 * mapping) is not written: parsing and writing it again could change what other tools read in it.
 */

/** A config file as a write would leave it. */
internal data class PlannedFile(
    val content: String,
    /** The top-level fields of the file whose value the write replaces or removes. */
    val replaced: Set<String>,
    /**
     * Why the write is refused, in words for the user: the file cannot be edited field by field. [content]
     * is then the copy in the file model, for the user to put in place by hand.
     */
    val refusal: String? = null,
)

/**
 * [raw], the YAML file on disk, with the fields of [written] in which [fileModel] and [copyModel] (the
 * file and the copy rendered in the file model) differ taken from [copyModel]. [aliases] maps a key of
 * the file to the field of the model that holds it, such as the legacy `advancedExecution` of an agent,
 * which the model writes as `executionMode`.
 */
internal fun planYamlFile(
    raw: String,
    fileModel: String,
    copyModel: String,
    written: Set<String>,
    yamlMapper: ObjectMapper,
    aliases: Map<String, String> = emptyMap(),
): PlannedFile {
    if ("\r\n" in raw) {
        val planned = planYamlFile(raw.replace("\r\n", "\n"), fileModel, copyModel, written, yamlMapper, aliases)
        return if (planned.refusal == null) planned.copy(content = planned.content.replace("\n", "\r\n")) else planned
    }
    val rawTree = readObject(raw, yamlMapper)
    val copyTree = readObject(copyModel, yamlMapper) ?: return PlannedFile(copyModel, emptySet(), NOT_A_MAPPING)
    if (rawTree == null) return PlannedFile(copyModel, emptySet(), NOT_A_MAPPING)
    val fileTree = readObject(fileModel, yamlMapper) ?: yamlMapper.createObjectNode()
    val decisions =
        rawTree.properties().associate { (key, _) ->
            val field = aliases[key] ?: key
            key to
                when {
                    key !in written || fileTree[field] == copyTree[field] -> Decision.KEEP
                    field == key && copyTree.has(key) -> Decision.REPLACE
                    else -> Decision.REMOVE
                }
        }
    // A field the file already holds, under its own key or an alias it keeps, is not added again.
    val held =
        decisions
            .filterValues { it != Decision.REMOVE }
            .keys
            .map { aliases[it] ?: it }
            .toSet()
    val added = copyTree.properties().map { it.key }.filter { it !in held }
    val replaced = decisions.filterValues { it != Decision.KEEP }.keys
    if (replaced.isEmpty() && added.isEmpty()) return PlannedFile(raw, emptySet())
    val blocks = blocksOf(raw) ?: return PlannedFile(copyModel, replaced, NOT_PLAIN)
    val copyBlocks = blocksOf(copyModel) ?: return PlannedFile(copyModel, replaced, NOT_PLAIN)
    val copyLines = copyBlocks.entries.associate { it.key to it.lines }
    val lines = blocks.header.toMutableList()
    blocks.entries.forEach { block ->
        when (decisions.getValue(block.key)) {
            Decision.KEEP -> lines += block.lines + block.gap
            Decision.REPLACE -> lines += copyLines.getValue(block.key) + block.gap.outsideOfValue()
            Decision.REMOVE -> lines += block.gap.outsideOfValue()
        }
    }
    if (added.isNotEmpty()) {
        val endsWithLineBreak = lines.lastOrNull() == ""
        if (endsWithLineBreak) lines.removeAt(lines.lastIndex)
        added.forEach { lines += copyLines.getValue(it) }
        if (endsWithLineBreak) lines += ""
    }
    return PlannedFile(lines.joinToString("\n"), replaced)
}

private const val NOT_A_MAPPING = "AgentOS cannot read the file as a YAML mapping: edit it by hand."

private const val NO_FRONTMATTER = "The frontmatter of the file is not between two --- lines: edit it by hand."

private const val NOT_PLAIN =
    "The file uses anchors, several documents or a flow style, which AgentOS cannot edit field by field: " +
        "edit it by hand."

/**
 * The `SKILL.md` [raw] with its frontmatter planned as [planYamlFile] does, and its body replaced only
 * when [bodyChanged]. [fileContent] and [copyContent] are the file and the copy in the `SKILL.md` format
 * ([skillFileContent]). A file with Windows line breaks keeps them.
 */
internal fun planSkillFile(
    raw: String,
    fileContent: String,
    copyContent: String,
    bodyChanged: Boolean,
    yamlMapper: ObjectMapper,
): PlannedFile {
    if ("\r\n" in raw) {
        val planned = planSkillFile(raw.replace("\r\n", "\n"), fileContent, copyContent, bodyChanged, yamlMapper)
        return if (planned.refusal == null) planned.copy(content = planned.content.replace("\n", "\r\n")) else planned
    }
    val rawParts = frontmatterOf(raw)
    val fileParts = frontmatterOf(fileContent)
    val copyParts = frontmatterOf(copyContent)
    if (rawParts == null || fileParts == null || copyParts == null) {
        return PlannedFile(copyContent, emptySet(), NO_FRONTMATTER)
    }
    val rawFrontmatter = rawParts.frontmatter.joinToString("\n")
    val frontmatter =
        planYamlFile(
            raw = rawFrontmatter,
            fileModel = fileParts.frontmatter.joinToString("\n"),
            copyModel = copyParts.frontmatter.joinToString("\n"),
            written = SKILL_FRONTMATTER_KEYS,
            yamlMapper = yamlMapper,
        )
    // A frontmatter written again from its fields ends with a line break that the closing --- already gives.
    val frontmatterLines =
        frontmatter.content.split("\n").let { lines ->
            if (!rawFrontmatter.endsWith("\n") && lines.last().isEmpty()) lines.dropLast(1) else lines
        }
    val body = if (bodyChanged) copyParts.rest else rawParts.rest
    val lines = rawParts.opening + frontmatterLines + rawParts.closing + body
    return PlannedFile(lines.joinToString("\n"), frontmatter.replaced, frontmatter.refusal)
}

private enum class Decision { KEEP, REPLACE, REMOVE }

private fun readObject(
    content: String,
    yamlMapper: ObjectMapper,
): ObjectNode? = runCatching { yamlMapper.readTree(content) }.getOrNull() as? ObjectNode

/** The lines of a YAML document: those before its first key, then one [Block] per top-level key. */
private class Blocks(
    val header: List<String>,
    val entries: List<Block>,
)

/**
 * A top-level key of a YAML document: [lines] from the key to the end of its value, then [gap], the
 * lines up to the next key (blank lines, comments).
 */
private class Block(
    val key: String,
    val lines: List<String>,
    val gap: List<String>,
)

/**
 * The lines of a gap that stay once the value before them changes: an indented line would belong to the
 * new value, so only blank lines and lines at the margin (comments of the next key) are kept.
 */
private fun List<String>.outsideOfValue(): List<String> = filter { it.isBlank() || !it.first().isWhitespace() }

/**
 * [text] cut into its top-level keys, or null when it cannot be edited line by line: not a single block
 * mapping of distinct plain keys at the margin, or with an anchor or alias that a changed value could
 * break.
 */
private fun blocksOf(text: String): Blocks? {
    if ('\r' in text) return null
    val yaml = Yaml(LoaderOptions())
    val events = runCatching { yaml.parse(StringReader(text)).toList() }.getOrNull() ?: return null
    if (events.count { it is DocumentStartEvent } != 1) return null
    if (events.any { it is AliasEvent || (it is NodeEvent && it.anchor != null) }) return null
    val root = runCatching { yaml.compose(StringReader(text)) }.getOrNull() as? MappingNode ?: return null
    if (root.flowStyle != DumperOptions.FlowStyle.BLOCK) return null
    val keys = root.value.map { it.keyNode as? ScalarNode ?: return null }
    if (keys.any { it.startMark.column != 0 } || keys.map { it.value }.toSet().size != keys.size) return null
    val lines = text.split("\n")
    val starts = keys.map { it.startMark.line }
    val entries =
        root.value.mapIndexed { index, tuple ->
            val start = starts[index]
            val next = starts.getOrNull(index + 1) ?: lines.size
            val end = tuple.valueNode.endMark
            var last = (if (end.column == 0) end.line - 1 else end.line).coerceIn(start, next - 1)
            // The blank lines that end a block of text separate it from what follows: they go to the gap.
            while (last > start && lines[last].isBlank()) last--
            Block(keys[index].value, lines.subList(start, last + 1), lines.subList(last + 1, next))
        }
    return Blocks(lines.subList(0, starts.firstOrNull() ?: lines.size), entries)
}

/** A `SKILL.md` cut as [io.whozoss.agentos.skill.SkillFileParser] reads it. */
private class SkillParts(
    /** The lines up to the opening `---`, included. */
    val opening: List<String>,
    val frontmatter: List<String>,
    /** The closing `---`. */
    val closing: String,
    /** The lines after the closing `---`: a blank line, then the body. */
    val rest: List<String>,
)

private fun frontmatterOf(content: String): SkillParts? {
    if (!content.trimStart().startsWith("---")) return null
    val lines = content.split("\n")
    val opening = lines.indexOfFirst { it.trim() == "---" }
    val closing =
        lines
            .drop(opening + 1)
            .indexOfFirst { it.trim() == "---" }
            .takeIf { it >= 0 }
            ?.let { it + opening + 1 }
            ?: return null
    return SkillParts(
        opening = lines.subList(0, opening + 1),
        frontmatter = lines.subList(opening + 1, closing),
        closing = lines[closing],
        rest = lines.subList(closing + 1, lines.size),
    )
}
