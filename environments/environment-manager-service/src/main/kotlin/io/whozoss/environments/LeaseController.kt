package io.whozoss.environments

import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpStatus
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** In-memory leases for a single manager. Release, renewal and expiry are atomic per lease. */
internal class LeaseRegistry(private val clock: Clock = Clock.systemUTC()) {
    private data class Entry(val reservation: EnvironmentManager.Reservation, val expires: Instant)
    private val active = ConcurrentHashMap<UUID, Entry>()
    private fun deadline() = clock.instant().plusSeconds(ControlApi.TTL_SECONDS)

    fun register(reservation: EnvironmentManager.Reservation): UUID {
        val id = UUID.randomUUID()
        check(active.putIfAbsent(id, Entry(reservation, deadline())) == null)
        return id
    }

    fun update(id: UUID, owner: EnvironmentKey, release: Boolean): Boolean {
        var accepted = false
        active.computeIfPresent(id) { _, entry ->
            when {
                entry.reservation.key != owner -> entry
                !entry.expires.isAfter(clock.instant()) -> { entry.reservation.close(); null }
                else -> {
                    accepted = true
                    if (release) { entry.reservation.close(); null } else entry.copy(expires = deadline())
                }
            }
        }
        return accepted
    }

    fun expire() {
        active.forEach { (id, entry) ->
            if (!entry.expires.isAfter(clock.instant()) && active.remove(id, entry)) entry.reservation.close()
        }
    }
}

@RestController
@RequestMapping(ControlApi.PATH)
@ConditionalOnProperty(name = ["control.enabled"], havingValue = "true")
internal class LeaseController(
    private val manager: EnvironmentManager,
    private val config: EnvironmentCatalogue,
    private val verifier: AccessVerifier,
    private val origin: PrivateOrigin,
) {
    private val serviceKey = requireNotNull(System.getenv("ENV_CONTROL_SECRET")).also { require(it.length >= 32) }
    private val registry = LeaseRegistry()

    @Scheduled(fixedDelay = 5000)
    fun expire() = registry.expire()

    private fun authorize(request: HttpServletRequest, profile: String): Principal {
        val key = request.getHeaders(ControlApi.SERVICE_HEADER).toList().singleOrNull()
        if (key == null || !MessageDigest.isEqual(key.toByteArray(), serviceKey.toByteArray())) {
            throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
        }
        val proof = request.getHeaders("Authorization").toList().singleOrNull()
        return proof?.let { verifier.verify(it, profile) } ?: throw ResponseStatusException(HttpStatus.FORBIDDEN)
    }

    @PostMapping
    fun acquire(request: HttpServletRequest, @RequestParam("profile") profile: String, @RequestParam("method") method: String): Lease {
        val owner = authorize(request, profile)
        val definition = config.catalogue[profile] ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        val base = definition.httpBasePath ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        // Recovery must allow a full lease TTL plus margin after a manager restart.
        if ((definition.idleMinutes ?: 2L) < 2L) throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)
        if (method !in setOf("GET", "HEAD") && !(definition.allowWrites && method in setOf("POST", "PUT", "PATCH", "DELETE"))) {
            throw ResponseStatusException(HttpStatus.METHOD_NOT_ALLOWED)
        }
        val reservation = try {
            manager.reserve(profile, owner)
        } catch (_: CapacityExceeded) {
            throw ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS)
        } catch (_: Exception) {
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)
        }
        try {
            val address = origin.resolve(reservation.key)
            return Lease(registry.register(reservation), address, base, ControlApi.TTL_SECONDS)
        } catch (_: Exception) {
            reservation.close()
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)
        }
    }

    @PostMapping("/{id}/renew")
    fun renew(request: HttpServletRequest, @PathVariable("id") id: UUID, @RequestParam("profile") profile: String) =
        change(request, id, profile, false)

    @DeleteMapping("/{id}")
    fun release(request: HttpServletRequest, @PathVariable("id") id: UUID, @RequestParam("profile") profile: String) =
        change(request, id, profile, true)

    private fun change(request: HttpServletRequest, id: UUID, profile: String, release: Boolean) {
        val key = EnvironmentKey(config.installation, profile, authorize(request, profile))
        if (!registry.update(id, key, release)) throw ResponseStatusException(HttpStatus.NOT_FOUND)
    }
}
