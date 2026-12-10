package io.whozoss.agentos.user

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
import io.whozoss.agentos.sdk.entity.Entity
import io.whozoss.agentos.sdk.entity.EntityMetadata

/**
 * Persistent data model representing a user in AgentOS.
 *
 * [externalId] is the identity provider key used to look up a user from an
 * incoming HTTP request (e.g. email resolved from a Cloudflare JWT or an
 * x-forwarded-email header). It is intentionally separate from [metadata.id]
 * so that the internal UUID stays stable even if the external identity changes.
 *
 * Implements [Entity] for standard CRUD operations.
 * No parent entity — users are root-level.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class User(
    override val metadata: EntityMetadata = EntityMetadata(),
    val externalId: String,
    val email: String = "",
    val firstname: String? = null,
    val lastname: String? = null,
    val bio: String? = null,
    val isAdmin: Boolean = false,
    /** BCP 47 language tag (e.g. "en", "fr", "en-US"). Null means no preference set. */
    val preferredLanguage: String? = null,
    /** Whether the user's conversation prompt stays cached through longer pauses between LLM calls. */
    val promptCacheTtl: PromptCacheTtl = PromptCacheTtl.STANDARD,
    /** Words the voice transcription is primed with. Null means the user never saved a list: the default applies. */
    val customTranscriptionWords: List<String>? = null,
) : Entity {
    /** The user's saved list (possibly empty), else [DEFAULT_CUSTOM_TRANSCRIPTION_WORDS]. */
    fun effectiveCustomTranscriptionWords(): List<String> =
        customTranscriptionWords ?: DEFAULT_CUSTOM_TRANSCRIPTION_WORDS

    /**
     * Full name when available, else the email, else the UUID string: a guaranteed non-blank identity label that
     * is as readable as what is known about the user.
     */
    fun displayName(): String =
        listOfNotNull(firstname, lastname)
            .joinToString(" ")
            .ifBlank { email.ifBlank { id.toString() } }
}

/** Words shipped for every user until they save their own list. */
val DEFAULT_CUSTOM_TRANSCRIPTION_WORDS: List<String> = listOf("Whoz", "Caerus", "Coday")

/** Trims each word, drops the blank ones and the repeats, keeps the order. */
fun List<String>.normalizedTranscriptionWords(): List<String> =
    map(String::trim).filter(String::isNotEmpty).distinct()
