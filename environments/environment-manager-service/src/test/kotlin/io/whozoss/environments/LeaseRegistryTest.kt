package io.whozoss.environments

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.*

class LeaseRegistryTest {
    private val owner = EnvironmentKey(UUID.randomUUID(), "test", Principal(UUID.randomUUID(), UUID.randomUUID()))
    private val clock = object : Clock() {
        var now = Instant.EPOCH
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = Clock.fixed(now, zone)
        override fun instant() = now
    }
    private val leases = LeaseRegistry(clock)
    private var closed = 0
    private fun acquire() = leases.register(EnvironmentManager.Reservation(owner) { closed++ })

    @Test fun `renewal extends protection and foreign release is refused`() {
        val id = acquire()
        assertFalse(leases.update(id, owner.copy(profile = "other"), true))
        assertFalse(leases.update(id, owner.copy(principal = owner.principal.copy(userId = UUID.randomUUID())), false))
        clock.now = clock.now.plusSeconds(40)
        assertTrue(leases.update(id, owner, false))
        clock.now = clock.now.plusSeconds(30)
        leases.expire()
        assertEquals(0, closed)
        assertTrue(leases.update(id, owner, true))
        assertFalse(leases.update(id, owner, true))
        assertEquals(1, closed)
    }

    @Test fun `abandoned reservations expire and cannot be renewed`() {
        val id = acquire()
        clock.now = clock.now.plusSeconds(ControlApi.TTL_SECONDS)
        leases.expire()
        assertFalse(leases.update(id, owner, false))
        assertEquals(1, closed)
    }
}
