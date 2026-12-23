package io.whozoss.agentos.usage

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.chat.CostSplit
import io.whozoss.agentos.chat.UsageAccumulator
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.sdk.api.usageRecord.CostBreakdownDto
import io.whozoss.agentos.sdk.usage.LlmUsage
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.util.UUID
import java.util.concurrent.CompletionException

class RunCostServiceSpec :
    StringSpec({
        fun fixture(threshold: Double? = 10.0): Triple<RunCostService, Case, MutableMap<UUID, Case>> {
            val case = Case(namespaceId = UUID.randomUUID(), runCostThreshold = threshold)
            val saved = mutableMapOf(case.id to case)
            val repo = mockk<CaseRepository>()
            every { repo.findById(any()) } answers { saved[firstArg()] }
            every { repo.save(any()) } answers { firstArg<Case>().also { saved[it.id] = it } }
            val events = mockk<CaseEventService>()
            every { events.findByParent(any()) } returns emptyList()
            val namespaces = mockk<NamespaceService>()
            every { namespaces.resolveRunCostThreshold(any()) } returns null
            val records = mockk<UsageRecordService>()
            every { records.sumCostByCaseTreeSince(any(), any()) } returns null
            return Triple(RunCostService(repo, events, namespaces, records, UsageConfigProperties(enabled = true)), case, saved)
        }

        fun runCostService(
            saved: MutableMap<UUID, Case>,
            namespaceThreshold: Double?,
        ): RunCostService {
            val repo = mockk<CaseRepository>()
            every { repo.findById(any()) } answers { saved[firstArg()] }
            every { repo.save(any()) } answers { firstArg<Case>().also { saved[it.id] = it } }
            val events = mockk<CaseEventService>()
            every { events.findByParent(any()) } returns emptyList()
            val namespaces = mockk<NamespaceService>()
            every { namespaces.resolveRunCostThreshold(any()) } returns namespaceThreshold
            val records = mockk<UsageRecordService>()
            every { records.sumCostByCaseTreeSince(any(), any()) } returns null
            return RunCostService(repo, events, namespaces, records, UsageConfigProperties(enabled = true))
        }

        "usage is disabled by default before any data access or registration" {
            val cases = mockk<CaseRepository>()
            val events = mockk<CaseEventService>()
            val namespaces = mockk<NamespaceService>()
            val records = mockk<UsageRecordService>()
            val service = RunCostService(cases, events, namespaces, records)
            val caseId = UUID.randomUUID()
            val usage = UsageAccumulator()
            val beforeCall = usage.beforeCall

            listOf<() -> Any>(
                { service.register(caseId, usage) },
                { service.state(caseId) },
                { service.continueRun(caseId, 10.0) },
            ).forEach { action ->
                val error = shouldThrow<ResponseStatusException> { action() }
                error.statusCode shouldBe HttpStatus.SERVICE_UNAVAILABLE
                error.reason shouldBe "Usage tracking is disabled"
            }
            service.stop(caseId)
            service.isPaused(caseId) shouldBe false
            usage.beforeCall shouldBe beforeCall
            verify { listOf(cases, events, namespaces, records) wasNot Called }
        }

        "threshold pauses next call and explicit continuation doubles it without replay" {
            val (service, case, saved) = fixture()
            val usage = UsageAccumulator()
            val registration = service.register(case.id, usage)
            registration.beforeCall().isDone shouldBe true
            usage.record(LlmUsage(totalTokens = 100, estimatedCostUsd = 12.0))
            val pending = registration.beforeCall()
            pending.isDone shouldBe false
            service.state(case.id).paused shouldBe true
            service.continueRun(case.id, 10.0).runCostThreshold shouldBe 20.0
            pending.join()
            saved.getValue(case.id).runCostThreshold shouldBe 20.0
            registration.beforeCall().isDone shouldBe true
            usage.total.estimatedCostUsd shouldBe 12.0
        }

        "a duplicate confirmation cannot double the threshold twice" {
            val (service, case, saved) = fixture()
            val usage = UsageAccumulator()
            service.register(case.id, usage)
            usage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 12.0))
            usage.beforeCall()
            service.continueRun(case.id, 10.0)
            shouldThrow<ResponseStatusException> { service.continueRun(case.id, 10.0) }
            saved.getValue(case.id).runCostThreshold shouldBe 20.0
        }

        "large overshoot requires separate confirmations for each doubling" {
            val (service, case, _) = fixture()
            val usage = UsageAccumulator()
            service.register(case.id, usage)
            usage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 30.0))
            val pending = usage.beforeCall()
            service.continueRun(case.id, 10.0).paused shouldBe true
            pending.isDone shouldBe false
            service.continueRun(case.id, 20.0).paused shouldBe false
            pending.join()
        }

        "stop releases blocked requests and never permits another call" {
            val (service, case, _) = fixture()
            val usage = UsageAccumulator()
            service.register(case.id, usage)
            usage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 10.0))
            val pending = usage.beforeCall()
            service.stop(case.id)
            shouldThrow<CompletionException> { pending.join() }.cause!!::class shouldBe CostRunStopped::class
            shouldThrow<CompletionException> { usage.beforeCall().join() }
        }

        "priced costs still trigger the guard when another call has unknown pricing" {
            val (service, case, _) = fixture()
            val usage = UsageAccumulator()
            service.register(case.id, usage)
            usage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = null))
            usage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 12.0))
            usage.beforeCall().isDone shouldBe false
            service.state(case.id).cost shouldBe 12.0
            service.state(case.id).unknownCostCount shouldBe 1
        }

        "delegations contribute to the parent threshold" {
            val (service, parent, saved) = fixture()
            val child = Case(namespaceId = parent.namespaceId, parentCaseId = parent.id, runCostThreshold = 100.0)
            saved[child.id] = child
            val parentUsage = UsageAccumulator()
            val childUsage = UsageAccumulator()
            service.register(parent.id, parentUsage)
            service.register(child.id, childUsage)
            parentUsage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 6.0))
            childUsage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 6.0))
            val childPending = childUsage.beforeCall()
            childPending.isDone shouldBe false
            service.state(parent.id).cost shouldBe 12.0
            service.continueRun(parent.id, 10.0)
            childPending.join()
        }

        "the cost breakdown of a parent includes its delegated sub-case, like the cost" {
            val (service, parent, saved) = fixture()
            val child = Case(namespaceId = parent.namespaceId, parentCaseId = parent.id, runCostThreshold = 100.0)
            saved[child.id] = child
            val parentUsage = UsageAccumulator()
            val childUsage = UsageAccumulator()
            service.register(parent.id, parentUsage)
            service.register(child.id, childUsage)
            parentUsage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 2.0), split = CostSplit(1.0, 0.5, 0.5))
            childUsage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 4.0), split = CostSplit(2.0, 1.0, 1.0))

            val parentState = service.state(parent.id)
            parentState.cost shouldBe 6.0
            parentState.costBreakdown shouldBe CostBreakdownDto(3.0, 1.5, 1.5)
            // The child only sees its own work.
            service.state(child.id).cost shouldBe 4.0
            service.state(child.id).costBreakdown shouldBe CostBreakdownDto(2.0, 1.0, 1.0)
        }

        "cost known without attribution leaves the breakdown below the cost" {
            val (service, case, _) = fixture()
            val usage = UsageAccumulator()
            service.register(case.id, usage)
            usage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 3.0))
            usage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 1.0), split = CostSplit(0.5, 0.25, 0.25))

            val state = service.state(case.id)
            state.cost shouldBe 4.0
            state.costBreakdown shouldBe CostBreakdownDto(0.5, 0.25, 0.25)
        }

        "the split moves from live to the session on finish and is never counted twice" {
            val (service, case, _) = fixture()
            val usage = UsageAccumulator()
            val first = service.register(case.id, usage)
            usage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 2.0), split = CostSplit(1.0, 0.5, 0.5))
            val second = service.register(case.id, UsageAccumulator())
            service.state(case.id).costBreakdown shouldBe CostBreakdownDto(1.0, 0.5, 0.5)

            first.finish {}

            // The session survives through the second live registration and now holds the split.
            val state = service.state(case.id)
            state.cost shouldBe 2.0
            state.costBreakdown shouldBe CostBreakdownDto(1.0, 0.5, 0.5)
            second.finish {}
        }

        "a fresh session reads the persisted split back from the history" {
            val case = Case(namespaceId = UUID.randomUUID(), runCostThreshold = 10.0)
            val repo = mockk<CaseRepository>()
            every { repo.findById(any()) } returns case
            val events = mockk<CaseEventService>()
            every { events.findByParent(any()) } returns emptyList()
            val namespaces = mockk<NamespaceService>()
            every { namespaces.resolveRunCostThreshold(any()) } returns null
            val records = mockk<UsageRecordService>()
            every { records.sumCostByCaseTreeSince(any(), any()) } returns
                UsageCostAggregate(cost = 5.0, unknownCostCount = 0, inputCost = 2.0, outputCost = 1.0, cacheCost = 0.5)
            val service = RunCostService(repo, events, namespaces, records, UsageConfigProperties(enabled = true))

            val state = service.state(case.id)

            state.cost shouldBe 5.0
            state.costBreakdown shouldBe CostBreakdownDto(2.0, 1.0, 0.5)
        }

        "the breakdown is zero when nothing is priced yet" {
            val (service, case, _) = fixture()

            service.state(case.id).costBreakdown shouldBe CostBreakdownDto.ZERO
        }

        "an unset threshold does not invent a monetary limit" {
            val (service, case, _) = fixture(null)
            val usage = UsageAccumulator()
            service.register(case.id, usage)
            usage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 1000.0))
            usage.beforeCall().isDone shouldBe true
        }

        "the child reports its ancestor's pause and resumes only when that ancestor is confirmed" {
            val (service, parent, saved) = fixture()
            val child = Case(namespaceId = parent.namespaceId, parentCaseId = parent.id, runCostThreshold = 100.0)
            saved[child.id] = child
            val usage = UsageAccumulator()
            val registration = service.register(child.id, usage)
            try {
                usage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 12.0))
                val pending = usage.beforeCall()
                pending.isDone shouldBe false
                val state = service.state(child.id)
                state.paused shouldBe true
                state.runCostThreshold shouldBe 100.0
                state.pausedCases.single().let {
                    it.caseId shouldBe parent.id
                    it.cost shouldBe 12.0
                    it.threshold shouldBe 10.0
                    it.ancestor shouldBe true
                }
                service.continueRun(parent.id, 10.0)
                pending.isDone shouldBe true
                service.state(child.id).paused shouldBe false
                service.state(child.id).pausedCases shouldBe emptyList()
                saved.getValue(child.id).runCostThreshold shouldBe 100.0
            } finally {
                service.stop(parent.id)
                registration.finish {}
            }
        }

        "a nested child reports every blocking ancestor without unrelated sibling limits" {
            val (service, root, saved) = fixture(10.0)
            val parent = Case(namespaceId = root.namespaceId, parentCaseId = root.id, runCostThreshold = 5.0)
            val child = Case(namespaceId = root.namespaceId, parentCaseId = parent.id, runCostThreshold = 100.0)
            val sibling = Case(namespaceId = root.namespaceId, parentCaseId = root.id, runCostThreshold = 1.0)
            listOf(parent, child, sibling).forEach { saved[it.id] = it }
            val childUsage = UsageAccumulator()
            val siblingUsage = UsageAccumulator()
            val childRegistration = service.register(child.id, childUsage)
            val siblingRegistration = service.register(sibling.id, siblingUsage)
            try {
                childUsage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 12.0))
                siblingUsage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 2.0))
                val pending = childUsage.beforeCall()
                siblingUsage.beforeCall()
                service.state(child.id).pausedCases.map { it.caseId }.toSet() shouldBe setOf(parent.id, root.id)
                service.state(child.id).pausedCases.all { it.ancestor } shouldBe true
                service.continueRun(root.id, 10.0)
                pending.isDone shouldBe false
                service.state(child.id).pausedCases.map { it.caseId } shouldBe listOf(parent.id)
                service.continueRun(parent.id, 5.0)
                pending.isDone shouldBe false
                service.continueRun(parent.id, 10.0)
                pending.isDone shouldBe true
                service.state(child.id).paused shouldBe false
                service.state(sibling.id).paused shouldBe true
            } finally {
                service.stop(root.id)
                childRegistration.finish {}
                siblingRegistration.finish {}
            }
        }

        "a stopped or finished child does not claim to be waiting on its still paused ancestor" {
            val (service, parent, saved) = fixture()
            val child = Case(namespaceId = parent.namespaceId, parentCaseId = parent.id, runCostThreshold = 100.0)
            saved[child.id] = child
            val parentRegistration = service.register(parent.id, UsageAccumulator())
            val childUsage = UsageAccumulator()
            val childRegistration = service.register(child.id, childUsage)
            try {
                childUsage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 12.0))
                childUsage.beforeCall()
                service.state(child.id).paused shouldBe true
                service.stop(child.id)
                service.state(child.id).paused shouldBe false
                service.state(child.id).pausedCases shouldBe emptyList()
                childRegistration.finish {}
                service.state(child.id).paused shouldBe false
                service.state(child.id).pausedCases shouldBe emptyList()
                service.state(parent.id).paused shouldBe true
            } finally {
                service.stop(parent.id)
                parentRegistration.finish {}
            }
        }

        "zero threshold requires an explicit positive edit" {
            val (service, case, saved) = fixture(0.0)
            val usage = UsageAccumulator()
            service.register(case.id, usage)
            val pending = usage.beforeCall()
            pending.isDone shouldBe false
            shouldThrow<ResponseStatusException> { service.continueRun(case.id, 0.0) }
            saved[case.id] = case.copy(runCostThreshold = 5.0)
            service.continueRun(case.id, 0.0)
            pending.join()
        }
        "stopping a child unblocks its ancestor gate without releasing its sibling" {
            val (service, parent, saved) = fixture()
            val child = Case(namespaceId = parent.namespaceId, parentCaseId = parent.id, runCostThreshold = 100.0)
            val sibling =
                child.copy(
                    metadata =
                        io.whozoss.agentos.sdk.entity
                            .EntityMetadata(),
                )
            saved[child.id] = child
            saved[sibling.id] = sibling
            val childUsage = UsageAccumulator()
            val siblingUsage = UsageAccumulator()
            service.register(child.id, childUsage)
            service.register(sibling.id, siblingUsage)
            childUsage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 12.0))
            val childPending = childUsage.beforeCall()
            val siblingPending = siblingUsage.beforeCall()
            service.stop(child.id)
            childPending.isCompletedExceptionally shouldBe true
            siblingPending.isDone shouldBe false
            service.state(parent.id).paused shouldBe true
            service.continueRun(parent.id, 10.0)
            siblingPending.join()
        }

        "parent stop releases simultaneous parent and child confirmations visible in the parent" {
            val (service, parent, saved) = fixture()
            val child = Case(namespaceId = parent.namespaceId, parentCaseId = parent.id, runCostThreshold = 5.0)
            saved[child.id] = child
            val usage = UsageAccumulator()
            service.register(child.id, usage)
            usage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 12.0))
            val pending = usage.beforeCall()
            service
                .state(parent.id)
                .pausedCases
                .map { it.caseId }
                .toSet() shouldBe setOf(parent.id, child.id)
            service.stop(parent.id)
            pending.isCompletedExceptionally shouldBe true
            service.state(parent.id).pausedCases shouldBe emptyList()
        }

        "a nested child's confirmation pauses its ancestors' delegation deadlines" {
            val (service, root, saved) = fixture(100.0)
            val parent = Case(namespaceId = root.namespaceId, parentCaseId = root.id, runCostThreshold = 100.0)
            val child = Case(namespaceId = root.namespaceId, parentCaseId = parent.id, runCostThreshold = 1.0)
            saved[parent.id] = parent
            saved[child.id] = child
            val usage = UsageAccumulator()
            service.register(child.id, usage)
            usage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 2.0))
            usage.beforeCall()
            service.state(root.id).paused shouldBe false
            service.isPaused(parent.id) shouldBe true
            service.isPaused(root.id) shouldBe true
            service.isPaused(child.id) shouldBe true
        }

        "graceful stop is observable without a pending cost confirmation" {
            val (service, case, _) = fixture()
            val usage = UsageAccumulator()
            val registration = service.register(case.id, usage)
            registration.isStopped() shouldBe false
            usage.beforeCall().join()
            service.stop(case.id)
            // A response already in flight can finish and retain its usage.
            usage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 2.0))
            registration.isStopped() shouldBe true
            usage.total.estimatedCostUsd shouldBe 2.0
            shouldThrow<CompletionException> { usage.beforeCall().join() }
            registration.finish {}
        }

        "the live context is null for an idle case with no session" {
            val (service, case, _) = fixture()

            val state = service.state(case.id)
            state.liveContextTokens shouldBe null
            state.liveContextWindow shouldBe null
        }

        "the live context follows the latest LLM call of the case, and is null before any call" {
            val (service, case, _) = fixture()
            val usage = UsageAccumulator()
            service.register(case.id, usage)

            service.state(case.id).liveContextTokens shouldBe null
            service.state(case.id).liveContextWindow shouldBe null

            usage.record(LlmUsage(inputTokens = 100, outputTokens = 50, totalTokens = 150), contextWindow = 200_000)
            service.state(case.id).liveContextTokens shouldBe 150L
            service.state(case.id).liveContextWindow shouldBe 200_000L

            usage.record(LlmUsage(inputTokens = 400, outputTokens = 100, totalTokens = 500), contextWindow = 200_000)
            service.state(case.id).liveContextTokens shouldBe 500L
            service.state(case.id).liveContextWindow shouldBe 200_000L
        }

        "the live context of a parent is its own, never its delegated sub-case's" {
            val (service, parent, saved) = fixture()
            val child = Case(namespaceId = parent.namespaceId, parentCaseId = parent.id, runCostThreshold = 100.0)
            saved[child.id] = child
            val parentUsage = UsageAccumulator()
            val childUsage = UsageAccumulator()
            service.register(parent.id, parentUsage)
            service.register(child.id, childUsage)
            parentUsage.record(LlmUsage(inputTokens = 10, outputTokens = 5, totalTokens = 15), contextWindow = 200_000)
            childUsage.record(LlmUsage(inputTokens = 900, outputTokens = 100, totalTokens = 1_000), contextWindow = 100_000)

            service.state(parent.id).liveContextTokens shouldBe 15L
            service.state(parent.id).liveContextWindow shouldBe 200_000L
            service.state(child.id).liveContextTokens shouldBe 1_000L
            service.state(child.id).liveContextWindow shouldBe 100_000L
        }

        "an idle parent has no live context while its delegated sub-case works, but still pays for it" {
            val (service, parent, saved) = fixture()
            val child = Case(namespaceId = parent.namespaceId, parentCaseId = parent.id, runCostThreshold = 100.0)
            saved[child.id] = child
            val childUsage = UsageAccumulator()
            service.register(child.id, childUsage)
            childUsage.record(
                LlmUsage(inputTokens = 900, outputTokens = 100, totalTokens = 1_000, estimatedCostUsd = 3.0),
                contextWindow = 100_000,
            )

            val state = service.state(parent.id)
            state.liveContextTokens shouldBe null
            state.liveContextWindow shouldBe null
            state.cost shouldBe 3.0
            service.state(child.id).liveContextTokens shouldBe 1_000L
        }

        "the live context is gone once the invocation has finished" {
            val (service, case, _) = fixture()
            val usage = UsageAccumulator()
            val registration = service.register(case.id, usage)
            usage.record(LlmUsage(inputTokens = 100, outputTokens = 50, totalTokens = 150), contextWindow = 200_000)
            service.state(case.id).liveContextTokens shouldBe 150L

            registration.finish {}

            val state = service.state(case.id)
            state.liveContextTokens shouldBe null
            state.liveContextWindow shouldBe null
        }

        "a sub-case without its own threshold is covered by its root case's threshold, not by the namespace default" {
            val root = Case(namespaceId = UUID.randomUUID(), runCostThreshold = 10.0)
            val child = Case(namespaceId = root.namespaceId, parentCaseId = root.id)
            val service = runCostService(mutableMapOf(root.id to root, child.id to child), namespaceThreshold = 1.0)
            val usage = UsageAccumulator()
            val registration = service.register(child.id, usage)
            try {
                usage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 2.0))
                // Above the namespace default, below the root's threshold: the delegated run goes on.
                usage.beforeCall().isDone shouldBe true
                service.state(child.id).runCostThreshold shouldBe null
                usage.record(LlmUsage(totalTokens = 1, estimatedCostUsd = 10.0))
                val pending = usage.beforeCall()
                pending.isDone shouldBe false
                service.state(root.id).pausedCases.map { it.caseId } shouldBe listOf(root.id)
                // One confirmation, on the root, releases the whole tree.
                service.continueRun(root.id, 10.0)
                pending.isDone shouldBe true
            } finally {
                service.stop(root.id)
                registration.finish {}
            }
        }
    })
