package io.whozoss.environments

/** Test harness only. Pin the same Unix socket as the provider for every fixture operation. */
internal class FixtureDocker {
    private val socket = System.getenv("DOCKER_HOST")?.takeIf { it.isNotBlank() }
        ?: execute(listOf("context", "inspect", "--format", "{{.Endpoints.docker.Host}}"))

    init { require(socket.startsWith("unix:///")) }

    fun run(vararg args: String): String = execute(listOf("--host", socket) + args)

    private fun execute(args: List<String>): String {
        val builder = ProcessBuilder(listOf("docker") + args).redirectError(ProcessBuilder.Redirect.DISCARD)
        if (args.first() == "--host") builder.environment().remove("DOCKER_CONTEXT")
        val process = builder.start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0) { "Docker fixture command failed" }
        return output.trim()
    }
}
