// Ma3d KMP core: deterministic, platform-neutral engine primitives.
//
// Targets:
//   jvm        always enabled; the offline-verifiable target (local-maven).
//   js         \
//   wasmJs      > enabled when CI proves them (see below); common code only,
//   linuxX64   /  actuals live in jsMain / wasmJsMain / nativeMain.
//   android    prepared but not enabled: it needs the Android Gradle Plugin
//              plus an SDK, neither of which is in the version catalog yet
//              (only kotlin-android is pinned). Integrator: add AGP to the
//              catalog, apply it here, then `androidTarget {}` plus an
//              androidMain actual set mirroring jvmMain (System.nanoTime,
//              ByteOrder.nativeOrder) is all that is missing.
//
// Extra targets are gated because their toolchains are not in the offline
// local-maven seed: kotlin-stdlib-js / kotlin-stdlib-wasm-js artifacts and
// the Kotlin/Native (konan) distribution are downloaded on first use. The
// gate is enabled explicitly by the CI kmp-targets job (network and caches are
// provisioned) and can be forced locally with
//   -Pma3d.kmp.extraTargets=true
// or forced off in CI with -Pma3d.kmp.extraTargets=false. With the gate off
// the offline build is byte-for-byte the previous JVM-only build.
//
// linuxX64 has a second gate (-Pma3d.kmp.nativeTargets=true) because of a
// Gradle/Kotlin classloader conflict verified in wave 4: with the KMP
// plugin applied only in this module, creating compileKotlinLinuxX64 fails
// ("shared build service ... plugin being applied to two sibling projects")
// since sibling modules load the Kotlin plugin through build-logic. The
// one-line integrator fix in the ROOT build.gradle.kts is:
//
//   plugins {
//       alias(libs.plugins.kotlin.multiplatform) apply false
//       alias(libs.plugins.kotlin.jvm) apply false
//   }
//
// (verified locally: with that block, configuration succeeds). Until it
// lands, native stays opt-in so CI=true cannot break the whole build;
// js/wasmJs are unaffected and already compile (main + test) with the gate.
//
// CI jobs the integrator should add (wave 4, lane B request):
//   ./gradlew :kmp-core:jvmTest :kmp-core:jsNodeTest :kmp-core:wasmJsNodeTest
//   ./gradlew -Pma3d.kmp.nativeTargets=true :kmp-core:linuxX64Test
//             (Linux runner; konan cache; after the root fix above)
//   ./gradlew :kmp-core:compileKotlinJs :kmp-core:compileKotlinWasmJs
//             (fast compile-only gate)
plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

group = "dev.ma3d"
version = "0.1.0-phase0"

val extraTargets: Boolean =
    providers
        .gradleProperty("ma3d.kmp.extraTargets")
        .map { it.toBoolean() }
        .orElse(false) // CI opts in explicitly in the kmp-targets job only; assemble-all must stay JVM-only
        .getOrElse(false)

val nativeTargets: Boolean =
    providers
        .gradleProperty("ma3d.kmp.nativeTargets")
        .map { it.toBoolean() }
        .getOrElse(false)

kotlin {
    explicitApi()
    jvmToolchain(21)

    jvm {
        testRuns.configureEach {
            executionTask.configure {
                useJUnitPlatform()
                testLogging {
                    events("failed", "skipped")
                    showStandardStreams = false
                }
                maxHeapSize = "768m"
                systemProperty("java.net.preferIPv4Stack", "true")
            }
        }
    }

    if (extraTargets) {
        // Library targets only: no binaries/executables are declared, so
        // assemble produces klibs/jars and never runs webpack. nodejs()
        // exists so CI can execute the common test suite headlessly.
        js {
            nodejs()
        }
        wasmJs {
            nodejs()
        }
        if (nativeTargets) {
            linuxX64()
        }
    }

    targets.configureEach {
        compilations.configureEach {
            compileTaskProvider.configure {
                compilerOptions {
                    allWarningsAsErrors.set(true)
                }
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            // Common standard library only (added by the KMP plugin).
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        jvmTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.junit.jupiter)
            runtimeOnly(libs.junit.platform.launcher)
        }
    }
}

if (extraTargets) {
    // Use the system Node instead of downloading one. With
    // repositoriesMode=PREFER_SETTINGS in settings.gradle.kts, the
    // nodejs.org distributions repository the Kotlin/JS plugin adds at
    // project level is ignored, so kotlinNodeJsSetup fails resolving
    // org.nodejs:node:22.0.0 in CI. download=false makes the setup task
    // use `node` from PATH (preinstalled on CI runners and locally).
    // The extension lives on the root project and is created when the
    // js/wasmJs nodejs() targets above are declared; with extraTargets
    // off nothing here runs and the offline JVM build is unchanged.
    val nodeJsRoot =
        rootProject.extensions.findByType(
            org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsRootExtension::class.java,
        )
    check(nodeJsRoot != null) {
        "kotlinNodeJs root extension missing after declaring js/wasmJs nodejs() targets"
    }
    nodeJsRoot.download = false
    // Same for Yarn: kotlinYarnSetup otherwise resolves
    // com.yarnpkg:yarn against the ignored project repository.
    val yarnRoot =
        rootProject.extensions.findByType(
            org.jetbrains.kotlin.gradle.targets.js.yarn.YarnRootExtension::class.java,
        )
    check(yarnRoot != null) {
        "kotlinYarn root extension missing after declaring js/wasmJs nodejs() targets"
    }
    yarnRoot.download = false
}
