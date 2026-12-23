package io.whozoss.agentos.configFile

import io.whozoss.agentos.agentConfig.AgentConfigRepository
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.integrationConfig.IntegrationConfigRepository
import io.whozoss.agentos.integrationConfig.IntegrationConfigService
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.plugin.filesystem.ConfigFile
import io.whozoss.agentos.plugin.filesystem.ConfigFileSource
import io.whozoss.agentos.plugin.filesystem.FilesystemEntityKind
import io.whozoss.agentos.prompt.PromptRepository
import io.whozoss.agentos.prompt.PromptService
import io.whozoss.agentos.scheduledPrompt.ScheduledPromptRepository
import io.whozoss.agentos.sdk.entity.Entity
import io.whozoss.agentos.skill.FilesystemSkillRepository
import io.whozoss.agentos.skill.SkillRepository
import io.whozoss.agentos.skill.SkillService
import io.whozoss.agentos.logging.warnSafe
import mu.KLogging
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.name

/**
 * Tells, for each config file of a namespace, whether AgentOS reads the file or a database copy that
 * masks it; shows the differences between the two; writes a copy back to its file, or discards it.
 *
 * Both sides are rendered with the file models ([agentFileModel] and its siblings), the ones the YAML
 * exports write: a copy is "modified" only when it differs from its file in the fields they share, never
 * because of the file's formatting or comments, nor of what the forms change on their own (the spaces
 * around a text, see [withTrimmedTexts], the order of an agent's lists, see [agentFileModel]).
 *
 * [writeToFile] writes only those shared fields, and only the ones the copy changes: the rest of the
 * file stays as it is ([planYamlFile]), namely what AgentOS does not read ([ConfigFileDiffDto.unread]) and
 * what only a file holds ([ConfigFileDiffDto.fileOnly]). The diff shows the file as it is against the file
 * as the write would leave it, which is also what [download] hands out.
 *
 * Permissions are the callers' concern.
 */
