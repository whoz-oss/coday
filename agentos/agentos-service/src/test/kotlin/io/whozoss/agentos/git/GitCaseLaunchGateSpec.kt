package io.whozoss.agentos.git

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.InMemoryCaseRepository
import io.whozoss.agentos.caseFlow.LaunchDecision
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class GitCaseLaunchGateSpec : StringSpec({
    val root = UUID.randomUUID()
    val child = UUID.randomUUID()
    val binding = CaseResourceBinding(rootCaseId = root, namespaceId = UUID.randomUUID(), integrationConfigId = UUID.randomUUID())
    val roots = mockk<CaseWorkspaceResolver>()
    val cases = InMemoryCaseRepository()
    val lifecycle = mockk<GitWorkspaceLifecycleService>(relaxed = true)
    val gate = GitCaseLaunchGate(roots, cases, lifecycle)

    fun workspace(status: CaseResourceStatus) = CaseWorkspace(binding.copy(status = status), Path.of("/tmp/case/repo"))

    beforeTest {
        cases.save(Case(metadata = EntityMetadata(id = child), namespaceId = binding.namespaceId))
    }

    "an ordinary case has no resource restriction even after a terminal status" {
        every { roots.resolve(child) } returns null
        for (status in listOf(CaseStatus.PENDING, CaseStatus.KILLED, CaseStatus.ERROR)) {
            cases.save(cases.findById(child)!!.copy(status = status))
            gate.requireAccepting(child)
            gate.keepOpenOnShutdown(child) shouldBe false
            gate.launchDecision(child) shouldBe LaunchDecision.Admit
            var admitted = false
            gate.withAdmission(child, onAvailable = { error("No resource should defer this case") }) { admitted = true }
            admitted shouldBe true
        }
    }
    "a workspace lookup failure is reported rather than treated as a workspace still preparing" {
        every { roots.resolve(child) } throws IllegalStateException("Neo4j session expired")

        // A pending answer would park the turn forever: nothing resumes a case without a workspace.
        shouldThrow<IllegalStateException> { gate.launchDecision(child) }
    }
    "a child waits for its shared worktree while still accepting input" {
        every { roots.resolve(child) } returns workspace(CaseResourceStatus.PREPARING)
        gate.requireAccepting(child)
        gate.keepOpenOnShutdown(child) shouldBe true
        gate.launchDecision(child).shouldBeInstanceOf<LaunchDecision.Wait>()
        every { roots.resolve(child) } returns workspace(CaseResourceStatus.READY)
        gate.launchDecision(child) shouldBe LaunchDecision.Admit
    }
    "an equipped terminal case refuses fresh input and a previously admitted launch" {
        every { roots.resolve(child) } returns workspace(CaseResourceStatus.READY)
        for (status in listOf(CaseStatus.KILLED, CaseStatus.ERROR)) {
            cases.save(cases.findById(child)!!.copy(status = status))
            shouldThrow<ConflictException> { gate.requireAccepting(child) }
            gate.launchDecision(child).shouldBeInstanceOf<LaunchDecision.Refuse>()
        }
    }
    "a deleted workspace permanently refuses execution for all family members" {
        for (status in listOf(CaseResourceStatus.DELETING, CaseResourceStatus.REMOVED)) {
            every { roots.resolve(child) } returns workspace(status)
            shouldThrow<ConflictException> { gate.requireAccepting(child) }
            // Refuse (not Wait): these states will never become usable on their own.
            gate.launchDecision(child).shouldBeInstanceOf<LaunchDecision.Refuse>()
        }
    }
    "a released workspace is restored on demand while the run waits, and still accepts messages" {
        every { roots.resolve(child) } returns workspace(CaseResourceStatus.RELEASED)

        gate.requireAccepting(child)
        gate.requireReopenable(child)
        gate.launchDecision(child).shouldBeInstanceOf<LaunchDecision.Wait>()

        verify(exactly = 1) { lifecycle.requestRestore(root) }
    }
    "a workspace being released holds the run without restoring anything" {
        every { roots.resolve(child) } returns workspace(CaseResourceStatus.RELEASING)

        gate.requireAccepting(child)
        gate.launchDecision(child).shouldBeInstanceOf<LaunchDecision.Wait>()

        verify(exactly = 0) { lifecycle.requestRestore(any()) }
    }
    "a FAILED workspace is permanently refused, not held waiting" {
        every { roots.resolve(child) } returns workspace(CaseResourceStatus.FAILED)
        // FAILED must return Refuse so the caller emits a WarnEvent and returns to IDLE
        // instead of keeping the case PENDING indefinitely with nothing to resume it.
        gate.launchDecision(child).shouldBeInstanceOf<LaunchDecision.Refuse>()
    }
    "requireReopenable allows a terminal case whose workspace is still intact" {
        // A killed/errored case with a READY workspace must be reopenable.
        // requireReopenable must NOT check the terminal status — that is the condition we are undoing.
        every { roots.resolve(child) } returns workspace(CaseResourceStatus.READY)
        for (status in listOf(CaseStatus.KILLED, CaseStatus.ERROR)) {
            cases.save(cases.findById(child)!!.copy(status = status))
            gate.requireReopenable(child) // must not throw
        }
    }
    "requireReopenable rejects a case whose workspace removal has started" {
        for (status in listOf(CaseResourceStatus.DELETING, CaseResourceStatus.REMOVED)) {
            every { roots.resolve(child) } returns workspace(status)
            shouldThrow<ConflictException> { gate.requireReopenable(child) }
        }
    }
    "requireReopenable allows a case with no workspace binding (non-git case)" {
        every { roots.resolve(child) } returns null
        gate.requireReopenable(child) // must not throw
    }
    "an admission deferred by cleanup rechecks readiness when the resource lock becomes available" {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val attempts = AtomicInteger()
        val admitted = AtomicInteger()
        every { roots.resolve(child) } returns workspace(CaseResourceStatus.READY)
        val holder = Thread {
            WorkspaceLifecycleLocks.withRoot(root) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                every { roots.resolve(child) } returns workspace(CaseResourceStatus.REMOVED)
            }
        }
        try {
            holder.start()
            entered.await(5, TimeUnit.SECONDS) shouldBe true
            gate.withAdmission(child, onAvailable = {
                gate.withAdmission(child, onAvailable = { error("Lock already released") }) {
                    attempts.incrementAndGet()
                    if (gate.launchDecision(child) == LaunchDecision.Admit) admitted.incrementAndGet()
                    completed.countDown()
                }
            }) { admitted.incrementAndGet() }
            admitted.get() shouldBe 0
            attempts.get() shouldBe 0
            release.countDown()
            completed.await(5, TimeUnit.SECONDS) shouldBe true
            attempts.get() shouldBe 1
            admitted.get() shouldBe 0
        } finally {
            release.countDown()
            holder.join(5_000)
        }
    }
})
