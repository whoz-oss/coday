// Root build file for the coday-durable composite build (mirrors factory/build.gradle.kts).
plugins {
    id("dev.nx.gradle.project-graph") version ("0.1.10")
    base
}

group = "whoz-oss.durable"
version = libs.versions.durableService.get()

tasks.named("clean") {
    dependsOn(gradle.includedBuilds.map { it.task(":clean") })
}

tasks.named("build") {
    dependsOn(gradle.includedBuilds.map { it.task(":build") })
}

allprojects {
    apply {
        plugin("dev.nx.gradle.project-graph")
    }
}
