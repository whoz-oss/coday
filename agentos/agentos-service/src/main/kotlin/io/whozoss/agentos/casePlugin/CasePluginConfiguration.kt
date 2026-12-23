package io.whozoss.agentos.casePlugin

import io.whozoss.agentos.caseFlow.CaseContinuationService
import io.whozoss.agentos.sdk.tool.ToolPlugin
import io.whozoss.agentos.user.UserService
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Lazy

/**
 * Spring configuration for the CASE internal integration ([CaseToolPlugin]: `ReadCase`,
 * `FreeCaseStarter`, `FreeCaseStarterForUser`, `ShareCase`, `ClearContext`, `CompactContext`, `CurrentCase`,
 * `GetCase`, `ListCases`, `SearchCases` and `ContinueInNewCase`).
 * The two context tools and `CurrentCase` are stateless and need no service.
 *
 * Declared in a dedicated `@Configuration` class (mirroring
 * [io.whozoss.agentos.redirect.RedirectConfiguration] and
 * [io.whozoss.agentos.userGroup.UserGroupToolPluginConfiguration]) to avoid a circular Spring
 * dependency: `ToolRegistryService` collects every `ToolPlugin` bean, and `CaseService` reaches it
 * through `AgentService`.
 *
 * All functional logic lives in services, injected here and wired into the plugin. This class contains no
 * business logic, it only binds dependencies:
 * - [CaseToolService]: the read side (`ReadCase`, `GetCase`): existence, namespace isolation and Case READ. It injects
 *   repositories rather than `CaseService`, which would close the cycle.
 * - [CaseStarterService]: the start side. It is safe to inject: it reaches `CaseService` through a `@Lazy`
 *   proxy.
 * - [CaseSharingService]: the share side (`ShareCase`). Like [CaseToolService], it injects repositories rather than
 *   `CaseService`.
 * - [CaseHistoryService]: the past cases (`ListCases`, `SearchCases`). Like [CaseToolService], it injects
 *   repositories and services rather than `CaseService`.
 * - [CaseContinuationService]: the continuation (`ContinueInNewCase`). It depends on `CaseService`, so it is injected
 *   `@Lazy` here, as [CaseStarterService] does with `CaseService`, to avoid closing the
 *   `CaseService -> AgentService -> ToolRegistryService -> plugins` cycle.
 * - [UserService]: resolves the calling user of `ContinueInNewCase`.
 * - [CasePluginConfigProperties]: the instance switch of `FreeCaseStarterForUser`
 *   ([CasePluginConfigProperties.forUserEnabled]).
 */
@Configuration
class CasePluginConfiguration(
    private val caseToolService: CaseToolService,
    private val caseStarterService: CaseStarterService,
    private val caseSharingService: CaseSharingService,
    private val caseHistoryService: CaseHistoryService,
    @Lazy private val caseContinuationService: CaseContinuationService,
    private val userService: UserService,
    private val casePluginConfigProperties: CasePluginConfigProperties,
) {
    @Bean
    fun caseToolPlugin(): ToolPlugin =
        CaseToolPlugin(
            caseEventsLoader = caseToolService::findCaseEvents,
            caseStarterService = caseStarterService,
            caseSharingService = caseSharingService,
            caseHistoryService = caseHistoryService,
            caseToolService = caseToolService,
            caseContinuationService = caseContinuationService,
            userService = userService,
            forUserEnabled = casePluginConfigProperties.forUserEnabled,
        )
}
