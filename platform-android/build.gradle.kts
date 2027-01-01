plugins {
    id("dev.ma3d.build.jvm-library")
}

dependencies {
    // Action-based input model shared with desktop (kmp-core common code).
    api(project(":kmp-core"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
