plugins {
    id("dev.ma3d.build.jvm-library")
    application
}

application {
    mainClass.set("dev.ma3d.sample.slice.MainKt")
}

dependencies {
    implementation(project(":math"))
    implementation(project(":core"))
    implementation(project(":editor"))
    implementation(project(":physics"))
    implementation(project(":render-pbr"))
    implementation(project(":rotlang"))
    implementation(project(":rotlang-vm"))
    implementation(project(":gameplay"))
    implementation(project(":audio"))
    implementation(project(":bench"))
    implementation(project(":rotlang-stdlib"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
