plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.kapt)
    `maven-publish`
}
group = "whoz-oss.environments"
version = libs.versions.environments.get()
kotlin { jvmToolchain(libs.versions.java.get().toInt()) }
java { withSourcesJar() }

dependencies {
    compileOnly(libs.environment.sdk)
    compileOnly(libs.pf4j)
    kapt(libs.pf4j)
    compileOnly(libs.jackson.databind)
}
kapt { arguments { arg("pf4j.storageClassName", "org.pf4j.processor.LegacyExtensionStorage") } }
tasks.jar {
    archiveFileName.set("docker.jar")
    manifest.attributes(mapOf("Plugin-Id" to "docker", "Plugin-Version" to project.version,
        "Plugin-Provider" to "whoz-oss",
        "Plugin-Class" to "io.whozoss.environments.docker.DockerPlugin"))
}
publishing { publications { create<MavenPublication>("provider") { from(components["java"]) } } }
