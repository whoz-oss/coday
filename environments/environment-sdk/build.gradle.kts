plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
    `maven-publish`
}
group = "whoz-oss.environments"
version = "1.0.0"
kotlin { jvmToolchain(libs.versions.java.get().toInt()) }
java { withSourcesJar() }
dependencies { compileOnlyApi(libs.pf4j) }
publishing {
    publications { create<MavenPublication>("sdk") { from(components["java"]) } }
}
