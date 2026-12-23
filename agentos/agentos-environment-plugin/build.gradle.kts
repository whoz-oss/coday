plugins {
    id("dev.nx.gradle.project-graph") version "0.1.10"
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.kapt)
    `maven-publish`
}
group = "whoz-oss.agentos"
version = libs.versions.agentosService.get()
java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(libs.versions.java.get().toInt()))
    targetCompatibility = JavaVersion.toVersion(libs.versions.kotlinJvmTarget.get())
    withSourcesJar()
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.fromTarget(libs.versions.kotlinJvmTarget.get())) } }
val sdk = "whoz-oss.agentos:agentos-sdk:${libs.versions.agentosSdk.get()}"
dependencies {
    compileOnly(sdk)
    compileOnly(libs.pf4j)
    compileOnly(libs.bundles.jackson)
    kapt(libs.pf4j)
    testImplementation(sdk)
    testImplementation(libs.bundles.jackson)
    testImplementation(libs.bundles.testing.common)
    testRuntimeOnly(libs.junit.platform.launcher)
}
kapt { arguments { arg("pf4j.storageClassName", "org.pf4j.processor.LegacyExtensionStorage") } }
tasks.jar {
    manifest.attributes(mapOf("Plugin-Id" to project.name, "Plugin-Version" to project.version,
        "Plugin-Provider" to "whoz-oss", "Plugin-Class" to "io.whozoss.agentos.plugins.environment.EnvironmentPlugin"))
}
tasks.test { useJUnitPlatform() }
publishing {
    publications { create<MavenPublication>("maven") { from(components["java"]) } }
    repositories {
        mavenLocal()
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/whoz-oss/coday")
            credentials {
                username = project.findProperty("gpr.user") as String? ?: System.getenv("GITHUB_ACTOR")
                password = project.findProperty("gpr.key") as String? ?: System.getenv("GITHUB_TOKEN")
            }
        }
    }
}
