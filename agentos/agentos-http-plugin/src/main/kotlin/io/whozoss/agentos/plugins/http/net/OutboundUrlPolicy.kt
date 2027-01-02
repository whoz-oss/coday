package io.whozoss.agentos.plugins.http.net

import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException

/**
 * Static (DNS-free) policy deciding which URLs the plugin may call.
 *
 * A URL passes when it is absolute, uses `https`, carries no userinfo, has a non-blank host that is neither an
 * internal host name (see [isDisallowedHostName]) nor a literal IP address of a restricted range (see
 * [isDisallowedAddress]), and is accepted by the OkHttp parser (a port above 65535 passes [URI] but not the HTTP
 * client).
 *
 * Restricted addresses are the loopback, unspecified, "this network" (0.0.0.0/8), link-local (which covers the
 * cloud metadata address), site-local (RFC 1918), carrier-grade NAT (100.64/10), multicast, broadcast and reserved
 * (240.0.0.0/4), documentation, benchmarking and IETF-protocol IPv4 ranges, and every IPv6 address outside the public
 * unicast space 2000::/3, plus the IETF-protocol (which holds Teredo) and documentation blocks inside it. Addresses
 * that embed an IPv4 address (IPv4-mapped, IPv4-translated, NAT64 `64:ff9b::/96` and 6to4 `2002::/16`) are judged by
 * the IPv4 address they carry.
 *
 * Host names are NOT resolved here: [isDisallowedAddress] is the hook the HTTP layer applies to every resolved
 * address at connection time ([PolicyDns]). A host that is an IP literal never reaches the resolver, so this static
 * check is the only one that sees it: callers must validate every URL they are about to call, redirect targets
 * included.
 *
 * A [UrlCheck.Rejected] reason never echoes the URL itself: userinfo or a query string may carry
 * credentials and the reason ends up in exception messages and logs.
 *
 * @param allowUnsecure legacy switch of the `HTTP_API` integrations: accepts plain `http` URLs and relaxes the
 *   restricted-address checks so local and private-network destinations can be reached. It is the default of the two
 *   finer switches below. The OkHttp DNS policy is shared by HTTP and HTTPS and cannot distinguish the request
 *   scheme, so this opt-in deliberately relaxes address checks for both schemes. All other URL protections remain
 *   active.
 * @param allowPlainHttp accepts plain `http` URLs, whatever the address rules are.
 * @param allowPrivateAddresses lets restricted addresses and internal host names through.
 */