@Service
class ConfigFileService(
    agentConfigRepository: AgentConfigRepository,
    integrationConfigRepository: IntegrationConfigRepository,
    skillRepository: SkillRepository,
    promptRepository: PromptRepository,
    agentConfigService: AgentConfigService,
    integrationConfigService: IntegrationConfigService,
    skillService: SkillService,
    promptService: PromptService,
    scheduledPromptRepository: ScheduledPromptRepository,
    private val namespaceRepository: NamespaceRepository,
    @param:Qualifier("yamlExportMapper") private val yamlMapper: ObjectMapper,
) {
    private val kinds: Map<FilesystemEntityKind, KindSupport<*>> =
        listOf(
            KindSupport(
                kind = FilesystemEntityKind.AGENT,
                source = agentConfigRepository,
                find = { agentConfigRepository.findByIds(listOf(it)).firstOrNull() },
                sharedNamespaceOf = { it.namespaceId },
                nameOf = { it.name },
                render = { agent, file ->
                    val comparable = agent.withTrimmedTexts().withoutFileOnlyFields()
                    single(file, agentFileModel(comparable, orderOf = file.entity))
                },
                unread = { _, content -> unreadYamlFields(FilesystemEntityKind.AGENT, content, yamlMapper) },
                plan = { raw, fileModel, copyModel, _, _ ->
                    val written = AGENT_FILE_KEYS - AGENT_FILE_ONLY_KEYS
                    planYamlFile(raw, fileModel, copyModel, written, yamlMapper, AGENT_FILE_ALIASES)
                },
                fileOnly = { file -> agentFileOnlyFields(file.entity) },
                delete = agentConfigService::delete,
                deleteBlockers = { agent ->
                    val prompts = promptRepository.countActiveByAgentConfigId(agent.metadata.id)
                    val schedulers = scheduledPromptRepository.countActiveByAgentConfigId(agent.metadata.id)
                    listOfNotNull(
                        attachedMessage(prompts, schedulers)?.let { attached ->
                            "$attached attached to this agent config: deleting it would delete them, and an agent file " +
                                "cannot hold them. Delete them first, or keep the database copy."
                        },
                    )
                },
            ),
            KindSupport(
                kind = FilesystemEntityKind.INTEGRATION,
                source = integrationConfigRepository,
                find = { integrationConfigRepository.findByIds(listOf(it)).firstOrNull() },
                sharedNamespaceOf = { config -> config.namespaceId.takeIf { config.userId == null } },
                nameOf = { it.name },
                render = { config, file -> single(file, integrationFileModel(config.withTrimmedTexts(), file.root.toString())) },
                unread = { _, content -> unreadYamlFields(FilesystemEntityKind.INTEGRATION, content, yamlMapper) },
                plan = { raw, fileModel, copyModel, _, _ ->
                    planYamlFile(raw, fileModel, copyModel, INTEGRATION_FILE_KEYS, yamlMapper)
                },
                delete = integrationConfigService::delete,
                writeBlockers = { config ->
                    credentialParameters(config.parameters).map { path ->
                        "The parameter $path looks like a credential: a config file is meant to be committed. " +
                            "Move it to an auth setting first."
                    }
                },
            ),
            KindSupport(
                kind = FilesystemEntityKind.SKILL,
                source = skillRepository,
                find = { skillRepository.findByIds(listOf(it)).firstOrNull() },
                sharedNamespaceOf = { it.namespaceId },
                nameOf = { it.name },
                render = { skill, file ->
                    val directory = file.root.relativize(file.file.parent).invariantSeparatorsPathString
                    val resources = skill.resources.mapKeys { (resource, _) -> "$directory/$resource" }
                    RenderedConfig(
                        // A resource of the same path as SKILL.md would replace it: it comes first, SKILL.md wins.
                        files = resources + mapOf(file.relativePath to skillFileContent(skill.withTrimmedTexts(), yamlMapper)),
                    )
                },
                unread = { file, content -> unreadSkillFields(content, file.entity, yamlMapper) },
                plan = { raw, fileContent, copyContent, file, skill ->
                    planSkillFile(raw, fileContent, copyContent, skill.body != file.entity.body, yamlMapper)
                },
                delete = skillService::delete,
            ),
            KindSupport(
                kind = FilesystemEntityKind.PROMPT,
                source = promptRepository,
                find = { promptRepository.findByIds(listOf(it)).firstOrNull() },
                sharedNamespaceOf = { prompt -> prompt.namespaceId.takeIf { prompt.userId == null } },
                nameOf = { it.name },
                render = { prompt, file -> single(file, promptFileModel(prompt.withTrimmedTexts()), promptFileLosses(prompt)) },
                unread = { _, content -> unreadYamlFields(FilesystemEntityKind.PROMPT, content, yamlMapper) },
                plan = { raw, fileModel, copyModel, _, _ ->
                    planYamlFile(raw, fileModel, copyModel, PROMPT_FILE_KEYS, yamlMapper)
                },
                delete = promptService::delete,
                deleteBlockers = { prompt ->
                    listOfNotNull(
                        "A scheduled prompt uses this prompt: deleting it is refused while the scheduler exists."
                            .takeIf { scheduledPromptRepository.existsActiveByPromptTemplateId(prompt.metadata.id) },
                    )
                },
            ),
        ).associateBy { it.kind }

    /** The config files of [namespaceId], of one [kind] or of every kind, sorted by kind then name. */
    fun list(
        namespaceId: UUID,
        kind: FilesystemEntityKind? = null,
    ): List<ConfigFileDto> = kinds.values.filter { kind == null || it.kind == kind }.flatMap { it.statuses(namespaceId) }

    /**
     * The differences between the database copy [configId] and the file it masks, the file being read
     * again from disk rather than from the cache, so that the user sees what a write would replace.
     *
     * @throws ResourceNotFoundException when [configId] is unknown or masks no file (a file config, a
     * database-only config, a platform or personal one).
     */
    fun diff(
        kind: FilesystemEntityKind,
        configId: UUID,
    ): ConfigFileDiffDto = support(kind).diff(configId)

    /**
     * The database copy [configId] in its file format: the file that [writeToFile] would write, or the copy
     * alone, without the fields of the file it does not hold, when the file is to edit by hand
     * ([ConfigFileDiffDto.editByHand]).
     */
    fun download(
        kind: FilesystemEntityKind,
        configId: UUID,
    ): ConfigFileDownload = support(kind).download(configId)

    /**
     * Writes the database copy [configId] to the file it masks, then deletes the copy so that AgentOS
     * reads the file again, and later changes of the file (a `git pull`) are not masked anymore.
     *
     * Nothing is written when [expectedHash] (from [diff]) no longer matches the file and the copy, when the
     * copy holds something its file cannot (a credential, a prompt's targeting), or when deleting the copy
     * would delete other configs with it. A failed write leaves the copy as it was. The copy is deleted only
     * once AgentOS reads the written file back as the copy.
     */
    fun writeToFile(
        kind: FilesystemEntityKind,
        configId: UUID,
        expectedHash: String,
    ): ConfigFileWriteResultDto = support(kind).writeToFile(configId, expectedHash)

    /** Deletes the database copy [configId] without writing anything: AgentOS reads its file again. */
    fun discard(
        kind: FilesystemEntityKind,
        configId: UUID,
    ): ConfigFileWriteResultDto = support(kind).discard(configId)

    private fun support(kind: FilesystemEntityKind): KindSupport<*> = requireNotNull(kinds[kind]) { "No config file support for $kind" }

    private fun single(
        file: ConfigFile<*>,
        model: Map<String, Any?>,
        notes: List<String> = emptyList(),
    ) = RenderedConfig(mapOf(file.relativePath to yamlMapper.writeValueAsString(model)), notes)

    /** The other namespaces that read the files of [namespaceId]'s configPath: a write changes them too. */
    private fun alsoReadBy(namespaceId: UUID): List<String> {
        val namespaces = namespaceRepository.findByParent(NamespaceRepository.NAMESPACE_PARENT_KEY)
        val root = namespaces.firstOrNull { it.id == namespaceId }?.configPath?.let(::normalized) ?: return emptyList()
        return namespaces
            .filter { it.id != namespaceId && it.configPath?.let(::normalized) == root }
            .map { it.name }
            .sorted()
    }

    private fun normalized(path: String): Path = Path.of(path).toAbsolutePath().normalize()

    private inner class KindSupport<T : Entity>(
        val kind: FilesystemEntityKind,
        val source: ConfigFileSource<T>,
        val find: (UUID) -> T?,
        val sharedNamespaceOf: (T) -> UUID?,
        val nameOf: (T) -> String,
        val render: (T, ConfigFile<T>) -> RenderedConfig,
        /** What the file's main content holds and AgentOS does not read: a write keeps it. */
        val unread: (ConfigFile<T>, String) -> List<String>,
        /**
         * The main file as a write would leave it, from its content on disk and the file and the copy in
         * the file model: see [planYamlFile].
         */
        val plan: (raw: String, fileModel: String, copyModel: String, ConfigFile<T>, copy: T) -> PlannedFile,
        /** What of the file only a file holds, so that the copy runs without it: a write keeps it. */
        val fileOnly: (ConfigFile<T>) -> List<String> = { emptyList() },
        val delete: (UUID) -> Boolean,
        /** What, in the copy, a file cannot hold safely: refuses the write, not the discard. */
        val writeBlockers: (T) -> List<String> = { emptyList() },
        /** What deleting the copy would break: refuses both the write and the discard. */
        val deleteBlockers: (T) -> List<String> = { emptyList() },
    ) {
        fun statuses(namespaceId: UUID): List<ConfigFileDto> =
            source.configFiles(namespaceId).map { file ->
                val copy = file.overriddenBy
                ConfigFileDto(
                    kind = kind,
                    name = nameOf(file.entity),
                    path = file.relativePath,
                    state = if (copy == null) ConfigFileState.FILE else ConfigFileState.OVERRIDDEN,
                    configId = (copy ?: file.entity).metadata.id,
                    modified = copy?.let { render(it, file).files != render(file.entity, file).files },
                )
            }

        fun diff(configId: UUID): ConfigFileDiffDto {
            val override = resolve(configId)
            val others = (override.onDisk.keys + override.planned.keys).sorted()
            val paths = (listOf(override.file.relativePath) + others).distinct()
            val cannotDiscard = deleteBlockers(override.copy)
            return ConfigFileDiffDto(
                kind = kind,
                name = nameOf(override.copy),
                configId = configId,
                path = override.file.relativePath,
                modified = override.modified,
                files =
                    paths.map {
                        ConfigFileDiffEntryDto(
                            it,
                            override.onDisk[it],
                            override.planned[it],
                        )
                    },
                editByHand = override.refusal != null,
                notes = override.copySide.notes,
                unread = override.unread,
                fileOnly = override.fileOnly,
                lostOnWrite = override.lostOnWrite,
                hash = override.hash,
                alsoReadBy = alsoReadBy(override.namespaceId),
                cannotWrite = override.writeRefusals + writeBlockers(override.copy) + cannotDiscard,
                cannotDiscard = cannotDiscard,
            )
        }

        fun download(configId: UUID): ConfigFileDownload {
            val override = resolve(configId)
            val files = override.planned
            if (kind != FilesystemEntityKind.SKILL) {
                return ConfigFileDownload(
                    override.file.file.name,
                    files.getValue(override.file.relativePath).toByteArray(),
                )
            }
            // A skill is a folder: hand it out as a zip of that folder, to unpack under skills/.
            val skillsFolder = override.file.root.resolve(FilesystemSkillRepository.SKILLS_SUBDIR)
            val skillFolder = override.file.file.parent
            val zip = ByteArrayOutputStream()
            ZipOutputStream(zip).use { out ->
                files.toSortedMap().forEach { (path, content) ->
                    out.putNextEntry(ZipEntry(skillsFolder.relativize(override.file.root.resolve(path)).invariantSeparatorsPathString))
                    out.write(content.toByteArray())
                    out.closeEntry()
                }
            }
            return ConfigFileDownload("${skillFolder.name}.zip", zip.toByteArray())
        }

        fun writeToFile(
            configId: UUID,
            expectedHash: String,
        ): ConfigFileWriteResultDto {
            val override = resolve(configId)
            if (override.hash != expectedHash) {
                throw ConflictException(
                    "The file ${override.file.relativePath} or this copy changed since you opened the differences: reload them.",
                )
            }
            val refusals = override.writeRefusals + writeBlockers(override.copy) + deleteBlockers(override.copy)
            if (refusals.isNotEmpty()) throw UnprocessableEntityException(refusals.joinToString(" "))
            if (!override.modified) return deleteCopy(override, written = false)
            write(override)
            source.reloadConfigFiles(override.namespaceId)
            // Delete the copy only if AgentOS reads the written file back as the copy: what the parser skips
            // (a hidden resource, a file too large) would otherwise vanish from AgentOS with it.
            val readBack =
                source
                    .configFiles(override.namespaceId)
                    .firstOrNull { it.relativePath == override.file.relativePath }
                    ?.let { render(it.entity, it).files }
            if (readBack != override.copySide.files) {
                return ConfigFileWriteResultDto(
                    path = override.file.relativePath,
                    written = true,
                    copyDeleted = false,
                    message =
                        "The file is written, but AgentOS does not read it back as this copy, so the copy is kept. " +
                            "Compare them again to see what the file cannot hold.",
                )
            }
            return deleteCopy(override, written = true)
        }

        fun discard(configId: UUID): ConfigFileWriteResultDto {
            val override = resolve(configId)
            val refusals = deleteBlockers(override.copy)
            if (refusals.isNotEmpty()) throw UnprocessableEntityException(refusals.joinToString(" "))
            return deleteCopy(override, written = false)
        }

        /**
         * Writes every file of the copy, then removes the files of the old version the copy no longer has.
         * All the new contents are written to temporary files first, so a failure while writing replaces
         * nothing; then each one is moved over its target.
         */
        private fun write(override: Override<T>) {
            val root =
                override.file.root
                    .toAbsolutePath()
                    .normalize()
            // The folder this config owns: the skill's folder, or the kind's folder of a single file.
            val owned =
                override.file.file
                    .toAbsolutePath()
                    .normalize()
                    .parent
            val folder = root.relativize(owned).invariantSeparatorsPathString
            val targets = override.planned.mapKeys { (path, _) -> root.resolve(path).normalize() }
            val old =
                override.fileSide.files.keys
                    .map { root.resolve(it).normalize() }
            requireInside(owned, targets.keys + old, root)
            val staged = mutableMapOf<Path, Path>()
            try {
                targets.forEach { (target, content) -> staged[target] = stage(target, content) }
                staged.forEach { (target, temporary) ->
                    Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                }
                // Compared once the new files exist, so that a resource whose path only differs by `./` or by
                // case (on a case-insensitive disk) is not taken for an old one and deleted.
                old
                    .filter { previous ->
                        targets.keys.none {
                            it == previous || (
                                Files.exists(previous) &&
                                    Files.isSameFile(
                                        it,
                                        previous,
                                    )
                            )
                        }
                    }.forEach(Files::deleteIfExists)
            } catch (e: IOException) {
                logger.warnSafe(e, detail = { "file: ${override.file.file}" }) { "[ConfigFileService] Cannot write a config file" }
                throw ConfigFileWriteException(writeFailure(e, folder))
            } finally {
                staged.values.forEach { runCatching { Files.deleteIfExists(it) } }
            }
            logger.info { "[ConfigFileService] Wrote ${kind.name} '${nameOf(override.copy)}' to ${override.file.file}" }
        }

        /**
         * Refuses a path outside [owned], judged on the real paths so that a symbolic link (a committed
         * `link -> /`, a linked file) cannot take a write elsewhere.
         */
        private fun requireInside(
            owned: Path,
            paths: Collection<Path>,
            root: Path,
        ) {
            val ownedReal =
                try {
                    owned.toRealPath()
                } catch (e: IOException) {
                    throw ConfigFileWriteException(
                        writeFailure(
                            e,
                            root.relativize(owned).invariantSeparatorsPathString,
                        ),
                    )
                }
            paths.firstOrNull { Files.isSymbolicLink(it) || !realLocation(it).startsWith(ownedReal) }?.let {
                throw UnprocessableEntityException(
                    "${root.relativize(it).invariantSeparatorsPathString} is a symbolic link or outside the folder of this config.",
                )
            }
        }

        private fun deleteCopy(
            override: Override<T>,
            written: Boolean,
        ): ConfigFileWriteResultDto {
            val path = override.file.relativePath
            val deleted =
                try {
                    delete(override.copy.metadata.id)
                } catch (e: Exception) {
                    logger.warnSafe(e, detail = { "path: $path" }) {
                        "[ConfigFileService] Cannot delete the copy ${override.copy.metadata.id}"
                    }
                    false
                }
            return ConfigFileWriteResultDto(
                path = path,
                written = written,
                copyDeleted = deleted,
                message =
                    if (deleted) {
                        null
                    } else {
                        "${if (written) "The file is written, but the" else "The"} database copy could not be deleted: AgentOS " +
                            "still uses it. Try again."
                    },
            )
        }

        /** The copy [configId] and the file it masks, read again from disk. */
        private fun resolve(configId: UUID): Override<T> {
            val copy = find(configId) ?: throw ResourceNotFoundException("${kind.label} not found: $configId")
            val namespaceId =
                sharedNamespaceOf(copy)
                    ?: throw ResourceNotFoundException("${kind.label} $configId does not override a file")
            source.reloadConfigFiles(namespaceId)
            val file =
                source.configFiles(namespaceId).firstOrNull { it.overriddenBy?.metadata?.id == configId }
                    ?: throw ResourceNotFoundException("${kind.label} $configId does not override a file")
            val fileSide = render(file.entity, file)
            val copySide = render(copy, file)
            val onDisk =
                fileSide.files.keys
                    .mapNotNull { path -> readOrNull(file.root.resolve(path))?.let { path to it } }
                    .toMap()
            val main = file.relativePath
            val content = onDisk[main] ?: ""
            val plannedMain =
                if (fileSide.files == copySide.files) {
                    PlannedFile(content, emptySet())
                } else {
                    plan(content, fileSide.files[main].orEmpty(), copySide.files.getValue(main), file, copy)
                }
            val unread = unread(file, content)
            // What AgentOS does not read inside a field that the copy changes goes with that field. A
            // description AgentOS reads shortened is no longer kept once the copy gives a new one. A file
            // to edit by hand loses nothing: nothing is written.
            val lost =
                if (plannedMain.refusal != null) {
                    emptyList()
                } else {
                    unread.filter { topLevelField(it) in plannedMain.replaced }
                }
            return Override(
                copy =copy,
                file= file,
                namespaceId= namespaceId,
                fileSide =
                fileSide,
               copySide = copySide,
                onDisk = onDisk,
                planned = copySide.files + (main to plannedMain.content),
                unread= unread - lost.toSet(),
                fileOnly = fileOnly(file),
                lostOnWrite = lost - SKILL_DESCRIPTION_REFORMATTED,
                refusal = plannedMain.refusal,
                hash =
                hashOf(file, fileSide, copySide),
            )
        }
    }

    /**
     * A database [copy] and the [file] it masks: both rendered in the file format ([fileSide], [copySide]),
     * the files [onDisk], and the files as a write would leave them ([planned]).
     */
    private class Override<T>(
        val copy: T,
        val file: ConfigFile<T>,
        val namespaceId: UUID,
        val fileSide: RenderedConfig,
        val copySide: RenderedConfig,
        val onDisk: Map<String, String>,
        val planned: Map<String, String>,
        val unread: List<String>,
        val fileOnly: List<String>,
        val lostOnWrite: List<String>,
        /** Why the main file cannot be written field by field: the write is refused. */
        val refusal: String?,
        val hash: String,
    ) {
        val modified: Boolean get() = fileSide.files != copySide.files

        /** What the copy holds that its file cannot, and a file that cannot be written field by field. */
        val writeRefusals: List<String> get() = copySide.notes + listOfNotNull(refusal)
    }

    /** A config in its file format: content by path relative to the namespace's `configPath`. */
    private data class RenderedConfig(
        val files: Map<String, String>,
        val notes: List<String> = emptyList(),
    )

    companion object : KLogging() {
        private val MISSING = "\u0000missing\u0000".toByteArray()

        private fun readOrNull(path: Path): String? = runCatching { Files.readString(path) }.getOrNull()

        /** The top-level key of a field as [unreadYamlFields] names it: `parameters` for `parameters[0].hint`. */
        private fun topLevelField(field: String): String =
            field.substringBefore(' ').substringBefore('[').substringBefore('.')

        /** What a new config file gets on a POSIX file system: `rw-r--r--`, like a file a user creates. */
        private val NEW_FILE_PERMISSIONS = PosixFilePermissions.fromString("rw-r--r--")

        /**
         * Hash of what the user compares: the bytes of the files AgentOS read for this config (missing ones
         * included) and the copy in the file format. A write is refused when either changed since the diff.
         */
        private fun hashOf(
            file: ConfigFile<*>,
            fileSide: RenderedConfig,
            copySide: RenderedConfig,
        ): String {
            val digest = MessageDigest.getInstance("SHA-256")
            fileSide.files.keys.sorted().forEach { path ->
                digest.update(path.toByteArray())
                digest.update(0)
                digest.update(runCatching { Files.readAllBytes(file.root.resolve(path)) }.getOrNull() ?: MISSING)
                digest.update(0)
            }
            copySide.files.toSortedMap().forEach { (path, content) ->
                digest.update(path.toByteArray())
                digest.update(0)
                digest.update(content.toByteArray())
                digest.update(0)
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        /**
         * Writes [content] to a temporary file of [target]'s folder, created private, then gives it the
         * permissions of the file it will replace, or those of a file a user creates.
         */
        private fun stage(
            target: Path,
            content: String,
        ): Path {
            Files.createDirectories(target.parent)
            val permissions = runCatching { Files.getPosixFilePermissions(target) }.getOrNull() ?: NEW_FILE_PERMISSIONS
            val temporary = Files.createTempFile(target.parent, ".${target.name}.", ".tmp")
            Files.writeString(temporary, content)
            // A file system without POSIX permissions has nothing to keep.
            runCatching { Files.setPosixFilePermissions(temporary, permissions) }
            return temporary
        }

        /** Where [path] really is: its deepest existing ancestor resolved to its real path, then the rest. */
        private fun realLocation(path: Path): Path {
            var existing = path
            while (!Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.parent ?: return path
            return existing.toRealPath().resolve(existing.relativize(path)).normalize()
        }

        /** The cause of a failed write, in words for the user, from the exception type rather than its raw message. */
        private fun writeFailure(
            e: IOException,
            folder: String,
        ): String =
            when {
                e is AccessDeniedException || (
                    e is FileSystemException && e.reason?.contains(
                        "read-only",
                        ignoreCase = true,
                    ) == true
                ) -> {
                    "AgentOS is not allowed to write in $folder of this namespace's config folder."
                }

                e is NoSuchFileException -> {
                    "The folder $folder no longer exists in this namespace's config folder."
                }

                else -> {
                    "The file could not be written (${e.javaClass.simpleName})."
                }
            }

        private fun attachedMessage(
            prompts: Int,
            schedulers: Int,
        ): String? =
            listOfNotNull(
                prompts.takeIf { it > 0 }?.let { "$it prompt${if (it > 1) "s" else ""}" },
                schedulers.takeIf { it > 0 }?.let { "$it scheduled prompt${if (it > 1) "s" else ""}" },
            ).takeIf { it.isNotEmpty() }
                ?.joinToString(" and ")
                ?.let { "$it ${if (prompts + schedulers > 1) "are" else "is"}" }
    }
}

private val FilesystemEntityKind.label: String get() = name.lowercase().replaceFirstChar { it.uppercase() }

/** A file to hand to the user: what [ConfigFileService.writeToFile] would write. */
class ConfigFileDownload(
    val fileName: String,
    val content: ByteArray,
)
