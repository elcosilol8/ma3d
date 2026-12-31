plugins {
    id("dev.ma3d.build.jvm-library")
    application
}

application {
    mainClass.set("dev.ma3d.sample.puzzle.MainKt")
}

dependencies {
    implementation(project(":math"))
    implementation(project(":gameplay"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
