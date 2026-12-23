plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
}

group = "whoz-oss.environments"
version = libs.versions.environments.get()
kotlin { jvmToolchain(libs.versions.java.get().toInt()) }
