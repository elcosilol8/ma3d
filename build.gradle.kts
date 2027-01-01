// Root project: module conventions live in build-logic.
// This file intentionally declares no production code.
// Kotlin plugins are declared apply-false here so every subproject shares
// one classloader for the Kotlin Gradle plugin; without this, creating
// native (linuxX64) tasks in kmp-core fails with a build-service
// classloader conflict against sibling JVM modules (wave 4 lane B).
plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    // AGP on the shared classpath so settings can apply it to kmp-core
    // before its build script (and the KMP plugin) evaluates.
    alias(libs.plugins.android.library) apply false
}
tasks.register("verifyAll") {
    group = "verification"
    description = "Runs style check, compilation and tests for every module."
    dependsOn(":styleCheck")
    subprojects.forEach { dependsOn("${it.path}:check") }
}

tasks.register<Exec>("styleCheck") {
    group = "verification"
    description = "Runs the Phase 0 minimal style checker (see docs/adr/0002-style-check.md)."
    workingDir = rootDir
    commandLine("python3", "tools/style-check.py")
}
