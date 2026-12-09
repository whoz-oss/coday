package io.whozoss.agentos.chatbridge

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.time.Instant

/**
 * [ChatBridgeSignature]. The test vector is the one of the bridge's integration guide: that exact body, secret and
 * timestamp.
 */
class ChatBridgeSignatureUnitSpec :
    StringSpec({
        val scheme = ChatBridgeProperties.SignatureScheme()
        val secret = "my-signing-secret"
        val timestamp = "1762171200"
        val body =
            """{"eventId":"6f1c2a9e","type":"MESSAGE","tenant":{"id":"acme-42","channel":{"type":"TEAMS","tenantId":"72f988bf"}},"identity":{"channel":"TEAMS","channelUserId":"29:1abc","email":"jane@acme.com"}}"""
        val rawBody = body.toByteArray(Charsets.UTF_8)
        val expected = "v0=cb049eae7ea9a9728a49f075e80723f2fdce6efc00ed40c01f11cc240676976b"
        val now = Instant.ofEpochSecond(1762171200)

        fun verify(
            secret: String = "my-signing-secret",
            timestampHeader: String? = timestamp,
            signatureHeader: String? = expected,
            rawBody: ByteArray = body.toByteArray(Charsets.UTF_8),
            now: Instant = Instant.ofEpochSecond(1762171200),
        ) = ChatBridgeSignature.verify(scheme, secret, timestampHeader, signatureHeader, rawBody, now, toleranceSeconds = 300)

        "the signature of the guide's test vector is the one the guide gives" {
            ChatBridgeSignature.sign(scheme, secret, timestamp, rawBody) shouldBe expected
        }

        "a non-default scheme round-trips, and is rejected under the default one, and the reverse" {
            val custom = ChatBridgeProperties.SignatureScheme(version = "v1", algorithm = "HmacSHA512")
            val signature = ChatBridgeSignature.sign(custom, secret, timestamp, rawBody)

            Regex("^v1=[0-9a-f]{128}$").matches(signature) shouldBe true
            ChatBridgeSignature.verify(custom, secret, timestamp, signature, rawBody, now, 300) shouldBe true
            ChatBridgeSignature.verify(scheme, secret, timestamp, signature, rawBody, now, 300) shouldBe false
            ChatBridgeSignature.verify(custom, secret, timestamp, expected, rawBody, now, 300) shouldBe false
        }

        "the signature is v0= followed by 64 lowercase hex characters" {
            val signature = ChatBridgeSignature.sign(scheme, secret, timestamp, rawBody)

            signature.startsWith("v0=") shouldBe true
            Regex("^v0=[0-9a-f]{64}$").matches(signature) shouldBe true
        }

        "the body is signed as bytes, not as a string: a multi-byte character changes the signature of its bytes" {
            val accented = """{"eventId":"e","text":"résumé"}""".toByteArray(Charsets.UTF_8)

            val signature = ChatBridgeSignature.sign(scheme, secret, timestamp, accented)

            ChatBridgeSignature.verify(scheme, secret, timestamp, signature, accented, now, 300) shouldBe true
            ChatBridgeSignature.verify(scheme, secret, timestamp, signature, accented.copyOf(accented.size - 1), now, 300) shouldBe false
        }

        "the test vector verifies" {
            verify() shouldBe true
        }

        "a tampered body does not verify" {
            verify(rawBody = body.replace("jane", "mallory").toByteArray(Charsets.UTF_8)) shouldBe false
        }

        "a wrong secret does not verify" {
            verify(secret = "another-secret") shouldBe false
        }

        "an empty secret never verifies: the signature of a blank secret is not even computed" {
            verify(secret = "") shouldBe false
            verify(secret = "   ") shouldBe false
        }

        "a signature without the v0= prefix does not verify" {
            verify(signatureHeader = expected.removePrefix("v0=")) shouldBe false
        }

        "a signature of another version does not verify" {
            verify(signatureHeader = expected.replaceFirst("v0=", "v1=")) shouldBe false
        }

        "an uppercase signature does not verify: the contract says lowercase hex" {
            verify(signatureHeader = "v0=" + expected.removePrefix("v0=").uppercase()) shouldBe false
        }

        "a missing signature header does not verify" {
            verify(signatureHeader = null) shouldBe false
            verify(signatureHeader = "") shouldBe false
            verify(signatureHeader = "   ") shouldBe false
        }

        "a missing, blank or non-numeric timestamp does not verify" {
            verify(timestampHeader = null) shouldBe false
            verify(timestampHeader = "") shouldBe false
            verify(timestampHeader = "yesterday") shouldBe false
            verify(timestampHeader = "1762171200.5") shouldBe false
        }

        "a timestamp that is not the one signed does not verify, even when it is fresh" {
            verify(timestampHeader = "1762171201") shouldBe false
        }

        "a timestamp exactly at the tolerance verifies, one second further does not, in either direction" {
            verify(now = Instant.ofEpochSecond(1762171200 + 300)) shouldBe true
            verify(now = Instant.ofEpochSecond(1762171200 + 301)) shouldBe false
            verify(now = Instant.ofEpochSecond(1762171200 - 300)) shouldBe true
            verify(now = Instant.ofEpochSecond(1762171200 - 301)) shouldBe false
        }

        "a stale or a future timestamp does not verify, even with a signature that matches it" {
            val staleTimestamp = "1762170000"
            val staleSignature = ChatBridgeSignature.sign(scheme, secret, staleTimestamp, rawBody)
            val futureTimestamp = "1762172400"
            val futureSignature = ChatBridgeSignature.sign(scheme, secret, futureTimestamp, rawBody)

            verify(timestampHeader = staleTimestamp, signatureHeader = staleSignature) shouldBe false
            verify(timestampHeader = futureTimestamp, signatureHeader = futureSignature) shouldBe false
        }

        "surrounding whitespace in the headers is tolerated" {
            verify(timestampHeader = " $timestamp ", signatureHeader = " $expected ") shouldBe true
        }

        "the bearer token matches only itself" {
            ChatBridgeSignature.tokenMatches("s3cret-token", "Bearer s3cret-token") shouldBe true
            ChatBridgeSignature.tokenMatches("s3cret-token", "Bearer s3cret-tokeN") shouldBe false
            ChatBridgeSignature.tokenMatches("s3cret-token", "Bearer s3cret-token-and-more") shouldBe false
            ChatBridgeSignature.tokenMatches("s3cret-token", "Bearer s3cret") shouldBe false
        }

        "a token without the Bearer scheme does not match" {
            ChatBridgeSignature.tokenMatches("s3cret-token", "s3cret-token") shouldBe false
            ChatBridgeSignature.tokenMatches("s3cret-token", "Basic s3cret-token") shouldBe false
            ChatBridgeSignature.tokenMatches("s3cret-token", "Bearer") shouldBe false
        }

        "a missing or empty authorization header does not match" {
            ChatBridgeSignature.tokenMatches("s3cret-token", null) shouldBe false
            ChatBridgeSignature.tokenMatches("s3cret-token", "") shouldBe false
            ChatBridgeSignature.tokenMatches("s3cret-token", "Bearer ") shouldBe false
        }

        "a blank expected token never matches: an unconfigured token cannot be guessed by sending nothing" {
            ChatBridgeSignature.tokenMatches("", "Bearer ") shouldBe false
            ChatBridgeSignature.tokenMatches("", "Bearer") shouldBe false
            ChatBridgeSignature.tokenMatches("", null) shouldBe false
            ChatBridgeSignature.tokenMatches("   ", "Bearer    ") shouldBe false
        }
    })
