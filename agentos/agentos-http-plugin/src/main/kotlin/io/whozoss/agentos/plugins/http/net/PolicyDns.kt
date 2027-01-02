package io.whozoss.agentos.plugins.http.net

import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * A host the [OutboundUrlPolicy] refuses to connect to: an internal host name, or a name whose addresses all fall in
 * restricted ranges. A subtype of [UnknownHostException] so that every caller of a [Dns] keeps handling it as before,
 * while a tool can tell a policy refusal from a name that simply does not exist.
 */
class DisallowedAddressException(message: String) : UnknownHostException(message)

/**
 * DNS resolver that keeps only the addresses the [OutboundUrlPolicy] allows, so that the addresses actually
 * connected to are the ones checked: a public host name resolving to a private range, at any lookup, is refused with
 * a [DisallowedAddressException]. Internal host names are refused before any lookup is made. When the explicit
 * unsecure policy is enabled, address restrictions are relaxed for the shared HTTP/HTTPS DNS resolver as documented by
 * [OutboundUrlPolicy].
 */
class PolicyDns(
    private val policy: OutboundUrlPolicy,
    private val delegate: Dns = Dns.SYSTEM,
) : Dns {

    override fun lookup(hostname: String): List<InetAddress> {
        if (policy.isDisallowedHostName(hostname)) {
            throw DisallowedAddressException("host '$hostname' is an internal name that is not allowed")
        }
        val allowed = delegate.lookup(hostname).filterNot(policy::isDisallowedAddress)
        if (allowed.isEmpty()) {
            throw DisallowedAddressException("host '$hostname' resolves only to disallowed addresses")
        }
        return allowed
    }
}
