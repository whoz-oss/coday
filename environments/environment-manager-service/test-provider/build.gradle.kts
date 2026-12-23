plugins { alias(libs.plugins.kotlin.jvm) }
kotlin { jvmToolchain(libs.versions.java.get().toInt()) }
dependencies {
    compileOnly("whoz-oss.environments:environment-sdk:1.0.0")
    compileOnly(libs.pf4j)
}
tasks.jar {
    archiveFileName.set("fixture.jar")
    manifest.attributes(mapOf("Plugin-Id" to "fixture", "Plugin-Version" to "1.0.0", "Plugin-Class" to "fixture.FixturePlugin"))
}
