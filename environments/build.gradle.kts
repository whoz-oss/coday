plugins { base }

group = "whoz-oss.environments"
version = libs.versions.environments.get()

// Aggregate lifecycle tasks only. Never install a provider or run external infrastructure tests.
val modules = gradle.includedBuilds
for (taskName in listOf("assemble", "check", "build", "clean")) {
    val moduleTasks = modules.map { it.task(":$taskName") }
    tasks.named(taskName) { dependsOn(moduleTasks) }
}

tasks.register("test") {
    group = "verification"
    dependsOn(modules.map { it.task(":test") })
}
