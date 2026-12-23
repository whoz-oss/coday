package io.whozoss.environments

import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.UUID
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AgentOsVerifierTest {
    @Test fun `only a recent read proof for the requested profile is accepted`() {
        val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val owner = Principal(UUID.randomUUID(), UUID.randomUUID())
        val verifier = AgentOsVerifier(keys.public, Clock.fixed(Instant.ofEpochSecond(300), ZoneOffset.UTC))
        fun proof(issued: Long, scope: String = "read"): String {
            val bytes = "env-v1:agentos:manager:${owner.namespaceId}:${owner.userId}:${UUID.randomUUID()}:example:$scope:$issued:${UUID.randomUUID()}".toByteArray()
            val signer = Signature.getInstance("Ed25519")
            signer.initSign(keys.private)
            signer.update(bytes)
            val encoder = Base64.getUrlEncoder().withoutPadding()
            return "Bearer ${encoder.encodeToString(bytes)}.${encoder.encodeToString(signer.sign())}"
        }
        val grant = proof(300)
        assertEquals(owner, verifier.verify(grant, "example"))
        assertNull(verifier.verify(grant, "other"))
        assertNull(verifier.verify(proof(180), "example"))
        assertNull(verifier.verify(proof(301), "example"))
        assertNull(verifier.verify(grant + "X", "example"))
        assertNull(verifier.verify("Bearer invalid", "example"))
        val body = "workspace".toByteArray()
        val digest = Base64.getUrlEncoder().withoutPadding().encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(body))
        val execution = proof(300, "execute:$digest")
        assertNull(verifier.verifyExecution(grant, "example", body))
        assertNull(verifier.verify(execution, "example"))
        assertNull(verifier.verifyExecution(execution, "example", "changed".toByteArray()))
        assertNull(verifier.verifyExecution(execution, "other", body))
        assertEquals(owner, verifier.verifyExecution(execution, "example", body))
        assertNull(verifier.verifyExecution(execution, "example", body))
    }
}
