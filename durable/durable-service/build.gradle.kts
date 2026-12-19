import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.spring.dependency.management)
    alias(libs.plugins.springdoc.openapi)
}

group = "whoz-oss.durable"
version = libs.versions.durableService.get()
description = "coday-durable — durable Datadog log sweeps that open Factory bug-fix workflows"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(libs.versions.java.get().toInt())
    }
    targetCompatibility = JavaVersion.toVersion(libs.versions.kotlinJvmTarget.get())
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xemit-jvm-type-annotations")
        jvmTarget.set(JvmTarget.fromTarget(libs.versions.kotlinJvmTarget.get()))
    }
}

dependencies {
    // Spring Boot
    implementation(libs.spring.boot.starter.web)
    implementation(libs.spring.boot.starter.actuator)
    implementation("org.springframework.boot:spring-boot-starter-validation")

    // Persistence — dedicated Neo4j (embedded engine or standalone server), same model as Factory.
    implementation(libs.spring.boot.starter.data.neo4j)

    // Netty 4.2.x — neo4j-embedded 2026.x BoltServer needs it; Spring Boot BOM pins 4.1.x.
    runtimeOnly("io.netty:netty-transport-classes-epoll:${libs.versions.netty.get()}")
    runtimeOnly("io.netty:netty-transport-classes-kqueue:${libs.versions.netty.get()}")
    runtimeOnly("io.netty:netty-common:${libs.versions.netty.get()}")
    runtimeOnly("io.netty:netty-buffer:${libs.versions.netty.get()}")
    runtimeOnly("io.netty:netty-transport:${libs.versions.netty.get()}")
    runtimeOnly("io.netty:netty-handler:${libs.versions.netty.get()}")
    runtimeOnly("io.netty:netty-codec:${libs.versions.netty.get()}")
    runtimeOnly("io.netty:netty-resolver:${libs.versions.netty.get()}")

    // Neo4j embedded engine (Community Edition), active when durable.persistence.mode=embedded-neo4j.
    implementation(libs.neo4j.embedded) {
        exclude(group = "org.slf4j")
        exclude(group = "org.apache.logging.log4j", module = "log4j-slf4j-impl")
        exclude(group = "org.apache.logging.log4j", module = "log4j-slf4j2-impl")
        exclude(group = "org.neo4j.driver", module = "neo4j-java-driver")
    }

    // OpenAPI / Swagger UI
    implementation(libs.springdoc.openapi.starter)

    // Logging
    implementation(libs.klogger)

    // Jackson
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson.datatype.jsr310)
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml")

    // Kotlin
    implementation(libs.bundles.kotlin.common)

    // Test
    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlin.test.junit5)
    // Reads the agent HTTP contract (OpenAPI) and the agentos-config YAML in the contract tests.
    testImplementation("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml")
    testRuntimeOnly(libs.junit.platform.launcher)
    // In-process Neo4j for the store tests (no Docker, no BoltServer).
    testImplementation(libs.neo4j.harness) {
        exclude(group = "org.slf4j")
        exclude(group = "org.apache.logging.log4j", module = "log4j-slf4j-impl")
        exclude(group = "org.apache.logging.log4j", module = "log4j-slf4j2-impl")
    }
}

// Neo4j 2026.x ships org.neo4j:neo4j-slf4j-provider, which registers an SLF4J
// service provider that can win the ServiceLoader race over Logback. Excluding
// it from every configuration guarantees it never shadows Spring Boot's logging.
configurations.all {
    exclude(group = "org.neo4j", module = "neo4j-slf4j-provider")
}

// Neo4j 2026.x (embedded engine and test harness) requires Netty 4.2.x for
// BoltServer. Spring Boot BOM pins Netty 4.1.x, which Gradle's conflict
// resolution selects by default (lower version wins). Force the core Netty
// transport modules to 4.2.x across all configurations.
//
// Excluded from forcing: netty-tcnative-* (native TLS helper) only exists for
// specific 4.1.x builds; forcing 4.2.x would fail resolution.
val nettyCoreModules =
    setOf(
        "netty-common",
        "netty-buffer",
        "netty-transport",
        "netty-transport-native-epoll",
        "netty-transport-native-kqueue",
        "netty-transport-native-unix-common",
        "netty-transport-classes-epoll",
        "netty-transport-classes-kqueue",
        "netty-handler",
        "netty-handler-proxy",
        "netty-codec",
        "netty-codec-http",
        "netty-codec-http2",
        "netty-codec-socks",
        "netty-resolver",
        "netty-resolver-dns",
    )
configurations.all {
    resolutionStrategy.eachDependency {
        if (requested.group == "io.netty" && requested.name in nettyCoreModules) {
            useVersion(libs.versions.netty.get())
            because("neo4j 2026.x requires Netty 4.2.x; Spring Boot BOM pins 4.1.x")
        }
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
    // Neo4j embedded/harness + cached Spring contexts need more than Gradle's
    // default heap.
    maxHeapSize = "2g"
    jvmArgs("-XX:-OmitStackTraceInFastThrow")
    // JDK 25 restricted native access: Neo4j's embedded engine and the test
    // harness load native helpers reflectively, which the JVM reports as a
    // warning unless native access is enabled for the unnamed module.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // Neo4j 2026.x calls sun.misc.Unsafe::invokeCleaner on JDK 24/25; allow it quietly in test runs.
    jvmArgs("--sun-misc-unsafe-memory-access=allow")
}

springBoot {
    mainClass.set("io.whozoss.durable.DurableServiceApplicationKt")
}

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    archiveFileName.set("durable-service.jar")
}

tasks.named<org.springframework.boot.gradle.tasks.run.BootRun>("bootRun") {
    workingDir = projectDir
}

// The agent-facing HTTP_API contract is hand-written under openapi/ and stays the source of
// truth: package it so the service can serve it to AgentOS (spec.url) from any working directory.
tasks.named<ProcessResources>("processResources") {
    from("openapi") {
        include("durable-agent-http-api.yaml")
        into("openapi")
    }
    // The cockpit (apps/durable-cockpit) is embedded when it has been built.
    from(rootDir.resolve("../../apps/durable-cockpit/dist/browser")) {
        into("static/durable")
    }
}
