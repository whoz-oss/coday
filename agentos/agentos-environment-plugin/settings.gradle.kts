rootProject.name = "agentos-environment-plugin"
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")
dependencyResolutionManagement {
    versionCatalogs { create("libs") { from(files("../gradle/libs.versions.toml")) } }
    repositories { mavenCentral(); mavenLocal() }
}
includeBuild("../agentos-sdk")
