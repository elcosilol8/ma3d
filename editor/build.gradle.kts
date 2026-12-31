plugins {
    id("dev.ma3d.build.jvm-library")
}

dependencies {
    api(project(":core"))
    api(project(":math"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
