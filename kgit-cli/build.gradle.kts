import io.github.anschnapp.mutflow.gradle.MutflowExtension
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

plugins {
    kotlin("multiplatform")
    id("io.github.anschnapp.mutflow") version "1.9.0" apply false
}

val mutflowEnabled = providers.gradleProperty("mutflow.enabled")
    .map { it.toBoolean() }
    .getOrElse(false)
val mutflowMaxRuns = providers.gradleProperty("mutflow.maxMutationRuns")
    .map { it.toInt() }
    .orElse(50)
val mutflowVerificationMode = providers.gradleProperty("mutflow.verificationMode")
    .orElse("LENIENT")
val mutflowFailOnSurvivors = providers.gradleProperty("mutflow.failOnSurvivors")
    .map { it.toBoolean() }
    .orElse(false)

kotlin {
    jvmToolchain(17)

    jvm()

    js(IR) {
        nodejs()
        useCommonJs()
        binaries.executable()
    }

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        nodejs()
        binaries.executable()
    }

    macosArm64 {
        binaries.executable {
            entryPoint = "org.kgit.cli.main"
            baseName = "kgit-cli"
        }
    }
    linuxX64 {
        binaries.executable {
            entryPoint = "org.kgit.cli.main"
            baseName = "kgit-cli"
        }
    }
    mingwX64 {
        binaries.executable {
            entryPoint = "org.kgit.cli.main"
            baseName = "kgit-cli"
        }
    }

    sourceSets {
        val commonMain by getting {
            dependencies {
                implementation(project(":kgit-core"))
            }
        }
        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
            }
        }

        // JS and Native share the Okio-backed FileStore and the lexical host
        // path helpers. JVM deliberately keeps NioFileStore and java.nio paths
        // so its existing behavior and tests do not change.
        val okioMain by creating {
            dependsOn(commonMain)
            dependencies {
                implementation("com.squareup.okio:okio:3.18.2")
            }
        }
        val okioTest by creating {
            dependsOn(commonTest)
            dependencies {
                implementation(kotlin("test"))
            }
        }

        val jsMain by getting {
            dependsOn(okioMain)
            dependencies {
                implementation("com.squareup.okio:okio-nodefilesystem:3.18.2")
            }
        }
        val jsTest by getting {
            dependsOn(okioTest)
            dependencies {
                implementation(kotlin("test"))
            }
        }

        // The Wasm host has its own Node `fs` bindings instead of Okio, so it
        // only shares commonTest helpers (path rules, smoke-flow recording).
        val wasmJsTest by getting {
            dependsOn(commonTest)
            dependencies {
                implementation(kotlin("test"))
            }
        }

        // This project uses jvm + js + wasmJs + native, so the default
        // hierarchy does not materialize a shared nativeMain automatically.
        val nativeMain by creating {
            dependsOn(okioMain)
        }
        val nativeTest by creating {
            dependsOn(okioTest)
            dependencies {
                implementation(kotlin("test"))
            }
        }
        // Leaf native source sets compile the POSIX/interop actuals directly.
        // They must not live in nativeMain: that source set is also compiled as
        // commonized metadata, where platform.posix is unavailable.
        val posixNativeSources = "src/posixNativeMain/kotlin"
        val macosArm64Main by getting {
            dependsOn(nativeMain)
            kotlin.srcDir(posixNativeSources)
        }
        val linuxX64Main by getting {
            dependsOn(nativeMain)
            kotlin.srcDir(posixNativeSources)
        }
        val mingwX64Main by getting {
            dependsOn(nativeMain)
            kotlin.srcDir(posixNativeSources)
        }
        val macosArm64Test by getting {
            dependsOn(nativeTest)
            dependencies {
                implementation(kotlin("test"))
            }
        }
        val linuxX64Test by getting { dependsOn(nativeTest) }
        val mingwX64Test by getting { dependsOn(nativeTest) }

        jvmTest.dependencies {
            implementation(kotlin("test-junit5"))
            if (mutflowEnabled) {
                implementation("io.github.anschnapp.mutflow:mutflow-junit6:1.9.0")
            }
            implementation("org.junit.jupiter:junit-jupiter-api:6.1.3")
            runtimeOnly("org.junit.jupiter:junit-jupiter-engine:6.1.3")
            runtimeOnly("org.junit.platform:junit-platform-launcher:6.1.3")
        }

        val jvmTestSourceSet = getByName("jvmTest")
        if (mutflowEnabled) {
            jvmTestSourceSet.kotlin.srcDir("src/mutflowJvmTest/kotlin")
        } else {
            jvmTestSourceSet.kotlin.srcDir("src/jvmNoMutationTest/kotlin")
        }
    }
}

if (mutflowEnabled) {
    apply(plugin = "io.github.anschnapp.mutflow")
    extensions.configure<MutflowExtension> {
        commonDependencies = false
        targets = listOf("org.kgit.cli.**")
        verificationMode = mutflowVerificationMode.get()
        failOnSurvivors = mutflowFailOnSurvivors.get()
        maxMutationRuns = mutflowMaxRuns.get()
    }

    // assertTimeoutPreemptively runs these tests on another thread, where the
    // thread-local mutflow session is not visible. Keep them in the normal
    // JVM suite, but exclude them from mutation execution.
    tasks.named<Test>("mutflowJvmTest") {
        filter {
            excludeTestsMatching("org.kgit.cli.CliNonRegularFileInteropTest")
        }
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}

// wasmJsTest exercises the real Node `fs` host and the shared platform smoke
// flow, so the Wasm test binary now always has discoverable tests.

// The CLI exits with a usage error when it receives no command, which would
// make Gradle's default run task fail. Run `--version` instead; arbitrary
// arguments are passed by invoking the generated .mjs directly.
tasks.named<org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsExec>(
    "wasmJsNodeDevelopmentRun"
) {
    args("--version")
}
