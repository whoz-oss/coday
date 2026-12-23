plugins {
    id("dev.nx.gradle.project-graph") version ("0.1.10")
    alias(libs.plugins.kotlin.jvm)
    `maven-publish`
}

group = "whoz-oss.agentos"
version = libs.versions.agentosSdk.get()
description = "AgentOS SDK - Plugin interfaces and extension points"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(libs.versions.java.get().toInt())
    }
    targetCompatibility = JavaVersion.toVersion(libs.versions.kotlinJvmTarget.get())
    withSourcesJar()
    withJavadocJar()
}

dependencies {
    // Jakarta Validation API (@NotNull, @NotBlank, @Size, etc.) — annotation-only, never bundled.
    // Allows api.* DTOs to carry constraint annotations so both the service (Bean Validation)
    // and external consumers can share the same declared constraints.
    compileOnly(libs.jakarta.validation.api)

    // Swagger/OpenAPI annotations (@Schema etc.) — annotation-only, never bundled.
    // Allows api.* DTOs to carry @Schema(name=...) so the generated OpenAPI spec uses
    // clean schema names. Must stay aligned with the springdoc version in agentos-service.
    compileOnly(libs.swagger.annotations)

    // SLF4J API — the safe-logging helpers (io.whozoss.agentos.sdk.logging) are extensions on org.slf4j.Logger. Declared
    // explicitly rather than relying on the version pf4j brings; compileOnly, so the SDK adds no runtime dependency:
    // the service and its plugin classloaders already provide it.
    compileOnly(libs.slf4j.api)

    // Jackson annotations for JSON polymorphism on CaseEvent
    api(libs.jackson.annotations)

    // PF4J Plugin Framework - Only dependency for SDK
    api(libs.pf4j) {
        exclude(group = "org.slf4j", module = "slf4j-reload4j")
        exclude(group = "org.slf4j", module = "slf4j-log4j12")
    }

    // Kotlin standard library
    implementation(libs.kotlin.stdlib)

    // Jackson for JSON deserialization in executeWithJson
    api(libs.jackson.module.kotlin)

    // Kotlin Coroutines
    api(libs.kotlinx.coroutines.core)

    // Test dependencies
    testImplementation(libs.bundles.testing.common)
    // SLF4J binding for tests: SafeLoggingSpec attaches a Logback ListAppender to check what each level receives.
    testImplementation(libs.logback.classic)
    testRuntimeOnly(libs.junit.platform.launcher)
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict")
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.fromTarget(libs.versions.kotlinJvmTarget.get()))
    }
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])

            pom {
                name.set("AgentOS SDK")
                description.set("Plugin interfaces and extension points for developing AgentOS plugins")
                url.set("https://github.com/whoz-oss/coday")

                licenses {
                    license {
                        name.set("Apache License 2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0")
                    }
                }

                developers {
                    developer {
                        id.set("whoz-oss")
                        name.set("Whoz OSS")
                        email.set("oss@whoz.com")
                    }
                }

                scm {
                    connection.set("scm:git:git://github.com/whoz-oss/coday.git")
                    developerConnection.set("scm:git:ssh://github.com/whoz-oss/coday.git")
                    url.set("https://github.com/whoz-oss/coday")
                }
            }
        }
    }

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

tasks.withType<Test> {
    useJUnitPlatform()
}

allprojects {
    apply {
        plugin("dev.nx.gradle.project-graph")
    }
}
