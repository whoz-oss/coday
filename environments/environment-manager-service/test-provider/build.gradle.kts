plugins { alias(libs.plugins.kotlin.jvm) }
kotlin { jvmToolchain(libs.versions.java.get().toInt()) }
dependencies {
    compileOnly(libs.environment.sdk)
    compileOnly(libs.pf4j)
}
tasks.jar {
    archiveFileName.set("fixture.jar")
    manifest.attributes(mapOf("Plugin-Id" to "fixture", "Plugin-Version" to libs.versions.environments.get(), "Plugin-Class" to "fixture.FixturePlugin"))
}
