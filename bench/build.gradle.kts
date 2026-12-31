plugins {
    id("dev.ma3d.build.jvm-library")
    application
}

application {
    mainClass.set("dev.ma3d.bench.BenchMainKt")
}

dependencies {
    api(project(":math"))
    api(project(":ecs"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
