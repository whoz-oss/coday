plugins {
    kotlin("jvm") version "2.3.20"
    kotlin("kapt") version "2.3.20"
    `maven-publish`
}
group = "whoz-oss.environments"
version = "1.0.0"
kotlin { jvmToolchain(25) }
dependencies {
    compileOnly("whoz-oss.environments:environment-sdk:1.0.0")
    compileOnly("org.pf4j:pf4j:3.13.0")
    kapt("org.pf4j:pf4j:3.13.0")
    compileOnly("com.fasterxml.jackson.core:jackson-databind:2.19.4")
}
kapt { arguments { arg("pf4j.storageClassName", "org.pf4j.processor.LegacyExtensionStorage") } }
tasks.jar {
    archiveFileName.set("docker.jar")
    manifest.attributes(mapOf("Plugin-Id" to "docker", "Plugin-Version" to project.version,
        "Plugin-Provider" to "whoz-oss",
        "Plugin-Class" to "io.whozoss.environments.docker.DockerPlugin"))
}
publishing { publications { create<MavenPublication>("provider") { from(components["java"]) } } }
