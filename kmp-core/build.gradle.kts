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
    // apply false: puts AGP on the classpath with version metadata so
    // the KMP plugin can infer the AGP version when the Android gate
    // applies it below; the plugin itself is only applied with
    // -Pma3d.kmp.androidTargets=true (CI android job, SDK present).
    alias(libs.plugins.android.library) apply false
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

// Android target gate (wave 6, enabled by the integrator): androidMain
// actuals and androidUnitTest/androidInstrumentedTest are complete.
// AGP is applied ONLY when -Pma3d.kmp.androidTargets=true. It is
// declared in the plugins block with apply false (version metadata
// the KMP plugin needs to infer the AGP version; a legacy buildscript
// classpath breaks that inference) and applied below only with the
// gate on, so no-SDK builds never apply it. The CI android job opts
// in (SDK present) and runs compile + unit + instrumented tests.
// AGP version is pinned in the version catalog (agp = 8.5.2).
val androidTargets: Boolean =
    providers
        .gradleProperty("ma3d.kmp.androidTargets")
        .map { it.toBoolean() }
        .getOrElse(false)

if (androidTargets) {
    val sdkDir: String? =
        providers.environmentVariable("ANDROID_HOME").orNull
            ?: providers.environmentVariable("ANDROID_SDK_ROOT").orNull
    check(sdkDir != null) {
        "ma3d.kmp.androidTargets=true needs ANDROID_HOME (or ANDROID_SDK_ROOT) pointing at an Android SDK"
    }
    // AGP was applied by the settings beforeProject hook (it must
    // precede the KMP plugin); here we only configure its extension.
    check(pluginManager.hasPlugin("com.android.library")) {
        "AGP not applied to kmp-core; settings hook missing"
    }
    // Configure the android extension reflectively: its type is only on
    // the classpath when the gate is on, so the script cannot reference
    // it statically without breaking the offline build.
    val androidExt = extensions.getByName("android")

    fun call(
        target: Any,
        method: String,
        vararg args: Any,
    ) {
        target.javaClass.methods
            .first { it.name == method && it.parameterCount == args.size }
            .invoke(target, *args)
    }

    fun setProp(
        target: Any,
        property: String,
        value: Any,
    ) {
        val setter = "set" + property.replaceFirstChar { it.uppercase() }
        target.javaClass.methods
            .first { it.name == setter && it.parameterCount == 1 }
            .invoke(target, value)
    }
    setProp(androidExt, "namespace", "dev.ma3d.kmp")
    call(androidExt, "compileSdk", 34)
    val defaultConfig =
        androidExt.javaClass.methods
            .first { it.name == "getDefaultConfig" }
            .invoke(androidExt)
    call(defaultConfig, "minSdk", 24)
    val compileOptions =
        androidExt.javaClass.methods
            .first { it.name == "getCompileOptions" }
            .invoke(androidExt)
    setProp(compileOptions, "sourceCompatibility", JavaVersion.VERSION_17)
    setProp(compileOptions, "targetCompatibility", JavaVersion.VERSION_17)
}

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

    if (androidTargets) {
        androidTarget {
            publishLibraryVariants("release")
            compilations.configureEach {
                compileTaskProvider.configure {
                    compilerOptions {
                        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
                    }
                }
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
        if (androidTargets) {
            // AGP unit tests run on the JUnit Platform; kotlin-test on
            // Android maps to JUnit4 annotations, so the vintage
            // engine is what actually discovers and runs them.
            androidUnitTest.dependencies {
                implementation(libs.junit.jupiter)
                runtimeOnly(libs.junit.vintage)
                runtimeOnly(libs.junit.platform.launcher)
            }
            androidInstrumentedTest.dependencies {
                implementation(kotlin("test"))
            }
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

if (androidTargets) {
    // Android unit tests run on JUnit4 (kotlin-test-junit); the JVM
    // convention's JUnit Platform must not leak into AGP test tasks,
    // whose executor crashes without a vintage engine.
    tasks.withType<Test>().configureEach {
        if (name.contains("UnitTest")) {
            useJUnitPlatform()
            maxParallelForks = 1
            forkEvery = 0
        }
    }
}
