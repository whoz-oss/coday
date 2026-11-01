rootProject.name = "durable"

// Composite root for coday-durable, mirroring factory/: each module keeps its own
// settings.gradle.kts for independent builds; `./gradlew :durable-service:<task>`
// works from the durable/ directory.
includeBuild("durable-service")
