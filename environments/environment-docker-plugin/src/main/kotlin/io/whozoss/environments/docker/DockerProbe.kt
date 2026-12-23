package io.whozoss.environments.docker

import io.whozoss.environments.EnvironmentDefinition

/** A temporary BusyBox client joins only the workload network namespace. No shell in the workload. */
internal class DockerProbe(private val docker: DockerCli, private val helper: String) {
    fun read(id: String, definition: EnvironmentDefinition): String? {
        val request = "GET ${definition.readinessPath} HTTP/1.0\r\nHost: 127.0.0.1:${definition.port}\r\nConnection: close\r\n\r\n"
        val response = docker.request(request, "run", "--rm", "-i", "--pull=never", "--network=container:$id", "--read-only",
            "--cap-drop=ALL", "--security-opt=no-new-privileges", "--user=65534:65534", "--memory=32m",
            "--entrypoint=/bin/busybox", helper, "nc", "-w", "3", "127.0.0.1", definition.port.toString()) ?: return null
        if (!response.contains("\r\n\r\n")) return null
        val headers = response.substringBefore("\r\n\r\n")
        if (!headers.startsWith("HTTP/1.") || headers.substringBefore("\r\n").split(' ').getOrNull(1) != "200") return null
        if (headers.contains("transfer-encoding:", ignoreCase = true)) return null
        val body = response.substringAfter("\r\n\r\n")
        val lengths = headers.lines().filter { it.startsWith("Content-Length:", ignoreCase = true) }
        if (lengths.isNotEmpty() && lengths.singleOrNull()?.substringAfter(':')?.trim()?.toIntOrNull() != body.toByteArray().size) return null
        return body
    }

}
