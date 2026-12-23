package io.whozoss.factory.proxy

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.web.client.RestClient

/**
 * Strongly-typed binding of the `factory.proxy.*` configuration tree.
 *
 * Mirrors the `AGENTOS_URL` environment variable the Node dashboard read to
 * reach AgentOS.
 */
@ConfigurationProperties(prefix = "factory.proxy")
data class ProxyProperties(
    val agentosUrl: String = "http://localhost:8080",
    /**
     * Shared gateway token AgentOS requires (auth mode) before it reads the `X-External-User-Id`
     * Factory sends. Empty: not sent (AgentOS in local mode).
     */
    val agentosGatewayToken: String = "",
) {
    /** [builder] with the gateway token as a default header of every call, when one is configured. */
    fun withGatewayToken(builder: RestClient.Builder): RestClient.Builder =
        if (agentosGatewayToken.isBlank()) builder else builder.defaultHeader(GATEWAY_TOKEN_HEADER, agentosGatewayToken)

    companion object {
        const val GATEWAY_TOKEN_HEADER = "X-Gateway-Token"
    }
}
