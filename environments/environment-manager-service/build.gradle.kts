plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.spring.dependency.management)
}

kotlin { jvmToolchain(libs.versions.java.get().toInt()) }
tasks.bootJar { archiveFileName.set("environment-manager-service.jar") }

dependencies {
    implementation(project(":environment-contract"))
    implementation("whoz-oss.environments:environment-sdk:1.0.0")
    implementation(libs.pf4j) { exclude(group = "org.slf4j", module = "slf4j-reload4j") }
    implementation(libs.spring.boot.starter.web)
    implementation(libs.kotlin.reflect)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.spring.boot.starter.test)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    dependsOn(":test-provider:jar")
    val fixture = project(":test-provider").layout.buildDirectory.file("libs/fixture.jar")
    inputs.file(fixture)
    systemProperty("fixture.dir", fixture.get().asFile.parent)
    useJUnitPlatform { excludeTags("provider") }
}

// Only explicit local contract runs compile external, operator-trusted test sources.
providers.gradleProperty("providerTests").orNull?.let { directory ->
    kotlin.sourceSets.named("test") { kotlin.srcDir(directory) }
    val providerDirectory = file(providers.gradleProperty("providerPlugins").get()).absolutePath
    tasks.register<Test>("providerTest") {
        group = "verification"
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        useJUnitPlatform { includeTags("provider") }
        systemProperty("plugin.dir", providerDirectory)
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("External provider state") { true }
    }
}
