rootProject.name = "environments"

// Composite for IDE import and development. Providers are not service dependencies.
includeBuild("environment-contract")
includeBuild("environment-sdk")
includeBuild("environment-manager-service")
includeBuild("environment-gateway-service")
includeBuild("environment-docker-plugin")
