rootProject.name = "environment-manager-service"
include(":environment-contract")
project(":environment-contract").projectDir = file("../environment-contract")

includeBuild("../environment-sdk")
include(":test-provider")

dependencyResolutionManagement {
    repositories { mavenCentral() }
    versionCatalogs {
        create("libs") { from(files("../../factory/gradle/libs.versions.toml")) }
    }
}
