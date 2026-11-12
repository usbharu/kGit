rootProject.name = "kgit"

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

include(":kgit-core")
include(":kgit-cli")
include(":kgit-cli-launcher")
