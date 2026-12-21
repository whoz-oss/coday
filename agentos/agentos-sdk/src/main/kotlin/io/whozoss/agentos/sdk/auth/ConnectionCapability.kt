package io.whozoss.agentos.sdk.auth

import io.whozoss.agentos.sdk.credential.Credential

/** Host-installed connection binding; never construct from tool arguments or integration JSON.
 * The trusted transport checks the final destination and obtains its credential in one operation.
 * In-process plugins remain trusted code, not a sandbox.
 */
interface ConnectionCapability {
    fun authorize(destination: String): Credential?
    fun requireActive()
    fun isGoverned(): Boolean = true

    /**
     * The services the platform policy lets this connection use, each with the OAuth scopes it needs.
     *
     * The values come from the server configuration of the policy that governs the bound Auth Setting,
     * narrowed to the services whose scopes the Auth Setting requests. A plugin keeps no scope list of its own:
     * it asks the host which services exist and what each one needs. Empty when the connection is not governed
     * by a policy that declares services.
     */
    fun allowedServiceScopes(): Map<String, Set<String>> = emptyMap()

    /**
     * The HTTPS origins (`https://host:port`) the platform policy allows for resource requests of this
     * connection. Empty when the connection is not governed by a policy that declares origins.
     */
    fun allowedResourceOrigins(): Set<String> = emptySet()

    /**
     * The endpoint of each service that the platform policy reaches through another protocol than the resource
     * origins (an MCP server, for instance), by service name. Only the services offered to the bound Auth Setting, and
     * endpoints that are no service of the policy (an auxiliary server), are listed. Empty when none is configured: the
     * plugin then uses [allowedResourceOrigins].
     */
    fun allowedServiceEndpoints(): Map<String, String> = emptyMap()
}
