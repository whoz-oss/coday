package io.whozoss.agentos.caseFlow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.sdk.api.case.CaseMessageMode
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

/** The comments on passages through the real service and runtime (the fixture of [CaseServiceRerunSpec]). */
class CaseServiceAnnotationSpec :
    StringSpec({
        timeout = 20_000

        fun RerunFixture.answers(): List<MessageEvent> =
            events.findByParent(caseId).filterIsInstance<MessageEvent>().filter { it.actor.role == ActorRole.AGENT }

        fun comment(
            on: MessageEvent,
            text: String = "why?",
        ) = MessageContent.Annotation(eventId = on.id, quote = "reply", comment = text)

        "on the normal path the comments are stored before the text, and the agent is handed them" {
            val f = RerunFixture()
            try {
                f.send("one")
                val note = comment(f.answers().single())

                // Parts in any order: the message is stored with the comments first, as the request posts them.
                f.send(listOf(MessageContent.Text("fix it"), note))

                f.userMessages().last().content shouldBe listOf(note, MessageContent.Text("fix it"))
                f.eventsSeenByRuns.last().filterIsInstance<MessageEvent>().last { it.actor.role == ActorRole.USER }
                    .content shouldBe listOf(note, MessageContent.Text("fix it"))
            } finally {
                f.service.shutdown()
            }
        }

        "a comment on an answer cut out by a re-run is refused, and nothing is stored" {
            val f = RerunFixture()
            try {
                f.send("one")
                f.send("two")
                val cut = f.answers().last()
                f.send("two, edited", rerunOf = f.userMessages().last().id)
                val stored = f.events.findByParent(f.caseId).size

                shouldThrow<BadRequestException> {
                    f.service.addMessage(f.caseId, f.author, listOf(comment(cut), MessageContent.Text("about that")))
                }

                f.events.findByParent(f.caseId).size shouldBe stored
            } finally {
                f.service.shutdown()
            }
        }

        "a comment on an answer taken out by a rewind is refused" {
            val f = RerunFixture()
            try {
                f.send("one")
                f.send("two")
                val removed = f.answers().last()
                f.service.rewindCase(f.caseId, f.userMessages().last().id)

                shouldThrow<BadRequestException> {
                    f.service.addMessage(f.caseId, f.author, listOf(comment(removed)))
                }
            } finally {
                f.service.shutdown()
            }
        }

        "a re-run keeps the comments of the message it replaces, and cannot carry new ones" {
            val f = RerunFixture()
            try {
                f.send("one")
                val note = comment(f.answers().single())
                f.send(listOf(note, MessageContent.Text("fix it")))
                val commented = f.userMessages().last()

                shouldThrow<BadRequestException> {
                    f.service.addMessage(
                        f.caseId,
                        f.author,
                        listOf(comment(f.answers().first(), "another"), MessageContent.Text("x")),
                        rerunOf = commented.id,
                    )
                }
                f.send("fix it better", rerunOf = commented.id)

                f.userMessages().last().content shouldBe listOf(note, MessageContent.Text("fix it better"))
            } finally {
                f.service.shutdown()
            }
        }

        "a message of comments only is re-run with a blank text, a message without comments still is not" {
            val f = RerunFixture()
            try {
                f.send("one")
                val note = comment(f.answers().single())
                f.send(listOf(note))
                val commentsOnly = f.userMessages().last()

                f.send("  ", rerunOf = commentsOnly.id)

                f.userMessages().last().content shouldBe listOf(note)
                f.userMessages().last().rerunOf shouldBe commentsOnly.id
                shouldThrow<BadRequestException> {
                    f.service.addMessage(
                        f.caseId,
                        f.author,
                        listOf(MessageContent.Text(" ")),
                        rerunOf = f.userMessages().first().id,
                    )
                }
            } finally {
                f.service.shutdown()
            }
        }

        "the comments are checked after the request itself: a wrong request is refused for what it is" {
            val f = RerunFixture()
            try {
                f.send("one")
                val unknown = MessageContent.Annotation(eventId = UUID.randomUUID(), quote = "q", comment = "c")

                shouldThrow<ResponseStatusException> {
                    f.service.addMessage(
                        f.caseId,
                        f.author,
                        listOf(unknown),
                        mode = CaseMessageMode.HUMAN,
                        agentName = "someone",
                    )
                }.reason shouldBe "agentName requires AGENT mode"
            } finally {
                f.service.shutdown()
            }
        }

        "an unknown message cannot be commented" {
            val f = RerunFixture()
            try {
                f.send("one")
                val unknown = MessageContent.Annotation(eventId = UUID.randomUUID(), quote = "q", comment = "c")

                shouldThrow<BadRequestException> { f.service.addMessage(f.caseId, f.author, listOf(unknown)) }
            } finally {
                f.service.shutdown()
            }
        }
    })
