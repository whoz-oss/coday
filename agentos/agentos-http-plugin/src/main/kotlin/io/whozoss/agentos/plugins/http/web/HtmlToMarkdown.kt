package io.whozoss.agentos.plugins.http.web

import com.vladsch.flexmark.html2md.converter.FlexmarkHtmlConverter
import mu.KLogging
import org.jsoup.Jsoup

/**
 * HTML to Markdown for the `WEB_FETCH` tool. The page is first cleaned of what carries no text for a reader (scripts,
 * styles, frames, embedded objects, vector graphics, metadata), then converted by flexmark. Nothing is executed and
 * nothing is fetched: images and links stay references.
 *
 * A page the converter cannot handle (pathological nesting, for instance) falls back to its plain text rather than
 * failing the tool.
 */
internal object HtmlToMarkdown : KLogging() {

    private const val NOISE = "script, style, noscript, template, iframe, object, embed, svg, canvas, link, meta"

    fun convert(html: String): String {
        val document = Jsoup.parse(html)
        document.select(NOISE).remove()
        return try {
            FlexmarkHtmlConverter.builder().build().convert(document.body().html()).trim()
        } catch (e: RuntimeException) {
            logger.debug { "HTML conversion failed (${e::class.simpleName}): falling back to text" }
            document.text().trim()
        } catch (e: StackOverflowError) {
            logger.debug { "HTML conversion failed (${e::class.simpleName}): falling back to text" }
            document.text().trim()
        }
    }
}
