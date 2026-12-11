package io.whozoss.agentos.git

import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.agentos.sdk.entity.EntityMetadata
import mu.KLogging
import org.springframework.data.annotation.CreatedBy
import org.springframework.data.annotation.CreatedDate
import org.springframework.data.annotation.LastModifiedBy
import org.springframework.data.annotation.LastModifiedDate
import org.springframework.data.annotation.Version
import org.springframework.data.neo4j.core.schema.Id
import org.springframework.data.neo4j.core.schema.Node
import java.time.Instant
import java.util.UUID

/**
 * Spring Data Neo4j projection for [CaseResourceBinding].
 *
 * An active row also carries the `ActiveCaseResourceBinding` label, set and removed by
 * [Neo4jCaseResourceBindingRepository]. The "one active binding per root case" constraint is
 * declared on that label, like `ActiveNamespace`, so soft deletion frees the slot by removing it.
 *
 * No `BELONGS_TO` edge is materialised: a binding is reached by its root case id, and adding a
 * second edge into the case graph would make the family-enumeration queries ambiguous.
 *
 * [version] carries optimistic locking and tells Spring Data whether a save creates the row, so the
 * creation fields are audited only once.
 *
 * [settingsJson] holds the frozen [GitRepositorySettings] and [summaryJson] the last
 * [GitWorkspaceSummary]. Unlike other nodes, reading them never fails: one unreadable row would
 * otherwise break every sweep, file access and workspace list of the namespace that lists it. Such
 * a binding reads with null settings, which fails its preparation with a clear reason and gives its
 * family no Git tool, or with no summary, which the next observation replaces. The warning names
 * the binding, never the JSON, since an admin wrote its setup command.
 */
@Node("CaseResourceBinding")
data class CaseResourceBindingNode(
    @Id
    val id: String,
    val rootCaseId: String,
    val namespaceId: String,
    val integrationConfigId: String,
    val status: String,
    val branchName: String? = null,
    val baseSha: String? = null,
    val failureReason: String? = null,
    val settingsJson: String? = null,
    val summaryJson: String? = null,
    val cleanupReason: String? = null,
    /** A [SetupState] name, like [status]. */
    val setupState: String = SetupState.NOT_STARTED.name,
    /** Frozen absolute worktree path of a binding allocated with the new layout; absent on legacy rows. */
    val worktreePath: String? = null,
    /** Frozen config path relative to the Git root; empty string means the same directory, absent means none. */
    val configPathInRepository: String? = null,
    /** When the worktree was last requested again after a release; absent on rows never restored. */
    val restoredAt: Instant? = null,
    // EntityMetadata fields
    @Version val version: Long? = null,
    @CreatedDate val created: Instant = Instant.now(),
    @CreatedBy val createdBy: String? = null,
    @LastModifiedDate val modified: Instant = Instant.now(),
    @LastModifiedBy val modifiedBy: String? = null,
    val removed: Boolean? = null,
) {
    fun toDomain(): CaseResourceBinding =
        CaseResourceBinding(
            metadata =
                EntityMetadata(
                    id = UUID.fromString(id),
                    created = created,
                    createdBy = createdBy,
                    modified = modified,
                    modifiedBy = modifiedBy,
                    removed = removed ?: false,
                    version = version,
                ),
            rootCaseId = UUID.fromString(rootCaseId),
            namespaceId = UUID.fromString(namespaceId),
            integrationConfigId = UUID.fromString(integrationConfigId),
            status = CaseResourceStatus.valueOf(status),
            branchName = branchName,
            baseSha = baseSha,
            failureReason = failureReason,
            settings = read(id, settingsJson, "workspace settings"),
            summary = read(id, summaryJson, "workspace summary"),
            cleanupReason = cleanupReason,
            setup = SetupState.valueOf(setupState),
            worktreePath = worktreePath,
            configPathInRepository = configPathInRepository,
            restoredAt = restoredAt,
        )

    companion object : KLogging() {
        /** Settings and summaries are written and read here only. Dates as ISO-8601 text. */
        private val MAPPER = jacksonObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)

        private inline fun <reified T> read(
            id: String,
            json: String?,
            what: String,
        ): T? =
            json?.let {
                try {
                    MAPPER.readValue(it, T::class.java)
                } catch (e: JacksonException) {
                    // Jackson quotes the offending text in its messages: name the failure, never the content.
                    logger.warn { "Binding $id has an unreadable $what (${e.javaClass.simpleName}) and is read without it" }
                    null
                }
            }

        fun fromDomain(binding: CaseResourceBinding): CaseResourceBindingNode =
            CaseResourceBindingNode(
                id = binding.id.toString(),
                rootCaseId = binding.rootCaseId.toString(),
                namespaceId = binding.namespaceId.toString(),
                integrationConfigId = binding.integrationConfigId.toString(),
                status = binding.status.name,
                branchName = binding.branchName,
                baseSha = binding.baseSha,
                failureReason = binding.failureReason,
                settingsJson = binding.settings?.let { MAPPER.writeValueAsString(it) },
                summaryJson = binding.summary?.let { MAPPER.writeValueAsString(it) },
                cleanupReason = binding.cleanupReason,
                setupState = binding.setup.name,
                worktreePath = binding.worktreePath,
                configPathInRepository = binding.configPathInRepository,
                restoredAt = binding.restoredAt,
                version = binding.metadata.version,
                created = binding.metadata.created,
                createdBy = binding.metadata.createdBy,
                modified = binding.metadata.modified,
                modifiedBy = binding.metadata.modifiedBy,
                removed = binding.metadata.removed.takeIf { it },
            )
    }
}
