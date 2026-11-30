package io.whozoss.agentos.caseFlow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.api.case.AddMessageRequest
import io.whozoss.agentos.sdk.api.case.MessageAnnotationRequest
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.util.UUID

class MessageAnnotationsSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val caseId = UUID.randomUUID()
        val agent = Actor(id = "agent-1", displayName = "Dev", role = ActorRole.AGENT)
        val answer =
            MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = agent, content = listOf(MessageContent.Text("1. a\n2. b")))
        val otherCaseAnswer = answer.copy(metadata = EntityMetadata(), caseId = UUID.randomUUID())
        val warning = WarnEvent(namespaceId = namespaceId, caseId = caseId, message = "careful")
        val events: Map<UUID, CaseEvent> = listOf(answer, otherCaseAnswer, warning).associateBy { it.id }

        fun comment(
            eventId: UUID = answer.id,
            quote: String = "2. b",
            text: String = "why b?",
        ) = MessageContent.Annotation(eventId = eventId, quote = quote, comment = text)

        fun validate(
            vararg content: MessageContent,
            answerToEventId: UUID? = null,
            rerunOf: UUID? = null,
        ) = validateAnnotations(caseId, content.toList(), answerToEventId, rerunOf) { events[it] }

        "a message without comments is not checked" {
            validate(MessageContent.Text("hello"), answerToEventId = UUID.randomUUID())
        }

        "comments on messages of the case are accepted, with or without text" {
            validate(comment(), comment(quote = "1. a"), MessageContent.Text("fix both"))
            validate(comment())
        }

        "a comment on an event that is not a message of this case is refused" {
            listOf(UUID.randomUUID(), otherCaseAnswer.id, warning.id).forEach { eventId ->
                shouldThrow<BadRequestException> { validate(comment(eventId = eventId)) }.message shouldBe
                    "Message $eventId is not a message of this case"
            }
        }

        "a blank passage or comment is refused" {
            shouldThrow<BadRequestException> { validate(comment(quote = " \n")) }
            shouldThrow<BadRequestException> { validate(comment(text = "  ")) }
        }

        "too many comments, or too long ones, are refused" {
            shouldThrow<BadRequestException> {
                validate(*Array(MAX_ANNOTATIONS_PER_MESSAGE + 1) { comment() })
            }
            validate(*Array(MAX_ANNOTATIONS_PER_MESSAGE) { comment() })
            shouldThrow<BadRequestException> { validate(comment(quote = "q".repeat(MAX_ANNOTATION_QUOTE_CHARS + 1))) }
            shouldThrow<BadRequestException> { validate(comment(text = "c".repeat(MAX_ANNOTATION_COMMENT_CHARS + 1))) }
        }

        "an answer to a question or a re-run cannot carry comments" {
            shouldThrow<BadRequestException> { validate(comment(), answerToEventId = UUID.randomUUID()) }
            shouldThrow<BadRequestException> { validate(comment(), rerunOf = UUID.randomUUID()) }
        }

        "a request posts its comments first, then its text; a blank text is dropped only when comments are there" {
            val request =
                AddMessageRequest(
                    content = "fix it",
                    annotations = listOf(MessageAnnotationRequest(comment = "why b?", eventId = answer.id, quote = "2. b")),
                )
            request.toMessageContent() shouldBe listOf(comment(), MessageContent.Text("fix it"))
            request.copy(content = " ").toMessageContent() shouldBe listOf(comment())
            AddMessageRequest(content = "").toMessageContent() shouldBe listOf(MessageContent.Text(""))
            AddMessageRequest(content = "hi", annotations = emptyList()).toMessageContent() shouldBe listOf(MessageContent.Text("hi"))
        }
    })
