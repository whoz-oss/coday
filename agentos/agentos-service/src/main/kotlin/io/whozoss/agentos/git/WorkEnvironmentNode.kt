package io.whozoss.agentos.git

import io.whozoss.agentos.sdk.entity.EntityMetadata
import mu.KLogging
import org.springframework.data.annotation.CreatedBy
import org.springframework.data.annotation.CreatedDate
import org.springframework.data.annotation.LastModifiedBy
import org.springframework.data.annotation.LastModifiedDate
import org.springframework.data.annotation.Version
import org.springframework.data.neo4j.core.schema.Id
import org.springframework.data.neo4j.core.schema.Node
import tools.jackson.core.JacksonException
import tools.jackson.databind.cfg.DateTimeFeature
import tools.jackson.module.kotlin.jacksonMapperBuilder
import java.time.Instant
import java.util.UUID

/**
 * Spring Data Neo4j projection for [WorkEnvironment].
 *
 * An active row also carries the `ActiveWorkEnvironment` label, set and removed by
 * [Neo4jWorkEnvironmentRepository], like `ActiveNamespace`: soft deletion removes it, and the sweep indexes
 * live on it so they only hold what is still alive.
 *
 * No `BELONGS_TO` edge is materialised: an environment is reached by its id, which is also the id of the case it
 * was allocated for, and adding a second edge into the case graph would make the case queries ambiguous.
 *
 * [version] carries optimistic locking and tells Spring Data whether a save creates the row, so the
 * creation fields are audited only once.
 *
 * [settingsJson] holds the frozen [GitRepositorySettings] and [summaryJson] the last
 * [GitWorkspaceSummary]. Unlike other nodes, reading them never fails: one unreadable row would
 * otherwise break every sweep, file access and workspace list of the namespace that lists it. Such
 * an environment reads with null settings, which fails its preparation with a clear reason and gives its
 * cases no Git tool, or with no summary, which the next observation replaces. The warning names
 * the environment, never the JSON, since an admin wrote its setup command.
 *
 * The nodes of the former `CaseResourceBinding` label are not read any more: [WorkEnvironmentMigration] copies
 * them into this label once, and leaves them in place.
 */
@Node("WorkEnvironment")
data class WorkEnvironmentNode(
    @Id
    val id: String,
    val namespaceId: String,
    val name: String,
    /** A [BuildMethod] name. */
    val method: String = BuildMethod.WORKTREE.name,
    val createdForCaseId: String,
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
    /** Frozen absolute worktree path of an environment allocated with the new layout; absent on legacy rows. */
    val worktreePath: String? = null,
    /** Frozen config path relative to the Git root; empty string means the same directory, absent means none. */
    val configPathInRepository: String? = null,
    // EntityMetadata fields
    @Version val version: Long? = null,
    @CreatedDate val created: Instant = Instant.now(),
    @CreatedBy val createdBy: String? = null,
    @LastModifiedDate val modified: Instant = Instant.now(),
    @LastModifiedBy val modifiedBy: String? = null,
    val removed: Boolean? = null,
) {
    fun toDomain(): WorkEnvironment =
        WorkEnvironment(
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
            namespaceId = UUID.fromString(namespaceId),
            name = name,
            method = BuildMethod.valueOf(method),
            createdForCaseId = UUID.fromString(createdForCaseId),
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
        )

    companion object : KLogging() {
        /** Settings and summaries are written and read here only. Dates as ISO-8601 text. */
        private val MAPPER = jacksonMapperBuilder().disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS).build()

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
                    logger.warn { "Work environment $id has an unreadable $what (${e.javaClass.simpleName}) and is read without it" }
                    null
                }
            }

        fun fromDomain(environment: WorkEnvironment): WorkEnvironmentNode =
            WorkEnvironmentNode(
                id = environment.id.toString(),
                namespaceId = environment.namespaceId.toString(),
                name = environment.name,
                method = environment.method.name,
                createdForCaseId = environment.createdForCaseId.toString(),
                integrationConfigId = environment.integrationConfigId.toString(),
                status = environment.status.name,
                branchName = environment.branchName,
                baseSha = environment.baseSha,
                failureReason = environment.failureReason,
                settingsJson = environment.settings?.let { MAPPER.writeValueAsString(it) },
                summaryJson = environment.summary?.let { MAPPER.writeValueAsString(it) },
                cleanupReason = environment.cleanupReason,
                setupState = environment.setup.name,
                worktreePath = environment.worktreePath,
                configPathInRepository = environment.configPathInRepository,
                version = environment.metadata.version,
                created = environment.metadata.created,
                createdBy = environment.metadata.createdBy,
                modified = environment.metadata.modified,
                modifiedBy = environment.metadata.modifiedBy,
                removed = environment.metadata.removed.takeIf { it },
            )
    }
}
