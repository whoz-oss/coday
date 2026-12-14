package io.whozoss.agentos.caseDebugExport

import io.whozoss.agentos.configFile.credentialParameters
import io.whozoss.agentos.configFile.isCredentialName
import io.whozoss.agentos.configFile.isTokenReference
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import tools.jackson.databind.node.StringNode

/** What replaces a credential in the parameters of an exported integration. */
internal const val REDACTED = "<redacted>"

/** A command-line flag alone (`--api-key`, `-token`): the element after it is its value. */
private val FLAG = Regex("^-{1,2}([A-Za-z0-9_.-]+)$")

/** A flag or a variable with its value (`--api-key=abc`, `GITHUB_TOKEN=abc`, as in `docker run -e`). */
private val ASSIGNMENT = Regex("^(-{0,2}[A-Za-z_][A-Za-z0-9_.-]*=)(.+)$", RegexOption.DOT_MATCHES_ALL)

/** The password of a URL (`postgres://user:secret@host`). */
private val URL_PASSWORD = Regex("([A-Za-z][A-Za-z0-9+.-]*://[^/\\s:@]+:)([^@\\s/]+)(@)")

/** A query parameter of a URL (`?access_token=abc`). */
private val QUERY_PARAMETER = Regex("([?&])([^=&#\\s]+)=([^&#\\s]+)")

/**
 * The [parameters] of an integration with every value that looks like a credential masked, and the dotted paths of
 * those values (`env.GITHUB_PERSONAL_ACCESS_TOKEN`, `headers.X-API-Key`, `args[3]`).
 *
 * A value is replaced by [REDACTED] whole when config files would refuse it ([credentialParameters]: a key that
 * contains a credential word, or a value shaped like a known token), or when it follows a credential flag in a list of
 * command arguments (`["--api-key", "abc"]`). Inside other text values, only the credential part is masked: the
 * value of a credential flag or variable (`--token=abc`, `GITHUB_TOKEN=abc`), the password of a URL, and the query
 * parameters of a URL named like a credential.
 *
 * It stays a heuristic: a credential under an ordinary name, in an ordinary shape, is kept. [parameters] itself is left
 * untouched.
 */
internal fun redactCredentials(parameters: JsonNode?): Pair<JsonNode?, List<String>> {
    if (parameters == null) return null to emptyList()
    val whole = credentialParameters(parameters).toSet()
    val redacted = LinkedHashSet<String>()

    fun walk(
        node: JsonNode,
        path: String,
        afterCredentialFlag: Boolean,
    ): JsonNode =
        when {
            node.isObject -> {
                val copy = (node as ObjectNode).objectNode()
                node.properties().forEach { (key, value) ->
                    copy.set(
                        key,
                        walk(value, if (path.isEmpty()) key else "$path.$key", afterCredentialFlag = false),
                    )
                }
                copy
            }

            node.isArray -> {
                val copy = (node as ArrayNode).arrayNode()
                var previousIsCredentialFlag = false
                node.forEachIndexed { index, value ->
                    copy.add(walk(value, "$path[$index]", previousIsCredentialFlag))
                    previousIsCredentialFlag = value.isTextual && isCredentialFlag(value.textValue())
                }
                copy
            }

            node.isTextual -> {
                val text = node.textValue()
                val masked =
                    when {
                        path in whole -> REDACTED
                        afterCredentialFlag && text.isNotBlank() && !text.startsWith("-") && !isTokenReference(text) -> REDACTED
                        else -> maskInText(text)
                    }
                if (masked == text) {
                    node
                } else {
                    redacted += path
                    StringNode(masked)
                }
            }

            else -> {
                node
            }
        }
    return walk(parameters, "", afterCredentialFlag = false) to redacted.toList()
}

private fun isCredentialFlag(text: String): Boolean = FLAG.matchEntire(text.trim())?.let { isCredentialName(it.groupValues[1]) } == true

/** [text] with the credential parts it holds masked: a credential assignment, URL passwords, credential query parameters. */
private fun maskInText(text: String): String {
    ASSIGNMENT.matchEntire(text.trim())?.let { match ->
        val (name, value) = match.destructured
        if (isCredentialName(name) && !isTokenReference(value) && !value.contains("://")) return name + REDACTED
    }
    val withoutPasswords = URL_PASSWORD.replace(text) { it.groupValues[1] + REDACTED + it.groupValues[3] }
    return QUERY_PARAMETER.replace(withoutPasswords) { match ->
        val (separator, name, value) = match.destructured
        if (isCredentialName(name) && !isTokenReference(value)) "$separator$name=$REDACTED" else match.value
    }
}
