plugins {
    id("dev.ma3d.build.jvm-library")
}

dependencies {
    api(project(":math"))
    api(project(":core"))
    api(project(":render"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
