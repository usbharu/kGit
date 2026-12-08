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
val mutflowProfile = providers.gradleProperty("mutflow.profile")
    .orElse("full")

kotlin {
    jvmToolchain(17)

    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    jvm()

    js {
        nodejs()
        binaries.executable()
    }

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        nodejs()
        binaries.executable()
    }

    macosArm64()
    linuxX64()
    mingwX64()

    // Apply the default hierarchy before the mutflow plugin adds its own
    // mutated source sets. The plugin's explicit dependsOn edges otherwise
    // make KGP skip the template, which hides nativeMain actuals.
    applyDefaultHierarchyTemplate()

    sourceSets {
        commonMain.dependencies {
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        jvmTest.dependencies {
            implementation(kotlin("test-junit5"))
            if (mutflowEnabled) {
                implementation("io.github.anschnapp.mutflow:mutflow-junit6:1.9.0")
            }
            implementation("org.junit.jupiter:junit-jupiter-api:6.1.3")
            runtimeOnly("org.junit.jupiter:junit-jupiter-engine:6.1.3")
            runtimeOnly("org.junit.platform:junit-platform-launcher:6.1.3")
        }

        // Without the property, the default test compilations use no-op actuals
        // and have no mutflow dependency. With it, they use the real actuals;
        // the plugin keeps normal test tasks inactive (MUTFLOW_INACTIVE).
        val jvmTestSourceSet = getByName("jvmTest")
        val linuxX64TestSourceSet = getByName("linuxX64Test")
        val mingwX64TestSourceSet = getByName("mingwX64Test")
        if (mutflowEnabled) {
            jvmTestSourceSet.kotlin.srcDir("src/mutflowJvmTest/kotlin")
            linuxX64TestSourceSet.kotlin.srcDir("src/mutflowLinuxX64Test/kotlin")
            mingwX64TestSourceSet.kotlin.srcDir("src/mutflowMingwX64Test/kotlin")
        } else {
            jvmTestSourceSet.kotlin.srcDir("src/jvmNoMutationTest/kotlin")
            linuxX64TestSourceSet.kotlin.srcDir("src/linuxX64NoMutationTest/kotlin")
            mingwX64TestSourceSet.kotlin.srcDir("src/mingwX64NoMutationTest/kotlin")
        }
    }
}

if (mutflowEnabled) {
    apply(plugin = "io.github.anschnapp.mutflow")
    extensions.configure<MutflowExtension> {
        commonDependencies = false
        targets = when (val profile = mutflowProfile.get()) {
            // mutflow 1.9.0 currently crashes the Kotlin/Native backend on
            // mixed Char/Long/Int mutations in util/objects/diff. Keep the
            // native profile to the packages that link and run today.
            "native" -> listOf(
                "org.kgit.core.index.**",
                "org.kgit.core.revwalk.**",
            )
            "full" -> listOf(
                "org.kgit.core.util.**",
                "org.kgit.core.objects.**",
                "org.kgit.core.index.**",
                "org.kgit.core.diff.**",
                "org.kgit.core.revwalk.**",
            )
            else -> error("unknown mutflow.profile: $profile (expected full or native)")
        }
        verificationMode = mutflowVerificationMode.get()
        maxMutationRuns = mutflowMaxRuns.get()
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
