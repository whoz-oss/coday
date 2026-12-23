rootProject.name = "environment-gateway-service"

includeBuild("../environment-contract")

dependencyResolutionManagement {
    repositories { mavenCentral() }
    versionCatalogs { create("libs") { from(files("../gradle/libs.versions.toml")) } }
}
