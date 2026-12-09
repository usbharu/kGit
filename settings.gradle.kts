rootProject.name = "kgit"

pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

include(":kgit-core")
include(":kgit-cli")
include(":kgit-cli-launcher")
