package io.whozoss.environments.docker

import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.environments.EnvironmentKey
import java.util.UUID

/** Local Compose only. Never attach an arbitrary named container or an unowned bridge. */
internal class DockerNetworks(
    private val docker: DockerCli,
    private val mapper: ObjectMapper,
    private val gateway: String,
    private val installation: UUID,
) {
    private val label = "io.whozoss.private-network"
    fun name(key: EnvironmentKey) = "net-${key.resource()}"

    private fun gatewayId(): String {
        val info = mapper.readTree(docker.run("container", "inspect", gateway)).single()
        check(info.path("Config").path("Labels").path("io.whozoss.gateway").asText().equals(installation.toString(), ignoreCase = true))
        check(info.path("State").path("Running").asBoolean())
        return info.path("Id").asText()
    }

    private fun members(key: EnvironmentKey): Set<String> {
        val info = mapper.readTree(docker.run("network", "inspect", name(key))).single()
        check(info.path("Internal").asBoolean() && info.path("Driver").asText() == "bridge")
        check(info.path("Labels").path(label).asText() == key.resource())
        return info.path("Containers").fieldNames().asSequence().toSet()
    }

    fun ensure(key: EnvironmentKey) {
        val network = name(key)
        if (docker.run("network", "ls", "-q", "--filter", "name=^${network}$").isBlank()) {
            docker.run("network", "create", "--internal", "--label", "$label=${key.resource()}", network)
        }
        val known = docker.run("ps", "-aq", "--no-trunc", "--filter", "name=^/${key.resource()}$")
        val allowed = setOf(known, gatewayId())
        check(members(key).all { it in allowed })
    }

    @Synchronized fun attach(key: EnvironmentKey, workload: String) {
        val gatewayId = gatewayId()
        val current = members(key)
        check(workload in current && current.all { it == workload || it == gatewayId })
        if (gatewayId !in current) docker.run("network", "connect", name(key), gatewayId)
        check(members(key) == setOf(workload, gatewayId))
    }

    @Synchronized fun detach(key: EnvironmentKey) {
        val gatewayId = gatewayId()
        if (gatewayId in members(key)) docker.run("network", "disconnect", name(key), gatewayId)
    }
}
