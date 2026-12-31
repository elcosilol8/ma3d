package dev.ma3d.gpulwjgl

/**
 * Host platform facts the native backend needs before it touches any driver:
 * which LWJGL natives classifier applies, whether a display server is even
 * plausible, and which windowing system GLFW will talk to.
 *
 * Everything here is pure and injectable: [detect] reads system properties
 * and environment variables, but every decision is also available as a pure
 * function of explicit inputs so tests can simulate Windows/macOS/headless
 * Linux on any CI runner.
 */
public enum class HostOs {
    LINUX,
    WINDOWS,
    MACOS,
    UNKNOWN,
}

public enum class HostArch {
    X64,
    ARM64,
    X86,
    UNKNOWN,
}

public enum class WindowingSystem {
    X11,
    WAYLAND,
    WIN32,
    COCOA,
    NONE,
    UNKNOWN,
}

/** Immutable snapshot of the host as seen by the backend. */
public data class NativePlatform(
    public val os: HostOs,
    public val arch: HostArch,
    public val osName: String,
    public val osVersion: String,
    public val archName: String,
    public val windowing: WindowingSystem,
    public val displayEnv: String?,
    public val waylandDisplayEnv: String?,
    public val sessionTypeEnv: String?,
) {
    /** LWJGL natives classifier for this host, matching build.gradle.kts. */
    public val nativesClassifier: String
        get() =
            when (os) {
                HostOs.MACOS -> if (arch == HostArch.ARM64) "natives-macos-arm64" else "natives-macos"
                HostOs.WINDOWS -> "natives-windows"
                HostOs.LINUX, HostOs.UNKNOWN -> "natives-linux"
            }

    /**
     * True when a window/context attempt is worth making. On Linux that
     * means an X11 DISPLAY or a Wayland socket is advertised; Windows and
     * macOS always have a window server in an interactive session (CI
     * runners included), so the attempt itself decides.
     */
    public val displayPlausible: Boolean
        get() =
            when (os) {
                HostOs.LINUX -> !displayEnv.isNullOrBlank() || !waylandDisplayEnv.isNullOrBlank()
                HostOs.WINDOWS, HostOs.MACOS -> true
                HostOs.UNKNOWN -> !displayEnv.isNullOrBlank()
            }

    /** GLFW on macOS must run on the process main thread (Cocoa rule). */
    public val requiresMainThread: Boolean
        get() = os == HostOs.MACOS

    /** Vulkan natives are bundled by LWJGL only on macOS (MoltenVK). */
    public val vulkanNativesBundled: Boolean
        get() = os == HostOs.MACOS

    public fun describe(): String =
        "$osName $osVersion ($archName), windowing=$windowing, natives=$nativesClassifier, " +
            "displayPlausible=$displayPlausible"

    public companion object {
        public fun detect(
            properties: Map<String, String> = System.getProperties().stringPropertyNames().associateWith { System.getProperty(it) },
            environment: Map<String, String> = System.getenv(),
        ): NativePlatform {
            val osName = properties["os.name"].orEmpty()
            val archName = properties["os.arch"].orEmpty()
            val os = osFromName(osName)
            val display = environment["DISPLAY"]?.takeIf { it.isNotBlank() }
            val wayland = environment["WAYLAND_DISPLAY"]?.takeIf { it.isNotBlank() }
            val session = environment["XDG_SESSION_TYPE"]?.takeIf { it.isNotBlank() }
            return NativePlatform(
                os = os,
                arch = archFromName(archName),
                osName = osName,
                osVersion = properties["os.version"].orEmpty(),
                archName = archName,
                windowing = windowingFor(os, display, wayland, session),
                displayEnv = display,
                waylandDisplayEnv = wayland,
                sessionTypeEnv = session,
            )
        }

        public fun osFromName(osName: String): HostOs {
            val name = osName.lowercase()
            return when {
                name.contains("windows") -> HostOs.WINDOWS
                name.contains("mac") || name.contains("darwin") -> HostOs.MACOS
                name.contains("linux") || name.contains("nix") || name.contains("nux") -> HostOs.LINUX
                else -> HostOs.UNKNOWN
            }
        }

        public fun archFromName(archName: String): HostArch {
            val arch = archName.lowercase()
            return when {
                arch == "amd64" || arch == "x86_64" || arch == "x64" -> HostArch.X64
                arch == "aarch64" || arch == "arm64" -> HostArch.ARM64
                arch == "x86" || arch == "i386" || arch == "i686" -> HostArch.X86
                else -> HostArch.UNKNOWN
            }
        }

        public fun windowingFor(
            os: HostOs,
            display: String?,
            waylandDisplay: String?,
            sessionType: String?,
        ): WindowingSystem =
            when (os) {
                HostOs.WINDOWS -> WindowingSystem.WIN32
                HostOs.MACOS -> WindowingSystem.COCOA
                HostOs.LINUX, HostOs.UNKNOWN ->
                    when {
                        !waylandDisplay.isNullOrBlank() -> WindowingSystem.WAYLAND
                        sessionType.equals("wayland", ignoreCase = true) -> WindowingSystem.WAYLAND
                        !display.isNullOrBlank() -> WindowingSystem.X11
                        sessionType.equals("x11", ignoreCase = true) -> WindowingSystem.X11
                        sessionType.equals("tty", ignoreCase = true) -> WindowingSystem.NONE
                        else -> WindowingSystem.NONE
                    }
            }
    }
}

/** LWJGL version this module is built and prefetched against. */
public object LwjglInfo {
    public const val VERSION: String = "3.3.6"

    public val modules: List<String> = listOf("lwjgl", "lwjgl-glfw", "lwjgl-opengl", "lwjgl-vulkan")

    public val nativesClassifiers: List<String> =
        listOf("natives-linux", "natives-windows", "natives-macos", "natives-macos-arm64")

    /** Maven coordinates (without classifier) for every LWJGL artifact used. */
    public fun coordinates(): List<String> = modules.map { "org.lwjgl:$it:$VERSION" }

    /** Classifier jars that actually exist on Maven Central for [module]. */
    public fun publishedClassifiers(module: String): List<String> =
        if (module == "lwjgl-vulkan") {
            // Linux/Windows use the system Vulkan loader; only MoltenVK ships.
            listOf("natives-macos", "natives-macos-arm64")
        } else {
            nativesClassifiers
        }
}
