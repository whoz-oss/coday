package io.whozoss.agentos.chatbridge

import org.springframework.data.annotation.LastModifiedDate
import org.springframework.data.neo4j.core.schema.Id
import org.springframework.data.neo4j.core.schema.Node
import org.springframework.data.neo4j.repository.Neo4jRepository
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/**
 * No `@Version`: a second `save` of the same id must update the row, and a versioned entity would throw. [lastEventId] is
 * the bridge event last stored in the case, null before the first store and on nodes written before it existed.
 */
@Node("ChatBridgeConversation")
data class ChatBridgeConversation(
    @Id
    val id: String,
    val caseId: String,
    val lastEventId: String? = null,
    @LastModifiedDate val modified: Instant = Instant.now(),
)

interface ChatBridgeConversationRepository : Neo4jRepository<ChatBridgeConversation, String>

/** Length-prefixed, so that no two lists of parts collide and an absent part differs from an empty one. */
fun conversationKey(
    namespaceId: UUID,
    userId: UUID,
    parts: List<String?>,
): String {
    val digest = MessageDigest.getInstance("SHA-256")
    (listOf<String?>(namespaceId.toString(), userId.toString()) + parts).forEach { part ->
        val bytes = part?.toByteArray(Charsets.UTF_8)
        digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes?.size ?: -1).array())
        bytes?.let(digest::update)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
