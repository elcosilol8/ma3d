plugins {
    id("dev.ma3d.build.jvm-library")
}

dependencies {
    api(project(":rotlang"))
    api(project(":rotlang-vm"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
