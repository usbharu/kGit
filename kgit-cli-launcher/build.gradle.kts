plugins {
    kotlin("jvm")
    application
}

kotlin {
    jvmToolchain(17)
}

// `:kgit-cli` publishes its JVM target as kgit-cli-launcher-<version>.jar because
// the target name is appended to the project name. Give the launcher a distinct
// archive name so both jars can coexist in the distribution's lib directory.
base {
    archivesName.set("kgit-cli-launcher")
}

dependencies {
    implementation(project(":kgit-cli"))
}

application {
    applicationName = "kgit-cli"
    mainClass.set("org.kgit.cli.MainKt")
}

distributions {
    main {
        distributionBaseName.set("kgit-cli")
    }
}
