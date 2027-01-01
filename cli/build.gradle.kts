plugins {
    id("dev.ma3d.build.jvm-library")
    application
}

// Ma3d Toolchain: the packageable CLI Ma3d Studio drives (ADR-0009).
// `installDist` / `distZip` / `distTar` produce a `ma3d` launcher with
// every runtime dependency in lib/, ready to ship next to Studio.
application {
    mainClass.set("dev.ma3d.cli.MainKt")
    applicationName = "ma3d"
}

distributions {
    main {
        distributionBaseName.set("ma3d-toolchain")
        contents {
            from("README.md")
        }
    }
}

tasks.jar {
    manifest {
        attributes(
            "Main-Class" to "dev.ma3d.cli.MainKt",
            "Implementation-Title" to "Ma3d Toolchain",
            "Implementation-Version" to project.version,
            "Implementation-Vendor" to "Ma3d Studio",
        )
    }
}

dependencies {
    implementation(project(":assets"))
    implementation(project(":content"))
    implementation(project(":rotlang"))
    implementation(project(":rotlang-vm"))
    implementation(project(":rotlang-stdlib"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
