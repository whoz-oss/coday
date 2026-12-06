package io.whozoss.agentos.plugin.filesystem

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
