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
    // The 2D flagship's HUD/menus are Rotlang (puzzle/puzzle.rot), same
    // one-gameplay-path model as Emberfall/Rotfall.
    implementation(project(":rotlang"))
    implementation(project(":rotlang-vm"))
    implementation(project(":rotlang-stdlib"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
