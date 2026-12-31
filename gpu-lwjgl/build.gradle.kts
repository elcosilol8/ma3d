import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.testing.Test

// Native GPU backend (LWJGL 3.3.6): GLFW window + OpenGL 3.3 core renderer
// and a Vulkan instance/device layer. This is the first module with a
// production dependency beyond the Kotlin standard library; the version
// catalog entries it needs (lwjgl version + lwjgl-core/glfw/opengl/vulkan
// libraries) are listed in the wave-3 lane-A report for the integrator.
//
// Natives ship as classifier jars and are selected per OS/arch at build
// time. lwjgl-vulkan only publishes macOS natives (MoltenVK); on Linux and
// Windows the Vulkan loader is a system library, so no classifier is added
// there. Everything degrades gracefully when no display/GPU is present:
// the probe reports the fallback instead of crashing (headless CI safe).
plugins {
    id("dev.ma3d.build.jvm-library")
}

val osName: String = System.getProperty("os.name").lowercase()
val osArch: String = System.getProperty("os.arch").lowercase()
val isMac: Boolean = osName.contains("mac") || osName.contains("darwin")
val isWindows: Boolean = osName.contains("windows")
val isArm64: Boolean = osArch.contains("aarch64") || osArch.contains("arm64")

val lwjglNatives: String =
    when {
        isMac && isArm64 -> "natives-macos-arm64"
        isMac -> "natives-macos"
        isWindows -> "natives-windows"
        else -> "natives-linux"
    }

dependencies {
    api(project(":math"))
    api(project(":core"))
    api(project(":render"))
    api(project(":render-pbr"))

    implementation(libs.lwjgl.core)
    implementation(libs.lwjgl.glfw)
    implementation(libs.lwjgl.opengl)
    implementation(libs.lwjgl.vulkan)

    runtimeOnly(libs.lwjgl.core) { artifact { classifier = lwjglNatives } }
    runtimeOnly(libs.lwjgl.glfw) { artifact { classifier = lwjglNatives } }
    runtimeOnly(libs.lwjgl.opengl) { artifact { classifier = lwjglNatives } }
    if (isMac) {
        // MoltenVK: the only platform where LWJGL bundles Vulkan natives.
        runtimeOnly(libs.lwjgl.vulkan) { artifact { classifier = lwjglNatives } }
    }

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<Test>().configureEach {
    // Native Vulkan tests print device + operation/VkResult diagnostics
    // to stderr; without streams the CI log keeps only the exception
    // class and test line, which made wave-4 GPU failures undiagnosable.
    testLogging {
        showStandardStreams = true
    }
    if (isMac) {
        // GLFW/Cocoa requires the main thread on macOS.
        jvmArgs("-XstartOnFirstThread")
    }
    // LWJGL must never abort the test JVM on a missing display; the probe
    // turns every native failure into a declared fallback instead.
    systemProperty("org.lwjgl.util.Debug", "false")
}

// Renders the built-in PBR demo scene offscreen and writes a PNG.
// Usage: ./gradlew :gpu-lwjgl:captureOffscreen --args="captures/gpu-lwjgl.png"
// Under a headless Linux CI runner wrap it with xvfb-run. When no GL context
// can be created the task still succeeds and writes a .txt fallback report
// next to the requested PNG, so CI can tell "no GPU" apart from "broken".
tasks.register<JavaExec>("captureOffscreen") {
    group = "verification"
    description = "Render the demo PBR scene offscreen (GL FBO) and write a PNG capture."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("dev.ma3d.gpulwjgl.BackendFactoryKt")
    if (isMac) {
        jvmArgs("-XstartOnFirstThread")
    }
}

// Renders the demo PBR scene through Vulkan offscreen (lavapipe in CI) and
// writes a PNG + report; --present N additionally presents N swapchain
// frames (needs a display, e.g. xvfb-run). Without a Vulkan device the
// task still succeeds and writes a .fallback.txt next to the PNG.
// Usage: ./gradlew :gpu-lwjgl:captureVulkan --args="captures/vulkan.png 960 720 --present 30"
tasks.register<JavaExec>("captureVulkan") {
    group = "verification"
    description = "Render the demo PBR scene with Vulkan offscreen and write a PNG capture."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("dev.ma3d.gpulwjgl.VulkanCaptureMainKt")
    if (isMac) {
        jvmArgs("-XstartOnFirstThread")
    }
}
