package dev.ma3d.gpulwjgl

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

public class PlatformProbeTest {
    @Test
    public fun osAndArchDetection() {
        assertEquals(HostOs.LINUX, NativePlatform.osFromName("Linux"))
        assertEquals(HostOs.WINDOWS, NativePlatform.osFromName("Windows 11"))
        assertEquals(HostOs.MACOS, NativePlatform.osFromName("Mac OS X"))
        assertEquals(HostOs.MACOS, NativePlatform.osFromName("Darwin"))
        assertEquals(HostOs.UNKNOWN, NativePlatform.osFromName("Plan9"))
        assertEquals(HostArch.X64, NativePlatform.archFromName("amd64"))
        assertEquals(HostArch.X64, NativePlatform.archFromName("x86_64"))
        assertEquals(HostArch.ARM64, NativePlatform.archFromName("aarch64"))
        assertEquals(HostArch.ARM64, NativePlatform.archFromName("arm64"))
        assertEquals(HostArch.X86, NativePlatform.archFromName("i686"))
    }

    @Test
    public fun nativesClassifierPerPlatform() {
        fun platform(
            os: HostOs,
            arch: HostArch,
        ): NativePlatform = NativePlatform(os, arch, "test", "1", "test", WindowingSystem.NONE, null, null, null)

        assertEquals("natives-linux", platform(HostOs.LINUX, HostArch.X64).nativesClassifier)
        assertEquals("natives-windows", platform(HostOs.WINDOWS, HostArch.X64).nativesClassifier)
        assertEquals("natives-macos", platform(HostOs.MACOS, HostArch.X64).nativesClassifier)
        assertEquals("natives-macos-arm64", platform(HostOs.MACOS, HostArch.ARM64).nativesClassifier)
        assertTrue(platform(HostOs.MACOS, HostArch.ARM64).requiresMainThread)
        assertTrue(platform(HostOs.MACOS, HostArch.X64).vulkanNativesBundled)
        assertFalse(platform(HostOs.LINUX, HostArch.X64).vulkanNativesBundled)
    }

    @Test
    public fun windowingDetection() {
        assertEquals(
            WindowingSystem.X11,
            NativePlatform.windowingFor(HostOs.LINUX, ":0", null, null),
        )
        assertEquals(
            WindowingSystem.WAYLAND,
            NativePlatform.windowingFor(HostOs.LINUX, ":0", "wayland-1", null),
        )
        assertEquals(
            WindowingSystem.NONE,
            NativePlatform.windowingFor(HostOs.LINUX, null, null, "tty"),
        )
        assertEquals(
            WindowingSystem.WIN32,
            NativePlatform.windowingFor(HostOs.WINDOWS, null, null, null),
        )
        assertEquals(
            WindowingSystem.COCOA,
            NativePlatform.windowingFor(HostOs.MACOS, null, null, null),
        )
    }

    @Test
    public fun displayPlausibility() {
        val headlessLinux =
            NativePlatform.detect(
                properties = mapOf("os.name" to "Linux", "os.arch" to "amd64", "os.version" to "6"),
                environment = emptyMap(),
            )
        assertFalse(headlessLinux.displayPlausible)
        val x11Linux =
            NativePlatform.detect(
                properties = mapOf("os.name" to "Linux", "os.arch" to "amd64"),
                environment = mapOf("DISPLAY" to ":99"),
            )
        assertTrue(x11Linux.displayPlausible)
        val windows =
            NativePlatform.detect(
                properties = mapOf("os.name" to "Windows 11", "os.arch" to "amd64"),
                environment = emptyMap(),
            )
        assertTrue(windows.displayPlausible)
    }

    @Test
    public fun lwjglCoordinatesAndClassifiers() {
        assertEquals("3.3.6", LwjglInfo.VERSION)
        assertTrue(LwjglInfo.coordinates().contains("org.lwjgl:lwjgl-glfw:3.3.6"))
        assertEquals(4, LwjglInfo.publishedClassifiers("lwjgl-opengl").size)
        // Vulkan natives exist only for macOS (MoltenVK) on Maven Central.
        assertEquals(
            listOf("natives-macos", "natives-macos-arm64"),
            LwjglInfo.publishedClassifiers("lwjgl-vulkan"),
        )
    }

    private fun glCaps(version: GlVersion): GlCapabilities =
        GlCapabilities(
            version = version,
            versionString = "$version test",
            vendor = "test",
            renderer = "test",
            glslVersion = "3.30",
            coreProfile = true,
            maxTextureSize = 8192,
            maxColorAttachments = 8,
            maxVertexAttribs = 16,
            maxTextureUnits = 16,
            maxUniformBlockSize = 16384,
            extensions = emptySet(),
        )

