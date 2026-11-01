rootProject.name = "durable-service"

// The coday-durable version catalog lives at durable/gradle/libs.versions.toml.
dependencyResolutionManagement {
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
    repositories {
        mavenCentral()
        mavenLocal()
    }
}
