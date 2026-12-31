// Ma3d KMP core: deterministic, platform-neutral engine primitives.
//
// Only the JVM target is enabled today: it is the only target verifiable in
// the current toolchain (no Android SDK, no Node, no Kotlin/Native sysroot).
// The common code below is written against the common standard library only,
// so enabling more targets is a build change, not a code change:
//
//   // androidTarget()  // needs the Android Gradle Plugin + SDK (platform-android lane)
//   // wasmJs { browser() } // needs Node/Yarn provisioning in CI
//   // linuxX64() / macosArm64() / mingwX64() // need Kotlin/Native toolchains per CI OS
//
// When a target is enabled, its actuals for Platform.kt must be added in the
// matching source set (androidMain, wasmJsMain, nativeMain, ...).
plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

group = "dev.ma3d"
version = "0.1.0-phase0"

kotlin {
    explicitApi()
    jvmToolchain(21)

    jvm {
        compilations.all {
            compileTaskProvider.configure {
                compilerOptions {
                    allWarningsAsErrors.set(true)
                }
            }
        }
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
