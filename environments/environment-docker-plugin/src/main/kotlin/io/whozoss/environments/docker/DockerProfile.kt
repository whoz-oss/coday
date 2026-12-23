package io.whozoss.environments.docker

internal class DockerProfile(options: Map<String, String>) {
    val user = options.getValue("user")
    val volumePath = options["volume-path"]
    val memoryMb = options["memory-mb"]?.toInt() ?: 1024
    val cpus = options["cpus"]?.toInt() ?: 1
    val environment = options.filterKeys { it.startsWith("environment.") }.mapKeys { it.key.removePrefix("environment.") }
    init {
        require(options.keys.all { it in setOf("user", "volume-path", "memory-mb", "cpus") || it.startsWith("environment.") })
        require(user.matches(Regex("[1-9][0-9]{0,8}:[1-9][0-9]{0,8}")))
        require(volumePath == null || (volumePath.matches(Regex("/[a-zA-Z0-9_./-]+")) && ".." !in volumePath && "//" !in volumePath))
        require(environment.keys.all { it.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) })
        require(memoryMb in 32..16384 && cpus in 1..16)
    }
}
