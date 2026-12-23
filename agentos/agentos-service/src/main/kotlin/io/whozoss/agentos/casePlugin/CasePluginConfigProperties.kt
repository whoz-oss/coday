package io.whozoss.agentos.casePlugin

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Platform-level policy for the built-in `CASE` integration ([CaseToolPlugin]: `ReadCase`,
 * `FreeCaseStarter`, `FreeCaseStarterForUser`, `ShareCase`, `ClearContext`, `CompactContext`, `CurrentCase`,
 * `GetCase`, `ListCases`, `SearchCases` and `ContinueInNewCase`).
 *
 * Bound from the `agentos.case-plugin` prefix in `application.yml`. A prefix of its own, because
 * `agentos.case` is already bound to [io.whozoss.agentos.caseFlow.CaseConfigProperties].
 *
 * Two independent statements:
 * - [enabledByDefault] is purely declarative: it states **whether a platform-scoped `CASE` configuration
 *   should exist**, and [CaseIntegrationConfigSeeder] reconciles that statement at startup. It says
 *   nothing about how the tools are granted, nor about what the configuration contains once it exists.
 * - [forUserEnabled] is an instance switch on one capability: whether any `CASE` configuration provides
 *   `FreeCaseStarterForUser` (start a case for another user) at all.
 *
 * Override with environment variables:
 * - `AGENTOS_CASE_PLUGIN_ENABLED_BY_DEFAULT` (boolean, default `false`; shipped as `true`)
 * - `AGENTOS_CASE_PLUGIN_FOR_USER_ENABLED` (boolean, default `false`; shipped as `false`)
 */
@ConfigurationProperties(prefix = "agentos.case-plugin")
data class CasePluginConfigProperties(
    /**
     * When `true`, [CaseIntegrationConfigSeeder] ensures a platform-scoped
     * [io.whozoss.agentos.integrationConfig.IntegrationConfig] named
     * [CaseIntegrationConfigSeeder.DEFAULT_CONFIG_NAME] exists at startup, so that an agent only has to
     * name it in its `integrations` to receive `ReadCase`, `FreeCaseStarter`, `ShareCase`, `ClearContext`, `CompactContext`,
     * `CurrentCase`, `GetCase`, `ListCases`, `SearchCases` and `ContinueInNewCase` (continues the current case in a new case).
     *
     * The seeded configuration is **not** auto-granted: `CASE` is not an auto-grantable type
     * ([io.whozoss.agentos.integrationConfig.IntegrationsProperties.autoGrantableTypes]), and
     * should not become one, since `FreeCaseStarter` starts work. Each agent opts in explicitly.
     *
     * When `false` (the code default), nothing is seeded. An administrator creates the configuration
     * explicitly, at whatever scope suits.
     *
     * ## Two properties of the seeder this flag does NOT have
     *
     * It declares **existence, not content**. Once the configuration exists it belongs to the
     * administrator: startup never rewrites it, however far it has drifted.
     *
     * It is **create-only, never delete**. Flipping this back to `false` on an environment that was
     * already seeded leaves the configuration in place. The seeder logs a warning naming the remedy
     * rather than silently deleting data on the strength of a flag.
     */
    val enabledByDefault: Boolean = false,
    /**
     * Instance switch of the "start a case for another user" capability, the `FreeCaseStarterForUser` tool.
     *
     * Why it is off by default: with this tool, an ADMIN of a namespace starts a case **as another user**. The
     * case runs with that user's identity and connected accounts (OAuth integrations), the target user is never
     * asked, and since an ADMIN can read every case of the namespace, the caller can read the result. Until
     * admin access to other users' cases is narrowed, an instance only turns this on when it needs it (loop
     * workflows, [io.whozoss.agentos.workflow.LoopWorkflowRunnerService], start their cases this way).
     *
     * When `false` (the code and shipped default), [CaseToolPlugin] does not provide the tool at all, even to an
     * agent that names it explicitly (`CASE: [FreeCaseStarterForUser]`), and a loop run aborts with an error
     * naming [PROPERTY_FOR_USER_ENABLED]. The other `CASE` tools, `FreeCaseStarter` included, are unaffected.
     *
     * When `true`, behaviour is unchanged: the caller must be ADMIN of the namespace, the target must have
     * access to it and the agent must be deployed to the target ([CaseStarterService]).
     *
     * An instance setting rather than a parameter of the `CASE` configuration, because such a configuration may
     * be created by a namespace admin or a user, whereas enabling this capability is the operator's decision.
     */
    val forUserEnabled: Boolean = false,
) {
    companion object {
        /** The Spring property of [forUserEnabled], named in the errors that tell an operator how to enable it. */
        const val PROPERTY_FOR_USER_ENABLED = "agentos.case-plugin.for-user-enabled"

        /** The environment variable overriding [PROPERTY_FOR_USER_ENABLED]. */
        const val ENV_FOR_USER_ENABLED = "AGENTOS_CASE_PLUGIN_FOR_USER_ENABLED"
    }
}