open class OutboundUrlPolicy(
    allowUnsecure: Boolean = false,
    private val allowPlainHttp: Boolean = allowUnsecure,
    private val allowPrivateAddresses: Boolean = allowUnsecure,
) {

    open fun validate(url: String): UrlCheck {
        val uri = parse(url) ?: return UrlCheck.Rejected("is not a valid URL")
        if (!uri.isAbsolute) return UrlCheck.Rejected("must be an absolute URL")
        if (uri.rawUserInfo != null) return UrlCheck.Rejected("must not contain userinfo (credentials)")
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return UrlCheck.Rejected("has no host")
        val isPlainHttp = allowPlainHttp && uri.scheme.equals(HTTP, ignoreCase = true)
        if (!uri.scheme.equals(HTTPS, ignoreCase = true) && !isPlainHttp) {
            return UrlCheck.Rejected("must use the https scheme, got '${uri.scheme}'")
        }
        val hostCheck = checkHost(uri, host)
        if (hostCheck is UrlCheck.Rejected) return hostCheck
        return checkClientAccepts(url, uri)
    }

    /**
     * OkHttp parses more strictly than [URI] (a port above 65535, for instance): a URL it refuses would throw
     * when the request is built, past every configuration check, so it is refused here with OkHttp's reason,
     * which names the offending host or port and never the whole URL.
     */
    private fun checkClientAccepts(url: String, uri: URI): UrlCheck =
        try {
            url.toHttpUrl()
            UrlCheck.Ok(uri)
        } catch (e: IllegalArgumentException) {
            UrlCheck.Rejected("is not a URL the HTTP client accepts (${e.message})")
        }

    /**
     * Returns true when [address] belongs to a range the plugin must never connect to.
     * Reused by the DNS hook so that a public host name resolving to an internal address is refused.
     */
    open fun isDisallowedAddress(address: InetAddress): Boolean {
        if (allowPrivateAddresses) return false
        return when (val effective = embeddedIpv4(address) ?: address) {
            is Inet4Address -> isRestrictedIpv4(effective)
            is Inet6Address -> isRestrictedIpv6(effective)
            else -> true
        }
    }

    /**
     * Returns true for a host name that designates the local machine or an internal network by convention:
     * `localhost` and `*.localhost`, `*.local`, `*.internal` (which covers the cloud metadata name) and the bare
     * `metadata` alias. The check is static, so such a name is refused before any lookup is made.
     */
    open fun isDisallowedHostName(host: String): Boolean {
        if (allowPrivateAddresses) return false
        val name = normalizeHost(host)
        return name in DENIED_NAMES || DENIED_SUFFIXES.any { name.endsWith(it) }
    }

    private fun checkHost(uri: URI, host: String): UrlCheck {
        if (isDisallowedHostName(host)) {
            return if (normalizeHost(host) == LOCALHOST) {
                UrlCheck.Rejected("'localhost' is not allowed")
            } else {
                UrlCheck.Rejected("host '$host' is an internal name that is not allowed")
            }
        }
        return when (val literal = classifyLiteral(host)) {
            HostLiteral.NotLiteral -> UrlCheck.Ok(uri)
            HostLiteral.Malformed -> UrlCheck.Rejected("host '$host' is not a valid IP literal")
            is HostLiteral.Literal ->
                if (isDisallowedAddress(literal.address)) {
                    UrlCheck.Rejected("host '$host' is a private, loopback, link-local or otherwise reserved address")
                } else {
                    UrlCheck.Ok(uri)
                }
        }
    }

    private fun parse(url: String): URI? =
        try {
            URI(url)
        } catch (e: URISyntaxException) {
            null
        }

    /**
     * Classifies a host that looks like an IP literal (with or without IPv6 brackets) without any lookup:
     * [InetAddress.ofLiteral] parses strictly and never consults the name service, unlike `getByName`,
     * which resolves a malformed IPv4-looking host as a name. The zone id of a scoped IPv6 literal
     * (`fe80::1%eth0`, `%25` once URL-encoded) is dropped before parsing so the address itself is classified.
     * A literal the JDK cannot parse is [HostLiteral.Malformed]: a deny-list policy rejects what it cannot classify.
     */
    private fun classifyLiteral(host: String): HostLiteral {
        val bare = host.removePrefix("[").removeSuffix("]")
        if (!isIpLiteral(bare)) return HostLiteral.NotLiteral
        return try {
            HostLiteral.Literal(InetAddress.ofLiteral(bare.substringBefore(IPV6_ZONE_DELIMITER)))
        } catch (e: IllegalArgumentException) {
            HostLiteral.Malformed
        }
    }

    private fun isIpLiteral(host: String): Boolean =
        host.contains(':') || host.all { it.isDigit() || it == '.' }

    private fun normalizeHost(host: String): String =
        host.trim().removePrefix("[").removeSuffix("]").trimEnd('.').lowercase()

    /**
     * The IPv4 address an IPv6 address carries, for the forms whose reachability is the one of that IPv4 address:
     * IPv4-mapped (`::ffff:a.b.c.d`), IPv4-translated (`::ffff:0:a.b.c.d`), the well-known NAT64 prefix
     * (`64:ff9b::/96`) and 6to4 (`2002:aabb:ccdd::/48`, the address sits in bytes 2 to 5). Null for any other address.
     */
    private fun embeddedIpv4(address: InetAddress): Inet4Address? {
        val bytes = (address as? Inet6Address)?.address
        val offset = when {
            bytes == null -> null
            isIpv4Mapped(bytes) || isIpv4Translated(bytes) || isWellKnownNat64(bytes) -> IPV4_TAIL_OFFSET
            isSixToFour(bytes) -> SIX_TO_FOUR_OFFSET
            else -> null
        }
        return if (bytes == null || offset == null) {
            null
        } else {
            InetAddress.getByAddress(bytes.copyOfRange(offset, offset + IPV4_LENGTH)) as Inet4Address
        }
    }

    private fun isIpv4Mapped(b: ByteArray): Boolean =
        b.isZero(0, 10) && b.at(10) == 0xFF && b.at(11) == 0xFF

    /** `::ffff:0:a.b.c.d` (RFC 2765 SIIT). */
    private fun isIpv4Translated(b: ByteArray): Boolean =
        b.isZero(0, 8) && b.at(8) == 0xFF && b.at(9) == 0xFF && b.at(10) == 0 && b.at(11) == 0

    /** `64:ff9b::/96` (RFC 6052). */
    private fun isWellKnownNat64(b: ByteArray): Boolean =
        b.at(0) == 0x00 && b.at(1) == 0x64 && b.at(2) == 0xFF && b.at(3) == 0x9B && b.isZero(4, 12)

    private fun isSixToFour(b: ByteArray): Boolean = b.at(0) == 0x20 && b.at(1) == 0x02

    private fun isRestrictedIpv4(address: Inet4Address): Boolean =
        address.isLoopbackAddress ||
            address.isAnyLocalAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress ||
            RESERVED_IPV4.any { it.contains(ipv4Value(address)) }

    private fun isRestrictedIpv6(address: Inet6Address): Boolean {
        val b = address.address
        // Public IPv6 space is 2000::/3: loopback, unspecified, link-local, unique-local, multicast, the local-use
        // translation prefix and every unassigned block sit outside it and are refused as a whole.
        val globalUnicast = (b.at(0) and 0xE0) == 0x20
        return !globalUnicast || isIetfProtocolAssignments(b) || isDocumentationIpv6(b)
    }

    /** 2001::/23 (RFC 2928): Teredo (2001::/32), benchmarking (2001:2::/48) and the other protocol assignments. */
    private fun isIetfProtocolAssignments(b: ByteArray): Boolean =
        b.at(0) == 0x20 && b.at(1) == 0x01 && (b.at(2) and 0xFE) == 0

    /** 2001:db8::/32 and 3fff::/20 (RFC 3849, RFC 9637). */
    private fun isDocumentationIpv6(b: ByteArray): Boolean =
        (b.at(0) == 0x20 && b.at(1) == 0x01 && b.at(2) == 0x0D && b.at(3) == 0xB8) ||
            (b.at(0) == 0x3F && b.at(1) == 0xFF && (b.at(2) and 0xF0) == 0)

    private fun ipv4Value(address: Inet4Address): Int =
        address.address.fold(0) { value, byte -> (value shl BYTE_BITS) or (byte.toInt() and 0xFF) }

    private fun ByteArray.at(index: Int): Int = this[index].toInt() and 0xFF

    private fun ByteArray.isZero(from: Int, end: Int): Boolean = (from until end).all { this[it] == 0.toByte() }

    private sealed interface HostLiteral {
        data object NotLiteral : HostLiteral
        data object Malformed : HostLiteral
        data class Literal(val address: InetAddress) : HostLiteral
    }

    companion object {
        private const val HTTPS = "https"
        private const val HTTP = "http"
        private const val LOCALHOST = "localhost"
        private const val IPV6_ZONE_DELIMITER = '%'
        private const val IPV4_LENGTH = 4
        private const val BYTE_BITS = 8
        private const val IPV4_TAIL_OFFSET = 12
        private const val SIX_TO_FOUR_OFFSET = 2

        private val DENIED_NAMES = setOf(LOCALHOST, "metadata", "metadata.google.internal", "internal", "local")
        private val DENIED_SUFFIXES = listOf(".localhost", ".local", ".internal")

        private fun range(a: Int, b: Int, c: Int, d: Int, prefix: Int): Ipv4Range =
            Ipv4Range((a shl 24) or (b shl 16) or (c shl 8) or d, prefix)

        /**
         * The IPv4 ranges the JDK address predicates do not cover: "this network", carrier-grade NAT, IETF protocol
         * assignments, the three documentation networks, benchmarking, and the reserved block that ends with the
         * broadcast address.
         */
        private val RESERVED_IPV4 = listOf(
            range(0, 0, 0, 0, 8),
            range(100, 64, 0, 0, 10),
            range(192, 0, 0, 0, 24),
            range(192, 0, 2, 0, 24),
            range(198, 18, 0, 0, 15),
            range(198, 51, 100, 0, 24),
            range(203, 0, 113, 0, 24),
            range(240, 0, 0, 0, 4),
        )
    }
}

private const val IPV4_BITS = 32

/** An IPv4 network given by its first address and its prefix length. */
internal class Ipv4Range(first: Int, prefix: Int) {
    private val mask = if (prefix == 0) 0 else -1 shl (IPV4_BITS - prefix)
    private val network = first and mask

    fun contains(value: Int): Boolean = (value and mask) == network
}
