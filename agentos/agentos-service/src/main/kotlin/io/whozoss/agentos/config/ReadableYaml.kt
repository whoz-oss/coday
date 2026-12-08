package io.whozoss.agentos.config

import org.snakeyaml.engine.v2.api.DumpSettings
import org.snakeyaml.engine.v2.common.ScalarStyle
import org.snakeyaml.engine.v2.common.SpecVersion
import org.yaml.snakeyaml.nodes.NodeId
import org.yaml.snakeyaml.nodes.Tag
import org.yaml.snakeyaml.resolver.Resolver
import tools.jackson.core.JsonGenerator
import tools.jackson.core.ObjectWriteContext
import tools.jackson.core.io.IOContext
import tools.jackson.databind.cfg.DateTimeFeature
import tools.jackson.dataformat.yaml.YAMLFactory
import tools.jackson.dataformat.yaml.YAMLFactoryBuilder
import tools.jackson.dataformat.yaml.YAMLGenerator
import tools.jackson.dataformat.yaml.YAMLMapper
import tools.jackson.dataformat.yaml.YAMLWriteFeature
import tools.jackson.dataformat.yaml.util.StringQuotingChecker
import java.io.Writer

/**
 * Decides whether a string must be quoted to survive a YAML round-trip.
 *
 * A string is left unquoted only when the SnakeYAML [Resolver] resolves it back to a string. Numbers in any
 * notation, booleans, null, timestamps and the merge key are therefore quoted, which the default Jackson checker
 * does not do for numbers.
 */
internal object ReadableYamlQuotingChecker : StringQuotingChecker() {
    private const val serialVersionUID = 1L

    private val resolver = Resolver()

    private fun resolvesToNonString(value: String): Boolean = resolver.resolve(NodeId.scalar, value, true) != Tag.STR

    override fun needToQuoteName(name: String): Boolean = isReservedKeyword(name) || nameHasQuotableChar(name) || resolvesToNonString(name)

    override fun needToQuoteValue(value: String): Boolean =
        isReservedKeyword(value) || valueHasQuotableChar(value) || resolvesToNonString(value)
}

/**
 * [YAMLGenerator] that chooses the scalar style of each value while serializing, for readable output:
 * block literals for multiline text, plain scalars when the value reads back as the same string,
 * quotes otherwise, and an empty plain scalar (bare key) for null.
 */
internal class ReadableYamlGenerator(
    writeContext: ObjectWriteContext,
    ioContext: IOContext,
    streamWriteFeatures: Int,
    yamlFeatures: Int,
    quotingChecker: StringQuotingChecker?,
    out: Writer,
    version: SpecVersion?,
    dumpSettings: DumpSettings?,
) : YAMLGenerator(
        writeContext,
        ioContext,
        streamWriteFeatures,
        yamlFeatures,
        quotingChecker,
        out,
        version,
        dumpSettings,
    ) {
    override fun writeNull(): JsonGenerator {
        _verifyValueWrite("write null value")
        _writeScalar("", "object", ScalarStyle.PLAIN)
        return this
    }

    override fun writeString(text: String?): JsonGenerator {
        if (text == null) return writeNull()
        _verifyValueWrite("write String value")
        _writeScalar(text, "string", styleOf(text))
        return this
    }

    private fun styleOf(text: String): ScalarStyle =
        when {
            text.isEmpty() -> ScalarStyle.DOUBLE_QUOTED

            // A block scalar would normalize these line breaks to LF.
            text.any { it in NON_LF_LINE_BREAKS } -> ScalarStyle.DOUBLE_QUOTED

            // The emitter falls back to a quoted style when a literal cannot hold the text.
            text.contains('\n') -> ScalarStyle.LITERAL

            // A plain scalar would lose a leading or trailing tab.
            text.contains('\t') -> ScalarStyle.DOUBLE_QUOTED

            _quotingChecker.needToQuoteValue(text) -> ScalarStyle.DOUBLE_QUOTED

            // The emitter still quotes when plain is not allowed (leading/trailing spaces, leading indicator...).
            else -> ScalarStyle.PLAIN
        }

    private companion object {
        const val NON_LF_LINE_BREAKS = "\r\u0085\u2028\u2029"
    }
}

/** [YAMLFactory] producing [ReadableYamlGenerator]s. */
internal class ReadableYamlFactory(
    builder: YAMLFactoryBuilder,
) : YAMLFactory(builder) {
    override fun _createGenerator(
        writeCtxt: ObjectWriteContext,
        ioCtxt: IOContext,
        out: Writer,
    ): YAMLGenerator =
        ReadableYamlGenerator(
            writeCtxt,
            ioCtxt,
            writeCtxt.getStreamWriteFeatures(_streamWriteFeatures),
            writeCtxt.getFormatWriteFeatures(_formatWriteFeatures),
            _quotingChecker,
            out,
            _version,
            _dumpSettings,
        )

    // Required: YAMLFactory.copy() refuses subclasses that do not override it.
    override fun copy(): YAMLFactory = ReadableYamlFactory(rebuild())
}

/**
 * Builds the [ObjectMapper] used to export entities (agent configs, integration configs, prompts, skills)
 * as human-readable YAML that re-imports to exactly the same values and types.
 *
 * - Multiline strings are written as literal block scalars (`|-`, `|`, `|+` per trailing newlines).
 * - Strings are plain when the YAML reader resolves them back to the same string, double-quoted otherwise
 *   (`true`, `123`, `0x1F`, `2024-01-01`, empty string, leading or trailing whitespace...).
 *   Strings containing CR or other non-LF line breaks, or tabs, stay double-quoted.
 * - Null is a bare key (`FILES:`), distinct from an empty list (`FILES: []`) and from an absent key.
 * - Long values are not folded, list items are indented under their key, no `---` marker.
 * - Dates are written as ISO-8601 strings (java.time support is built into Jackson 3).
 * - Used for the agent configs, integration configs, prompts and skills exports.
 */
fun yamlExportObjectMapper(): YAMLMapper =
    YAMLMapper
        .builder(
            ReadableYamlFactory(
                YAMLFactory
                    .builder()
                    .disable(YAMLWriteFeature.WRITE_DOC_START_MARKER)
                    .disable(YAMLWriteFeature.SPLIT_LINES)
                    .enable(YAMLWriteFeature.INDENT_ARRAYS_WITH_INDICATOR)
                    .stringQuotingChecker(ReadableYamlQuotingChecker),
            ),
        ).disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
        .build()
