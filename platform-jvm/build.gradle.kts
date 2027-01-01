plugins {
    id("dev.ma3d.build.jvm-library")
}

dependencies {
    api(project(":math"))
    api(project(":kmp-core"))
    api(project(":render-pbr"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
