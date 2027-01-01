plugins {
    `kotlin-dsl`
}

// The dev.ma3d Gradle plugin for game projects (Ma3dPlugin): tasks
// build/cook/run/check/export driving the Ma3d Toolchain, configured
// by the `ma3d { ... }` extension seeded from ma3d.rot. It is NOT
// published to the Gradle Plugin Portal or Maven yet (no domain /
// namespace claim yet, Emanuel's decision): consumers use it through
// a composite build (includeBuild) or a local jar, and the version
// catalog entry is prepared for the day publishing opens.
gradlePlugin {
    plugins {
        create("ma3d") {
            id = "dev.ma3d"
            implementationClass = "dev.ma3d.gradle.Ma3dPlugin"
            displayName = "Ma3d"
            description =
                "Build Ma3d games from Gradle: check/cook/build/run/export " +
                "through the Ma3d Toolchain, configured by ma3d.rot."
        }
    }
}

dependencies {
    implementation(libs.kotlin.gradle.plugin)
    testImplementation(gradleTestKit())
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events("failed", "skipped")
        showStandardStreams = false
    }
    maxHeapSize = "768m"
    systemProperty("java.net.preferIPv4Stack", "true")
}
