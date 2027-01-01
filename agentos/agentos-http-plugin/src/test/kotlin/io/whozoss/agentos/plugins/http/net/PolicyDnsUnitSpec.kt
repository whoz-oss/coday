package io.whozoss.agentos.plugins.http.net

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.IsolationMode
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException

class PolicyDnsUnitSpec : StringSpec({
    isolationMode = IsolationMode.InstancePerLeaf

    val public = InetAddress.getByName("93.184.216.34")
    val private = InetAddress.getByName("10.0.0.1")
    val loopback = InetAddress.getByName("127.0.0.1")
    val linkLocal = InetAddress.getByName("169.254.169.254")

    fun delegate(vararg addresses: InetAddress): Dns =
        object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = addresses.toList()
        }

    "keeps only the addresses the policy allows" {
        val dns = PolicyDns(OutboundUrlPolicy(), delegate(private, public, linkLocal))
        dns.lookup("api.example.com") shouldBe listOf(public)
    }

    "refuses a host resolving only to disallowed addresses so rebinding cannot reach a private range" {
        val dns = PolicyDns(OutboundUrlPolicy(), delegate(private, loopback))
        val ex = shouldThrow<UnknownHostException> { dns.lookup("rebind.example.com") }
        ex.message shouldContain "rebind.example.com"
        ex.message shouldContain "disallowed"
    }

    "unsecure opt-in allows DNS names resolving to private and loopback addresses" {
        val dns = PolicyDns(OutboundUrlPolicy(allowUnsecure = true), delegate(private, loopback, public))
        dns.lookup("whatever.lan") shouldBe listOf(private, loopback, public)
    }

    "refuses an internal host name without asking the resolver" {
        var asked = 0
        val counting = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                asked++
                return listOf(public)
            }
        }
        val dns = PolicyDns(OutboundUrlPolicy(), counting)
        listOf("metadata.google.internal", "metadata", "printer.local", "x.internal", "app.localhost").forEach { name ->
            shouldThrow<DisallowedAddressException> { dns.lookup(name) }.message shouldContain "internal name"
        }
        asked shouldBe 0
    }

    "checks every lookup again, so an answer that changes to a private address is refused" {
        var call = 0
        val rebinding = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = if (++call == 1) listOf(public) else listOf(private)
        }
        val dns = PolicyDns(OutboundUrlPolicy(), rebinding)
        dns.lookup("rebind.example.com") shouldBe listOf(public)
        shouldThrow<DisallowedAddressException> { dns.lookup("rebind.example.com") }
    }

    "refuses a name resolving to NAT64, 6to4 or Teredo addresses that carry or hide a private one" {
        listOf("64:ff9b::7f00:1", "2002:a00:1::", "2001::1", "224.0.0.1").forEach { literal ->
            val dns = PolicyDns(OutboundUrlPolicy(), delegate(InetAddress.getByName(literal)))
            shouldThrow<DisallowedAddressException> { dns.lookup("embedded.example.com") }
        }
    }

    "the disallowed-address failure is an UnknownHostException, as for every other resolver error" {
        val dns = PolicyDns(OutboundUrlPolicy(), delegate(private))
        shouldThrow<UnknownHostException> { dns.lookup("x.example.com") }.shouldBeInstanceOf<DisallowedAddressException>()
    }

    "unsecure opt-in lets internal names through to the resolver" {
        val dns = PolicyDns(OutboundUrlPolicy(allowUnsecure = true), delegate(private))
        dns.lookup("printer.local") shouldBe listOf(private)
    }

    "propagates the delegate failure" {
        val failing = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = throw UnknownHostException("unknown host")
        }
        shouldThrow<UnknownHostException> { PolicyDns(OutboundUrlPolicy(), failing).lookup("nope.invalid") }
    }
})
