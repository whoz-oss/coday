package io.whozoss.agentos.delegation

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.caseFlow.CaseLiveView
import io.whozoss.agentos.caseFlow.CaseRuntime
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.tool.ToolContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The delegation budget against a real [CaseRuntime]: the sub-case's agent reports its tool call through the
 * runtime as in production, and the delegation reads it from there. Virtual time, no LLM.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DelegationToolRuntimeSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val parentCaseId = UUID.randomUUID()
        val agentName = "builder"
        val agentId = UUID.nameUUIDFromBytes(agentName.toByteArray())

        fun selected(caseId: UUID) =
            AgentSelectedEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = agentName)

        fun running(caseId: UUID) =
            AgentRunningEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = agentName)

        fun finished(caseId: UUID) =
            AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = agentName)

        /**
         * A sub-case whose agent works for [workMs] in one silent step, inside a tool call when [inTool]. With
         * [strandedToolFirst], a first run requests a tool that never answers (its cancellation escaped the agent)
         * and ends, and a queued command then starts the run that works.
         */
        class SubCase(
            scope: CoroutineScope,
            workMs: Long,
            inTool: Boolean,
            private val strandedToolFirst: Boolean = false,
        ) : SubCaseManager {
            val id: UUID = UUID.randomUUID()
            val stored = CopyOnWriteArrayList<CaseEvent>()
            var interrupted = 0
            private var runs = 0
            private val launcher = scope

            val runtime: CaseRuntime =
                CaseRuntime(
                    id = id,
                    namespaceId = namespaceId,
                    caseCreatedAt = Instant.EPOCH,
                    updateStatusCallback = { _, _ -> },
                    storeEvent = { event -> event.also { stored += it } },
                    selectAgent = { _, _ -> listOf(selected(id)) },
                    isAgentAuthorized = { _, _ -> true },
                    runAgent = { _, _, _, _, _ ->
                        runs++
                        if (strandedToolFirst && runs == 1) strandTool() else work(workMs, inTool)
                    },
                )

            private fun strandTool() {
                runtime.pushEvents(listOf(running(id)))
                emit(
                    ToolRequestEvent(
                        namespaceId = namespaceId,
                        caseId = id,
                        toolRequestId = "stranded",
                        toolName = "plugin__slow",
                        args = "{}",
                    ),
                )
                runtime.pushEvents(listOf(finished(id)))
            }

            private suspend fun work(
                workMs: Long,
                inTool: Boolean,
            ) {
                runtime.pushEvents(listOf(running(id)))
                if (inTool) {
                    emit(
                        ToolRequestEvent(
                            namespaceId = namespaceId,
                            caseId = id,
                            toolRequestId = "build",
                            toolName = "shell__gradle",
                            args = "{}",
                        ),
                    )
                }
                delay(workMs)
                if (inTool) {
                    emit(
                        ToolResponseEvent(
                            namespaceId = namespaceId,
                            caseId = id,
                            toolRequestId = "build",
                            toolName = "shell__gradle",
                            output = MessageContent.Text("BUILD SUCCESSFUL"),
                        ),
                    )
                }
                emit(
                    MessageEvent(
                        namespaceId = namespaceId,
                        caseId = id,
                        actor = Actor(agentId.toString(), agentName, ActorRole.AGENT),
                        content = listOf(MessageContent.Text("Built.")),
                    ),
                )
                runtime.pushEvents(listOf(finished(id)))
            }

            /** As the case service does for the events an agent emits: stored, kept by the runtime, then emitted. */
            private fun emit(event: CaseEvent) {
                stored += event
                runtime.pushEvents(listOf(event))
                runtime.emitEvent(event)
            }

            override fun startSubCase(
                parentCaseId: UUID,
                namespaceId: UUID,
                agentName: String,
                task: String,
                userId: UUID,
                modelName: String?,
            ): CaseLiveView {
                val user = Actor("user", "User", ActorRole.USER)
                runtime.addUserMessage(user, listOf(MessageContent.Text("@$agentName $task")))
                if (strandedToolFirst) runtime.enqueueCommand(listOf(MessageContent.Text("@$agentName go on")), user)
                launcher.launch { runtime.run() }
                return runtime.liveView
            }

            override fun resumeSubCase(
                subCaseId: UUID,
                parentCaseId: UUID,
                agentName: String,
                task: String,
                userId: UUID,
                allowedAgents: List<String>,
            ): CaseLiveView = error("not used")

            override fun interruptCase(caseId: UUID) {
                interrupted++
                runtime.requestInterrupt()
                runtime.cancelInterruptedTurn()
            }
        }

        fun delegate(subCase: SubCase) =
            DelegationTool(
                subCaseManager = subCase,
                parentCaseId = parentCaseId,
                namespaceId = namespaceId,
                allowedAgents = listOf(agentName),
                loadCaseEvents = { subCase.stored.toList() },
                timeoutMs = 1_000,
            )

        val context =
            ToolContext(
                namespaceId = namespaceId,
                userId = UUID.randomUUID(),
                userExternalId = null,
                caseEvents = emptyList(),
                toolRequestId = "delegate",
            )
        val build = DelegationTool.Args(listOf(DelegationTool.Delegation(agentName, "build it")))

        "a sub-case inside a tool call for thirty budgets is waited for, and its answer comes back" {
            runTest {
                val subCase = SubCase(backgroundScope, workMs = 30_000, inTool = true)

                val result = delegate(subCase).execute(build, context)

                result.success shouldBe true
                jacksonObjectMapper().readTree(result.output)[0].get("result").asText() shouldBe "Built."
                subCase.interrupted shouldBe 0
            }
        }

        "a sub-case silent outside any tool call is still stopped once its budget runs out" {
            runTest {
                val subCase = SubCase(backgroundScope, workMs = 30_000, inTool = false)

                val result = delegate(subCase).execute(build, context)

                result.success shouldBe false
                jacksonObjectMapper().readTree(result.output)[0].get("errorType").asText() shouldBe "TIMEOUT"
                subCase.interrupted shouldBe 1
            }
        }

        "a tool call an earlier run left unanswered does not pause the budget of the next run" {
            runTest {
                val subCase = SubCase(backgroundScope, workMs = 30_000, inTool = false, strandedToolFirst = true)

                val result = delegate(subCase).execute(build, context)

                result.success shouldBe false
                jacksonObjectMapper().readTree(result.output)[0].get("errorType").asText() shouldBe "TIMEOUT"
                subCase.interrupted shouldBe 1
            }
        }
    })
