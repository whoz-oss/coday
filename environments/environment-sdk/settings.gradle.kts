rootProject.name = "environment-sdk"
dependencyResolutionManagement {
    repositories { mavenCentral() }
    versionCatalogs { create("libs") { from(files("../../factory/gradle/libs.versions.toml")) } }
}
