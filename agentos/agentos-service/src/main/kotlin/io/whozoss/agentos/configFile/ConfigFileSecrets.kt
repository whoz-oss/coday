package io.whozoss.agentos.configFile

import tools.jackson.databind.JsonNode

/*
 * What a config file must not hold: it is meant to be committed, so a credential written in it ends up in
 * the history of a repository. Stricter than the policy of the config agent
 * (io.whozoss.agentos.configAgent.ConfigSecretPolicy), which matches exact key names: a key that only
 * contains a credential word (GITHUB_PERSONAL_ACCESS_TOKEN, X-API-Key, jiraToken), or a value shaped like
 * a known token, is refused too. Only non-blank text values count; a number such as `maxTokens: 4000`
 * never does.
 */

/** Words that, inside a parameter's name, say it holds a credential; compared in lower case. */
private val CREDENTIAL_WORDS =
    listOf(
        "token",
        "secret",
        "password",
        "passwd",
        "passphrase",
        "credential",
        "apikey",
        "api-key",
        "api_key",
        "privatekey",
        "private-key",
        "private_key",
        "bearer",
        "authorization",
    )

/** Prefixes of well-known tokens: GitHub, OpenAI and Anthropic keys, Slack, AWS access keys, JWTs. */
private val TOKEN_SHAPE =
    Regex("^(gh[pousr]_|github_pat_|sk-[A-Za-z0-9]|xox[abposr]-|AKIA[0-9A-Z]{12}|eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.)")

/** A value that only names an AgentOS token (`{{CASE_EXCHANGE}}`…) holds no credential. */
private val TOKEN_REFERENCE = Regex("^\\{\\{[A-Z0-9_]+}}$")

/** Whether a parameter, flag or variable named [name] holds a credential: its name contains a credential word. */
internal fun isCredentialName(name: String): Boolean {
    val lower = name.lowercase()
    return CREDENTIAL_WORDS.any { it in lower }
}

/** Whether [text] only names an AgentOS token (`{{CASE_EXCHANGE}}`…), which holds no credential. */
internal fun isTokenReference(text: String): Boolean = TOKEN_REFERENCE.matches(text.trim())

/**
 * The parameters of an integration that look like a credential in clear, as dotted paths
 * (`env.GITHUB_PERSONAL_ACCESS_TOKEN`, `headers.X-API-Key`). An array element counts under the name of
 * its array.
 */
internal fun credentialParameters(parameters: JsonNode?): List<String> {
    val found = mutableListOf<String>()

    fun walk(
        node: JsonNode,
        path: String,
        name: String,
    ) {
        when {
            node.isObject -> {
                node
                    .properties()
                    .forEach { (key, value) -> walk(value, if (path.isEmpty()) key else "$path.$key", key) }
            }

            node.isArray -> {
                node.forEachIndexed { index, value -> walk(value, "$path[$index]", name) }
            }

            node.isTextual -> {
                val text = node.textValue().trim()
                if (text.isNotEmpty() && !isTokenReference(text) &&
                    (isCredentialName(name) || TOKEN_SHAPE.containsMatchIn(text))
                ) {
                    found += path
                }
            }
        }
    }
    parameters?.let { walk(it, "", "") }
    return found
}
