plugins {
    id("dev.ma3d.build.jvm-library")
    application
}

application {
    mainClass.set("dev.ma3d.sample.ui.MainKt")
}

dependencies {
    implementation(project(":gameplay"))
    implementation(project(":a11y"))
    implementation(project(":i18n"))
    implementation(project(":rotlang"))
    implementation(project(":rotlang-vm"))
    implementation(project(":platform-android"))
    implementation(project(":rotlang-stdlib"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
