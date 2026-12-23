rootProject.name = "agentos-git"

// Enable version catalog
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

// Configure dependency resolution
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

// Include the SDK as composite build: safe logging helpers (io.whozoss.agentos.sdk.logging)
includeBuild("../agentos-sdk")
