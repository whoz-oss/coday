package io.whozoss.environments.docker

import io.whozoss.environments.WorkspaceCommand
import io.whozoss.environments.WorkspaceOutput
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Operator-owned CLI flags only. Workspace commands are sent exclusively to container stdin. */
internal class DockerCli {
    private val socket = System.getenv("DOCKER_HOST")?.takeIf { it.isNotBlank() }
        ?: execute(listOf("context", "inspect", "--format", "{{.Endpoints.docker.Host}}")).trim()

    init {
        require(socket.startsWith("unix:///")) { "A local Docker context is required" }
    }

    fun run(vararg args: String): String = raw(*args).trim()

    fun raw(vararg args: String): String = execute(listOf("--host", socket) + args)

    fun request(input: String, vararg args: String): String? = execute(listOf("--host", socket) + args, input)
        .takeIf { it.isNotEmpty() }

    /** Only the verified container ID goes on the CLI. Drain both streams even after truncation. */
    fun attach(id: String, command: WorkspaceCommand): WorkspaceOutput {
        val builder = ProcessBuilder("docker", "--host", socket, "start", "-a", "-i", id)
        builder.environment().remove("DOCKER_CONTEXT")
        val process = builder.start()
        val pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()
        fun drain(stream: java.io.InputStream) = pool.submit<String> {
            stream.use {
                val bytes = it.readNBytes(32769)
                it.transferTo(java.io.OutputStream.nullOutputStream())
                String(bytes, 0, minOf(bytes.size, 32768), Charsets.UTF_8) + if (bytes.size > 32768) "\n[truncated]" else ""
            }
        }
        try {
            val stdout = drain(process.inputStream)
            val stderr = drain(process.errorStream)
            val input = pool.submit { process.outputStream.use { it.write((command.command + "\n").toByteArray()) } }
            if (!process.waitFor(command.timeoutSeconds + 5, TimeUnit.SECONDS)) return WorkspaceOutput(-1, "", "", true)
            input.get(2, TimeUnit.SECONDS)
            val status = run("inspect", "--format", "{{.State.Status}}:{{.State.ExitCode}}:{{.State.OOMKilled}}", id).split(':')
            check(status.size == 3 && status[0] == "exited" && status[2] == "false")
            val code = status[1].toInt()
            check(code == process.exitValue())
            return WorkspaceOutput(code, stdout.get(2, TimeUnit.SECONDS), stderr.get(2, TimeUnit.SECONDS), code == 137)
        } finally {
            if (process.isAlive) process.destroyForcibly()
            pool.shutdownNow()
        }
    }

    private fun execute(args: List<String>, input: String? = null): String {
        // Only report the operation, never arguments, environment variables or raw daemon output.
        val operation = args[if (args.first() == "--host") 2 else 0]
        val builder = ProcessBuilder(listOf("docker") + args).redirectError(ProcessBuilder.Redirect.DISCARD)
        if (args.first() == "--host") builder.environment().remove("DOCKER_CONTEXT")
        val process = builder.start()
        try {
            process.outputStream.use { stream -> if (input != null) stream.write(input.toByteArray()) }
            val output = CompletableFuture.supplyAsync {
                process.inputStream.use { it.readNBytes(1_048_577) }
            }
            check(process.waitFor(45, TimeUnit.SECONDS)) { "Docker $operation timed out after 45s" }
            val bytes = output.get(5, TimeUnit.SECONDS)
            check(bytes.size <= 1_048_576) { "Docker $operation output exceeded 1 MiB" }
            if (input != null && process.exitValue() == 1) return ""
            check(process.exitValue() == 0) { "Docker $operation failed (exit ${process.exitValue()})" }
            return bytes.toString(Charsets.UTF_8)
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
