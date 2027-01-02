package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.authSetting.AuthSettingService
import io.whozoss.agentos.logging.warnSafe
import mu.KLogging
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Marks a case ([Case.usedPersonalIntegration]) the first time a credential of a user-scoped Auth Setting, that is the
 * user's own account, is handed to an integration while the case runs.
 *
 * It is called from the credential provider of a run ([io.whozoss.agentos.agent.AgentServiceImpl]), which is the one
 * place where every integration gets its credential, so no plugin and no SDK type has to change. The provider runs when
 * the integration first needs the credential (when it connects, or on its first tool call), never when the tools are
 * only listed: a case whose agent never uses the integration is not marked.
 *
 * Cheap by design: once a case is marked the answer is a single read of the case, and a shared setting costs one read of
 * the settings visible to the user. A failure is logged with ids only and never reaches the run.
 */
@Service
class PersonalIntegrationUseRecorder(
    private val authSettingService: AuthSettingService,
    private val caseRepository: CaseRepository,
) {
    fun record(
        caseId: UUID,
        namespaceId: UUID,
        userId: UUID,
        authSettingName: String,
    ) {
        try {
            val case = caseRepository.findByIds(listOf(caseId)).firstOrNull()
            if (case != null &&
                !case.usedPersonalIntegration &&
                authSettingService.hasUserScopedLayer(namespaceId, userId, authSettingName)
            ) {
                caseRepository.saveChange(case) { it.copy(usedPersonalIntegration = true) }
                logger.debug { "Case $caseId used a personal integration" }
            }
        } catch (e: Exception) {
            logger.warnSafe(e) { "Could not record the use of a personal integration for case $caseId" }
        }
    }

    private companion object : KLogging()
}
