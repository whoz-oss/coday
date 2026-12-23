package io.whozoss.environments.docker

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Local development only. Never pass HTTP parameters or user commands to this adapter. */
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
