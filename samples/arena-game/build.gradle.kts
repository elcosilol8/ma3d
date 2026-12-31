plugins {
    id("dev.ma3d.build.jvm-library")
    application
}

application {
    mainClass.set("dev.ma3d.sample.arena.MainKt")
}

dependencies {
    implementation(project(":math"))
    implementation(project(":ecs"))
    implementation(project(":gameplay"))
    implementation(project(":physics"))
    implementation(project(":animation"))
    implementation(project(":audio"))
    implementation(project(":net"))
    implementation(project(":bench"))
    implementation(project(":rotlang"))
    implementation(project(":rotlang-vm"))
    implementation(project(":rotlang-stdlib"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
