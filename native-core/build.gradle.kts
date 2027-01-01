// Kotlin bindings for the Rust native core (ADR-0044). Sources live in
// native/kotlin-bindings next to the Cargo workspace they bind to.
plugins {
    id("dev.ma3d.build.jvm-library")
}

sourceSets {
    main {
        kotlin.srcDir("../native/kotlin-bindings/src/main/kotlin")
    }
}

dependencies {
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<Test>().configureEach {
    System.getProperty("ma3d.native.lib")?.let { systemProperty("ma3d.native.lib", it) }
}
