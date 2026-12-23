package io.whozoss.environments.docker

import io.whozoss.environments.*

import com.fasterxml.jackson.databind.ObjectMapper
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

internal class DockerEnvironmentBackend(
    private val docker: DockerCli,
    private val mapper: ObjectMapper,
    private val config: ProviderContext,
    private val settings: DockerSettings,
) : EnvironmentProvider, ExecutionProvider {
    private val profiles = config.catalogue.mapValues { DockerProfile(it.value.options) }
    private val networks = settings.gateway?.let { DockerNetworks(docker, mapper, it, config.installation) }

    init {
        config.catalogue.forEach { (name, definition) ->
            if (definition.capability == Capability.EXECUTION) {
                val profile = profiles.getValue(name)
                require(profile.volumePath == "/workspace" && profile.environment.isEmpty()) {
                    "Execution requires a dedicated /workspace volume and no environment injection"
                }
            }
        }
    }

    private inline fun <T> stage(name: String, action: () -> T): T = try {
        action()
    } catch (e: Exception) {
        System.getLogger(javaClass.name).log(System.Logger.Level.WARNING,
            "Workspace execution failed stage=$name reason=${e.javaClass.simpleName}")
        throw e
    }

    override fun execute(key: EnvironmentKey, command: WorkspaceCommand): WorkspaceOutput {
        require(key.installation == config.installation)
        val definition = config.catalogue.getValue(key.profile)
        require(definition.capability == Capability.EXECUTION && command.timeoutSeconds <= definition.timeoutSeconds)
        val profile = profiles.getValue(key.profile)
        // A distinct volume namespace prevents accidentally mounting HTTP service data.
        val storage = "work-${key.resource()}"
        stage("prepare-volume") { prepareVolume(storage, profile.user) }
        val image = settings.images.getValue(key.profile)
        val platform = stage("inspect-image") {
            val info = mapper.readTree(docker.run("image", "inspect", image)).single()
            val cfg = info.path("Config")
            check(cfg.isObject)
            val volumes = cfg.path("Volumes")
            check(volumes.isMissingNode || volumes.isNull || volumes.isObject && volumes.isEmpty)
            "${info.path("Os").asText()}/${info.path("Architecture").asText()}"
        }
        stage("check-attachments") { check(docker.run("ps", "-aq", "--filter", "volume=$storage").isEmpty()) }
        val id = stage("create-container") {
            docker.run("create", "--pull=never", "--platform", platform, "--name", key.resource(), "--interactive",
            "--label", installationLabel, "--label", "$ownerLabel=${key.resource()}",
            "--label", "$ownerLabel.profile=${key.profile}", "--label", "$ownerLabel.namespace=${key.principal.namespaceId}",
            "--label", "$ownerLabel.user=${key.principal.userId}", "--network=none", "--user=${profile.user}",
            "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges", "--pids-limit=128",
            "--cpus=${profile.cpus}", "--memory=${profile.memoryMb}m", "--memory-swap=${profile.memoryMb}m",
            "--tmpfs=/tmp:rw,nosuid,nodev,size=64m", "--log-driver=none", "--no-healthcheck",
            "--mount", "type=volume,src=$storage,dst=/workspace,volume-nocopy", "--workdir=${command.directory}",
            "--entrypoint=/usr/bin/timeout", image, "--signal=KILL", "${command.timeoutSeconds}s",
            "/bin/bash", "--noprofile", "--norc", "-s").also { check(it.matches(Regex("[0-9a-f]{64}"))) }
        }
        try {
            return stage("start-and-attach") { docker.attach(id, command) }
        } finally {
            val interrupted = Thread.interrupted()
            try { stage("remove-container") { docker.run("rm", "--force", id) } } finally { if (interrupted) Thread.currentThread().interrupt() }
        }
    }

    override fun resolve(key: EnvironmentKey): java.net.URI {
        val network = checkNotNull(networks)
        val id = ids.getValue(key)
        check(running(key, id))
        network.attach(key, id)
        return java.net.URI("http://${key.resource()}:${config.catalogue.getValue(key.profile).port}")
    }
    private val http = DockerProbe(docker, settings.helperImage)
    private val ids = ConcurrentHashMap<EnvironmentKey, String>()
    private val ownerLabel = "io.whozoss.environment"
    private val installationLabel = "$ownerLabel.installation=${config.installation}"

    override fun runningKeys(): Set<EnvironmentKey> {
        val format = listOf("profile", "namespace", "user").joinToString("|") { "{{.Label \"$ownerLabel.$it\"}}" }
        val rows = docker.run("ps", "--filter", "label=$installationLabel", "--format", "{{.Names}}|$format")
        return rows.lineSequence().filter { it.isNotBlank() }.map { row ->
            val parts = row.split('|')
            check(parts.size == 4) { "Invalid managed container metadata" }
            val principal = Principal(java.util.UUID.fromString(parts[2]), java.util.UUID.fromString(parts[3]))
            val key = EnvironmentKey(config.installation, parts[1], principal)
            check(parts[0] == key.resource()) { "Unexpected managed container name" }
            key
        }.toSet()
    }

    private fun verifyVolume(name: String) {
        val labels = docker.run("volume", "inspect", "-f", "{{json .Labels}}", name)
        check(mapper.readTree(labels).path(ownerLabel).asText() == name) { "Unmanaged volume" }
        if (name.startsWith("work-")) {
            val volume = mapper.readTree(docker.run("volume", "inspect", name)).single()
            val options = volume.path("Options")
            check(volume.path("Driver").asText() == "local" &&
                (options.isMissingNode || options.isNull || options.isObject && options.isEmpty))
        }
    }

    private fun prepareVolume(name: String, user: String) {
        if (docker.run("volume", "ls", "-q", "--filter", "name=^${name}$").isEmpty()) {
            docker.run("volume", "create", "--label", "$ownerLabel=$name", name)
            verifyVolume(name)
            docker.run("run", "--rm", "--pull=never", "--network=none", "--read-only", "--user=0:0",
                "--cap-drop=ALL", "--cap-add=CHOWN", "--security-opt=no-new-privileges",
                "--mount", "type=volume,src=$name,dst=/volume", "--entrypoint=/bin/chown", settings.helperImage, user, "/volume")
        } else verifyVolume(name)
    }

    private fun create(key: EnvironmentKey, definition: DockerProfile, image: String): String {
        val name = key.resource()
        val platform = docker.run("image", "inspect", "-f", "{{.Os}}/{{.Architecture}}", image)
        val args = mutableListOf("create", "--pull=never", "--platform", platform, "--name", name,
            "--label", "$ownerLabel=$name", "--label", installationLabel,
            "--label", "$ownerLabel.profile=${key.profile}", "--label", "$ownerLabel.namespace=${key.principal.namespaceId}",
            "--label", "$ownerLabel.user=${key.principal.userId}", "--network=${networks?.name(key) ?: "none"}", "--user=${definition.user}", "--read-only",
            "--tmpfs=/tmp:rw,nosuid,nodev,size=64m", "--cap-drop=ALL", "--security-opt=no-new-privileges",
            "--memory=${definition.memoryMb}m", "--cpus=${definition.cpus}", "--pids-limit=128")
        definition.volumePath?.let {
            prepareVolume(name, definition.user)
            args.addAll(listOf("--mount", "type=volume,src=$name,dst=$it"))
        }
        definition.environment.forEach { (variable, value) -> args.addAll(listOf("-e", "$variable=$value")) }
        args.add(image)
        return docker.run(*args.toTypedArray())
    }

    private fun running(key: EnvironmentKey, id: String): Boolean {
        val name = key.resource()
        val definition = profiles.getValue(key.profile)
        val info = mapper.readTree(docker.run("container", "inspect", id)).single()
        val host = info.path("HostConfig")
        val cfg = info.path("Config")
        check(info.path("Name").asText() == "/$name" && info.path("Image").asText() == settings.images.getValue(key.profile))
        val labels = cfg.path("Labels")
        check(labels.path(ownerLabel).asText() == name && cfg.path("User").asText() == definition.user)
        check(labels.path("$ownerLabel.installation").asText() == key.installation.toString() &&
            labels.path("$ownerLabel.profile").asText() == key.profile &&
            labels.path("$ownerLabel.namespace").asText() == key.principal.namespaceId.toString() &&
            labels.path("$ownerLabel.user").asText() == key.principal.userId.toString()) { "Unverified ownership" }
        check(host.path("NetworkMode").asText() == (networks?.name(key) ?: "none") && host.path("PortBindings").size() == 0)
        check(host.path("ReadonlyRootfs").asBoolean() && !host.path("Privileged").asBoolean(true))
        val mounts = info.path("Mounts").filter { it.path("Type").asText() != "tmpfs" }
        if (definition.volumePath == null) check(mounts.isEmpty()) else {
            verifyVolume(name)
            val mount = mounts.single()
            check(mount.path("Type").asText() == "volume" && mount.path("Name").asText() == name &&
                mount.path("Destination").asText() == definition.volumePath)
        }
        return info.path("State").path("Running").asBoolean()
    }

    override fun ensureRunning(key: EnvironmentKey) {
        require(key.installation == config.installation && config.catalogue.getValue(key.profile).capability == Capability.HTTP)
        val definition = profiles.getValue(key.profile)
        val name = key.resource()
        val previous = docker.run("ps", "-aq", "--no-trunc", "--filter", "name=^/$name$")
        if (definition.volumePath != null) {
            val attached = docker.run("ps", "-aq", "--no-trunc", "--filter", "volume=$name")
            check(attached == previous) { "Unexpected volume attachment" }
        }
        networks?.ensure(key)
        val id = previous.ifEmpty {
            create(key, definition, settings.images.getValue(key.profile)).also {
                System.getLogger(javaClass.name).log(System.Logger.Level.INFO, "Created environment $name")
            }
        }
        if (!running(key, id)) docker.run("start", id)
        ids[key] = id
    }

    override fun read(key: EnvironmentKey, definition: EnvironmentDefinition): String? {
        // A sweep after restart may inspect a running instance, but must never start a stopped one.
        val id = ids.computeIfAbsent(key) {
            val existing = docker.run("ps", "-q", "--no-trunc", "--filter", "name=^/${key.resource()}$")
            check(existing.isNotBlank() && running(key, existing))
            existing
        }
        return http.read(id, definition)
    }

    override fun stopKeepingVolume(key: EnvironmentKey, grace: Duration) {
        val id = ids.getValue(key)
        check(running(key, id))
        docker.run("stop", "-t", grace.seconds.toString(), id)
        ids.remove(key, id)
        networks?.detach(key)
    }
}
