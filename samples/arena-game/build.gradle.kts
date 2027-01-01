plugins {
    id("dev.ma3d.build.jvm-library")
    application
}

application {
    mainClass.set("dev.ma3d.sample.arena.MainKt")
}

dependencies {
    implementation(project(":math"))
    implementation(project(":gameplay"))
    implementation(project(":rotlang"))
    implementation(project(":rotlang-vm"))
    implementation(project(":rotlang-stdlib"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
