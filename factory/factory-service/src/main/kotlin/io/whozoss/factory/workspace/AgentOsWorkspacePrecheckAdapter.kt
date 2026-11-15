package io.whozoss.factory.workspace

import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.proxy.AgentOsUnavailableException
import mu.KotlinLogging
import org.springframework.stereotype.Component

/**
 * Read-only [WorkspacePrecheckPort] backed by the AgentOS HTTP proxy.
 *
 * It consumes only existing AgentOS surfaces:
 *  - namespace accessibility -> `GET /api/namespaces/{namespaceId}`;
 *  - Git association/checkout -> `GET /api/namespaces/{namespaceId}/git`
 *    (`NamespaceGitResource`); a 404 means the GIT plugin/association surface is
 *    unavailable;
 *  - available agents -> `GET /api/agent-configs/by-parentId/{namespaceId}`.
 *
 * It NEVER writes, and it never invents an answer from a failed read. What AgentOS says is classified:
 *  - **404 / 403**: AgentOS found nothing the caller may see (a namespace the caller cannot READ is answered 404,
 *    see `@HideOnAccessDenied`) -> "inaccessible", a missing right;
 *  - **401**: AgentOS did not accept the identity Factory forwarded -> [WorkspacePrecheckCodes.AGENTOS_AUTH_REJECTED];
 *  - **5xx, timeout, connection refused**: the prerequisite is unknown -> [WorkspacePrecheckCodes.AGENTOS_UNAVAILABLE].
 *
 * The last two are technical errors, never reported as "the namespace is not accessible": they fail the pre-check
 * (closed) with their own code so the operator looks at the right thing.
 */
@Component
class AgentOsWorkspacePrecheckAdapter(
    private val proxy: AgentOsProxyClient,
) : WorkspacePrecheckPort {

    private val logger = KotlinLogging.logger {}

    override fun isNamespaceAccessible(namespaceId: String, callerExternalUserId: String?): Boolean =
        try {
            proxy.fetchNamespace(namespaceId, callerExternalUserId) != null
        } catch (error: AgentOsUnavailableException) {
            when (error.upstreamStatus) {
                HTTP_FORBIDDEN -> {
                    logger.info { "AgentOS refused the caller on namespace '$namespaceId' (403): inaccessible" }
                    false
                }
                else -> throw technicalFailure(namespaceId, "namespace", error)
            }
        }

    override fun namespaceGitState(namespaceId: String, callerExternalUserId: String?): NamespaceGitState? {
        val raw = try {
            proxy.fetchNamespaceGit(namespaceId, callerExternalUserId)
        } catch (error: AgentOsUnavailableException) {
            if (error.upstreamStatus == HTTP_FORBIDDEN) throw inaccessible(namespaceId)
            throw technicalFailure(namespaceId, "Git association", error)
        } ?: return null
        return NamespaceGitState(
            gitAvailable = true,
            associated = raw["associated"] as? Boolean ?: false,
            checkoutStatus = raw["checkoutStatus"] as? String,
            failureReason = raw["checkoutFailureReason"] as? String,
        )
    }

    override fun availableAgents(namespaceId: String, callerExternalUserId: String?): List<String>? {
        val raw = try {
            proxy.fetchAgents(namespaceId, callerExternalUserId)
        } catch (error: AgentOsUnavailableException) {
            when (error.upstreamStatus) {
                HTTP_UNAUTHORIZED -> throw technicalFailure(namespaceId, "agent list", error)
                HTTP_FORBIDDEN -> throw inaccessible(namespaceId)
                else -> {
                    // Agent availability is the one best-effort check: an outage leaves it unverified (never
                    // assumed satisfied), and says so.
                    logger.warn(error) { "Agent list of namespace '$namespaceId' could not be read; leaving it unverified" }
                    null
                }
            }
        } ?: return null
        val items = raw as? List<*> ?: return null
        return items.mapNotNull { element ->
            val map = element as? Map<*, *> ?: return@mapNotNull null
            if (map["enabled"] as? Boolean == false) return@mapNotNull null
            (map["name"] as? String)?.takeIf { it.isNotBlank() }
        }
    }

    private fun inaccessible(namespaceId: String) = WorkspacePrecheckException(
        WorkspacePrecheckCodes.NAMESPACE_INACCESSIBLE,
        "The namespace '$namespaceId' is not accessible to the caller.",
        details = mapOf("namespaceId" to namespaceId, "remedy" to "Grant the caller READ access to the namespace."),
    )

    /** 401 -> the forwarded identity was refused; anything else (5xx, transport) -> AgentOS could not be read. */
    private fun technicalFailure(namespaceId: String, what: String, error: AgentOsUnavailableException): WorkspacePrecheckException {
        val authRejected = error.upstreamStatus == HTTP_UNAUTHORIZED
        val code = if (authRejected) WorkspacePrecheckCodes.AGENTOS_AUTH_REJECTED else WorkspacePrecheckCodes.AGENTOS_UNAVAILABLE
        logger.warn(error) { "Pre-check could not read the $what of namespace '$namespaceId' ($code, upstream=${error.upstreamStatus})" }
        return WorkspacePrecheckException(
            code,
            if (authRejected) {
                "AgentOS did not accept the identity Factory forwarded while reading the $what of namespace '$namespaceId' (HTTP 401)."
            } else {
                "AgentOS could not be read for the $what of namespace '$namespaceId'" +
                    (error.upstreamStatus?.let { " (HTTP $it)" } ?: " (unreachable)") + "."
            },
            details = mapOf(
                "namespaceId" to namespaceId,
                "upstreamStatus" to error.upstreamStatus,
                "remedy" to if (authRejected) {
                    "Check that Factory and AgentOS share the same security mode and that the run owner is a known AgentOS user."
                } else {
                    "Check that AgentOS is running and reachable from Factory, then run again."
                },
            ),
            cause = error,
        )
    }

    private companion object {
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403
    }
}
