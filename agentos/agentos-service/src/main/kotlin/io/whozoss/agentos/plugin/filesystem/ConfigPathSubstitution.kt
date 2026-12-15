package io.whozoss.agentos.plugin.filesystem

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import tools.jackson.databind.node.StringNode

/**
 * Token an `IntegrationConfig`'s parameters may carry to stand for the namespace's configuration
 * directory. Lets a committed YAML reference paths relative to wherever the repo happens to be
 * checked out, instead of hardcoding an absolute path that is only valid on the machine that wrote it.
 *
 * It is resolved **per agent run, for configs of every origin** (filesystem, persisted through the
 * API, platform), by [io.whozoss.agentos.integrationConfig.NamespaceConfigPathRunIntegration], and
 * what it stands for is decided by [io.whozoss.agentos.integrationConfig.NamespaceConfigPathResolver].
 * It is no longer substituted when a filesystem YAML file is loaded: the filesystem cache keeps the
 * raw token, so that the value can depend on the run (see the resolver) instead of being frozen in a
 * cache shared by every case of the namespace.
 *
 * Substitution is a plain textual replacement, positional and repeatable within a value
 * (e.g. `--config={{NAMESPACE_CONFIG_PATH}}/settings.json`) — never a prefix-only rule.
 * No path normalization is applied: `{{NAMESPACE_CONFIG_PATH}}/../scripts` resolves to
 * `<configPath>/../scripts` literally. Downstream consumers (`Path.of`, `File`,
 * `canonicalPath`, `BashConfigParser`'s own traversal check) resolve `..` themselves.
 *
 * Only the `parameters` of an integration are substituted — never its name, type or description,
 * which have no path semantics. The exchange tokens of
 * [io.whozoss.agentos.exchange.ExchangeIntegrationTypes] share the same spelling convention and the
 * same lifecycle, with their own customizer.
 */
const val NAMESPACE_CONFIG_PATH_TOKEN = "{{NAMESPACE_CONFIG_PATH}}"

/**
 * The reverse of the run-time substitution: puts [NAMESPACE_CONFIG_PATH_TOKEN] back wherever
 * [configPath] appears in a text node of [node], so a config rendered for its file carries the portable
 * token rather than this host's path (a database copy saved with the path spelled out, for instance).
 *
 * Only a whole path is replaced: an occurrence preceded by a character of a path (`/repo/cfg` inside
 * `/backup/repo/cfg`), or followed by one that would continue its last segment (`/repo/cfg` inside
 * `/repo/cfg-old`), is left alone.
 */
fun tokenizeConfigPath(
    node: JsonNode?,
    configPath: String,
): JsonNode? {
    val occurrence = Regex("(?<![A-Za-z0-9._/-])" + Regex.escape(configPath) + "(?![A-Za-z0-9._-])")

    fun walk(current: JsonNode?): JsonNode? =
        when (current) {
            is StringNode -> {
                StringNode.valueOf(current.textValue().replace(occurrence) { NAMESPACE_CONFIG_PATH_TOKEN })
            }

            is ObjectNode -> {
                JsonNodeFactory.instance.objectNode().also { result ->
                    current.properties().forEach { (key, value) -> result.set(key, walk(value)) }
                }
            }

            is ArrayNode -> {
                JsonNodeFactory.instance.arrayNode().also { result -> current.forEach { result.add(walk(it)) } }
            }

            else -> {
                current
            }
        }
    return if (configPath.isEmpty()) node else walk(node)
}
