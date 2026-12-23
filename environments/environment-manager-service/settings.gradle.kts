rootProject.name = "environment-manager-service"

includeBuild("../environment-contract")
includeBuild("../environment-sdk")
include(":test-provider")

dependencyResolutionManagement {
    repositories { mavenCentral() }
    versionCatalogs { create("libs") { from(files("../gradle/libs.versions.toml")) } }
}