    private fun vulkanCaps(devices: List<VulkanDeviceInfo>): VulkanCapabilities =
        VulkanCapabilities(VulkanVersion(1, 3, 0), emptySet(), devices)

    private fun device(graphics: Boolean): VulkanDeviceInfo =
        VulkanDeviceInfo(
            name = "test-gpu",
            type = VulkanDeviceType.DISCRETE_GPU,
            apiVersion = VulkanVersion(1, 3, 0),
            vendorId = 0x10DE,
            deviceId = 1,
            driverVersion = 1,
            queueFamilies =
                listOf(
                    VulkanQueueFamily(0, 1, graphics, graphics, graphics, false, 64),
                ),
            memoryHeapBytes = listOf(8L * 1024 * 1024 * 1024),
            deviceLocalHeapBytes = 8L * 1024 * 1024 * 1024,
            maxImageDimension2D = 16384,
            maxUniformBufferRange = 65536,
            extensions = setOf("VK_KHR_swapchain"),
        )

    @Test
    public fun recommendationLogic() {
        assertEquals(BackendKind.SOFTWARE_FALLBACK, GpuProbe.recommend(null, null))
        assertEquals(BackendKind.OPENGL, GpuProbe.recommend(glCaps(GlVersion(3, 3)), null))
        assertEquals(BackendKind.OPENGL, GpuProbe.recommend(glCaps(GlVersion(4, 6)), vulkanCaps(listOf(device(true)))))
        assertEquals(
            BackendKind.VULKAN,
            GpuProbe.recommend(glCaps(GlVersion(4, 6)), vulkanCaps(listOf(device(true))), preferVulkan = true),
        )
        // Below-baseline GL does not count; Vulkan takes over.
        assertEquals(
            BackendKind.VULKAN,
            GpuProbe.recommend(glCaps(GlVersion(3, 0)), vulkanCaps(listOf(device(true)))),
        )
        // A Vulkan device without a graphics queue is not usable.
        assertEquals(
            BackendKind.SOFTWARE_FALLBACK,
            GpuProbe.recommend(null, vulkanCaps(listOf(device(false)))),
        )
        assertEquals(
            BackendKind.SOFTWARE_FALLBACK,
            GpuProbe.recommend(glCaps(GlVersion(2, 1)), null),
        )
    }

    @Test
    public fun glVersionParsing() {
        assertEquals(GlVersion(4, 6), GlVersion.parse("4.6.0 NVIDIA 535.1"))
        assertEquals(GlVersion(3, 3), GlVersion.parse("3.3 Mesa 24.0"))
        assertEquals(GlVersion(4, 1), GlVersion.parse("4.1 Metal - 83"))
        assertEquals(null, GlVersion.parse("OpenGL ES 3.2"))
        assertEquals(null, GlVersion.parse(null))
        assertTrue(GlVersion(4, 0) > GlVersion(3, 3))
        assertTrue(GlVersion(3, 3) >= GlVersion.GL_3_3)
    }

    @Test
    public fun vulkanVersionPacking() {
        val packed = VulkanVersion.pack(1, 3, 275)
        assertEquals(VulkanVersion(1, 3, 275), VulkanVersion.unpack(packed))
        assertTrue(VulkanVersion(1, 3, 0) > VulkanVersion(1, 2, 999))
    }

    @Test
    public fun probeNeverThrowsAndDeclaresFallback() {
        // Headless-safe: whatever this machine is, the probe returns a
        // report with reasons instead of crashing.
        val report = GpuProbe.probe()
        assertNotNull(report.platform)
        assertEquals(LwjglInfo.VERSION, report.lwjglVersion)
        if (report.gl == null) {
            assertNotNull(report.glFailure, "GL failure must be declared")
        }
        if (report.vulkan == null) {
            assertNotNull(report.vulkanFailure, "Vulkan failure must be declared")
        }
        assertTrue(report.describe().contains("recommended:"))
    }

    @Test
    public fun probeSkipsGlWithoutDisplay() {
        val headless =
            NativePlatform.detect(
                properties = mapOf("os.name" to "Linux", "os.arch" to "amd64"),
                environment = emptyMap(),
            )
        val report = GpuProbe.probe(platform = headless, attemptVulkan = false)
        assertEquals(null, report.gl)
        assertTrue(report.glFailure!!.contains("no display"))
        assertEquals(BackendKind.SOFTWARE_FALLBACK, report.recommended)
    }
}
