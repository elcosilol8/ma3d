// Ma3d editor GUI: Compose Multiplatform desktop frontend over :editor.
//
// Dependency notes (see README.md in this module):
// - Compose Multiplatform 1.7.3 is the release line paired with Kotlin
//   2.0.21; the Compose compiler ships as the Kotlin plugin
//   org.jetbrains.kotlin.plugin.compose at the Kotlin version.
// - The explicit *-desktop artifacts are used instead of the multiplatform
//   coordinates (org.jetbrains.compose.ui:ui etc.) so that resolution works
//   from POM metadata alone. That keeps the offline local-Maven workflow
//   (tools/prefetch-deps.py) viable: POM-only resolution cannot follow the
//   Gradle-module-metadata variant redirect from `ui` to `ui-desktop`.
// - Skiko's AWT runtime is the only OS-specific artifact; it is selected
//   from the host OS/architecture so the same build file works on the
//   ubuntu/windows/macos CI runners, each downloading its own native.
// - androidx.* transitive dependencies of Compose resolve from Google
//   Maven, so settings.gradle.kts needs google() next to mavenCentral().
plugins {
    id("dev.ma3d.build.jvm-library")
    application
    alias(libs.plugins.kotlin.compose)
}

application {
    mainClass.set("dev.ma3d.editor.gui.MainKt")
}

val hostOs: String = System.getProperty("os.name").lowercase()
val hostArch: String = System.getProperty("os.arch").lowercase()
val isArm64: Boolean = hostArch.contains("aarch64") || hostArch.contains("arm64")

val skikoRuntime: Provider<MinimalExternalModuleDependency> =
    when {
        hostOs.contains("windows") -> libs.skiko.awt.runtime.windows.x64
        hostOs.contains("mac") && isArm64 -> libs.skiko.awt.runtime.macos.arm64
        hostOs.contains("mac") -> libs.skiko.awt.runtime.macos.x64
        else -> libs.skiko.awt.runtime.linux.x64
    }

dependencies {
    implementation(project(":editor"))
    // Real GPU viewport: the frame source adapter renders through the
    // LWJGL Vulkan/GL offscreen renderer and falls back to the software
    // rasterizer when no device exists (headless CI, captures).
    implementation(project(":gpu-lwjgl"))
    implementation(libs.compose.ui.desktop)
    implementation(libs.compose.foundation.desktop)
    implementation(libs.compose.runtime.desktop)
    runtimeOnly(skikoRuntime)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<Test>().configureEach {
    // The headless render test uses ImageComposeScene; AWT must not try to
    // open a display on CI runners or in the offline VM.
    systemProperty("java.awt.headless", "true")
}

// Headless UI captures for CI: renders the editor with ImageComposeScene
// (no display needed) into build/captures. Equivalent manual invocation:
//   ./gradlew :editor-gui:run --args="--capture-all build/captures"
tasks.register<JavaExec>("captureEditorGui") {
    group = "verification"
    description = "Renders headless PNG captures of the editor GUI into build/captures."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("dev.ma3d.editor.gui.MainKt")
    args(
        "--capture-all",
        layout.buildDirectory
            .dir("captures")
            .get()
            .asFile.absolutePath,
    )
    systemProperty("java.awt.headless", "true")
}
