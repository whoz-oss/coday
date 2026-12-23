rootProject.name = "environment-gateway-service"
include(":environment-contract")
project(":environment-contract").projectDir = file("../environment-contract")
dependencyResolutionManagement {
    repositories { mavenCentral() }
    versionCatalogs { create("libs") { from(files("../../factory/gradle/libs.versions.toml")) } }
}
