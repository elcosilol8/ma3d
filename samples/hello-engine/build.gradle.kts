plugins {
    id("dev.ma3d.build.jvm-library")
    application
}

application {
    mainClass.set("dev.ma3d.sample.MainKt")
}

dependencies {
    implementation(project(":math"))
    implementation(project(":ecs"))
    implementation(project(":core"))
    implementation(project(":render"))
    implementation(project(":testkit"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
