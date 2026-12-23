rootProject.name = "environment-docker-plugin"
dependencyResolutionManagement { repositories { mavenCentral(); mavenLocal() } }
val sdk = System.getenv("ENVIRONMENT_SDK_PATH")?.let { file(it) } ?: file("../environment-sdk")
if (sdk.isDirectory) includeBuild(sdk)
