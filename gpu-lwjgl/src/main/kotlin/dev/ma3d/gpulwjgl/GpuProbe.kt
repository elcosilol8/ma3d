package dev.ma3d.gpulwjgl

/**
 * Capability probe: what can this machine actually do?
 *
 * The probe is the module's front door and its safety contract: it NEVER
 * throws and never crashes the process, whatever the environment (no
 * display, no GPU, missing Vulkan loader, broken driver). Every failure is
 * captured as a declared reason in [ProbeReport], and [ProbeReport.recommended]
 * falls back to the software path when no native backend is usable. Tests
 * run the probe on headless CI and assert exactly that.
 *
 * Probing GL means creating a hidden GLFW window + context, reading the
 * capability strings, and tearing it down. Probing Vulkan means creating an
 * instance, enumerating physical devices/queues, and destroying it. Both
 * are real driver calls; nothing here is simulated.
 */
public enum class BackendKind {
    OPENGL,
    VULKAN,
    SOFTWARE_FALLBACK,
}

public data class GlCapabilities(
    public val version: GlVersion,
    public val versionString: String,
    public val vendor: String,
    public val renderer: String,
    public val glslVersion: String,
    public val coreProfile: Boolean,
    public val maxTextureSize: Int,
    public val maxColorAttachments: Int,
    public val maxVertexAttribs: Int,
    public val maxTextureUnits: Int,
    public val maxUniformBlockSize: Int,
    public val extensions: Set<String>,
) {
    public val meetsBaseline: Boolean
        get() = version >= GlVersion.GL_3_3

    public fun hasExtension(name: String): Boolean = name in extensions

    public fun describe(): String =
        "OpenGL $versionString | $vendor | $renderer | GLSL $glslVersion | " +
            "maxTexture=$maxTextureSize attachments=$maxColorAttachments attribs=$maxVertexAttribs " +
            "textureUnits=$maxTextureUnits extensions=${extensions.size}"
}

public enum class VulkanDeviceType {
    DISCRETE_GPU,
    INTEGRATED_GPU,
    VIRTUAL_GPU,
    CPU,
    OTHER,
}

public data class VulkanQueueFamily(
    public val index: Int,
    public val queueCount: Int,
    public val graphics: Boolean,
    public val compute: Boolean,
    public val transfer: Boolean,
    public val sparseBinding: Boolean,
    public val timestampValidBits: Int,
)

public data class VulkanDeviceInfo(
    public val name: String,
    public val type: VulkanDeviceType,
    public val apiVersion: VulkanVersion,
    public val vendorId: Int,
    public val deviceId: Int,
    public val driverVersion: Int,
    public val queueFamilies: List<VulkanQueueFamily>,
    public val memoryHeapBytes: List<Long>,
    public val deviceLocalHeapBytes: Long,
    public val maxImageDimension2D: Int,
    public val maxUniformBufferRange: Long,
    public val extensions: Set<String>,
) {
    public val graphicsQueueFamily: VulkanQueueFamily?
        get() = queueFamilies.firstOrNull { it.graphics }

    public val computeQueueFamily: VulkanQueueFamily?
        get() = queueFamilies.firstOrNull { it.compute && !it.graphics } ?: queueFamilies.firstOrNull { it.compute }

    public val transferQueueFamily: VulkanQueueFamily?
        get() =
            queueFamilies.firstOrNull { it.transfer && !it.graphics && !it.compute }
                ?: queueFamilies.firstOrNull { it.transfer }

    public val isUsable: Boolean
        get() = graphicsQueueFamily != null

    public fun describe(): String =
        "$name ($type, Vulkan $apiVersion, vendor=0x${vendorId.toString(16)}, " +
            "deviceLocal=${deviceLocalHeapBytes / (1024 * 1024)}MiB, queues=${queueFamilies.size})"
}

public data class VulkanVersion(
    public val major: Int,
    public val minor: Int,
    public val patch: Int,
) : Comparable<VulkanVersion> {
    override fun compareTo(other: VulkanVersion): Int =
        when {
            major != other.major -> major - other.major
            minor != other.minor -> minor - other.minor
            else -> patch - other.patch
        }

    override fun toString(): String = "$major.$minor.$patch"

    public companion object {
        /** Decodes a VK_MAKE_VERSION packed integer. */
        public fun unpack(packed: Int): VulkanVersion =
            VulkanVersion(
                major = (packed ushr 22) and 0x7F,
                minor = (packed ushr 12) and 0x3FF,
                patch = packed and 0xFFF,
            )

        public fun pack(
            major: Int,
            minor: Int,
            patch: Int,
        ): Int = (major shl 22) or (minor shl 12) or patch
    }
}

public data class VulkanCapabilities(
    public val loaderApiVersion: VulkanVersion,
    public val instanceExtensions: Set<String>,
    public val devices: List<VulkanDeviceInfo>,
) {
    public val usableDevices: List<VulkanDeviceInfo>
        get() = devices.filter { it.isUsable }

    public fun describe(): String =
        "Vulkan loader $loaderApiVersion, ${devices.size} device(s): " +
            devices.joinToString("; ") { it.describe() }
}

public data class ProbeReport(
    public val platform: NativePlatform,
    public val lwjglVersion: String,
    public val glfwVersion: String?,
    public val gl: GlCapabilities?,
    public val glFailure: String?,
    public val vulkan: VulkanCapabilities?,
    public val vulkanFailure: String?,
    public val recommended: BackendKind,
    public val notes: List<String>,
) {
    public val hasNativeBackend: Boolean
        get() = recommended != BackendKind.SOFTWARE_FALLBACK

    public fun describe(): String =
        buildString {
            appendLine("platform: ${platform.describe()}")
            appendLine("lwjgl: $lwjglVersion, glfw: ${glfwVersion ?: "unavailable"}")
            appendLine("opengl: ${gl?.describe() ?: "unavailable (${glFailure ?: "not attempted"})"}")
            appendLine("vulkan: ${vulkan?.describe() ?: "unavailable (${vulkanFailure ?: "not attempted"})"}")
            appendLine("recommended: $recommended")
            notes.forEach { appendLine("note: $it") }
        }.trimEnd()
}

public object GpuProbe {
    /**
     * Pure recommendation logic, separated from the live attempts so every
     * combination is unit-testable: Vulkan wins only when preferred AND a
     * usable device exists; OpenGL needs the 3.3 baseline; otherwise the
     * software fallback is declared, not hidden.
     */
    public fun recommend(
        gl: GlCapabilities?,
        vulkan: VulkanCapabilities?,
        preferVulkan: Boolean = false,
    ): BackendKind {
        val glUsable = gl != null && gl.meetsBaseline
        val vulkanUsable = vulkan != null && vulkan.usableDevices.isNotEmpty()
        return when {
            preferVulkan && vulkanUsable -> BackendKind.VULKAN
            glUsable -> BackendKind.OPENGL
            vulkanUsable -> BackendKind.VULKAN
            else -> BackendKind.SOFTWARE_FALLBACK
        }
    }

    /**
     * Live probe. Attempts are skipped (with a note) when the platform says
     * no display is plausible, unless [forceAttempt] is set. Any native
     * failure becomes a failure string; this function does not throw.
     */
    public fun probe(
        platform: NativePlatform = NativePlatform.detect(),
        attemptGl: Boolean = true,
        attemptVulkan: Boolean = true,
        preferVulkan: Boolean = false,
        forceAttempt: Boolean = false,
    ): ProbeReport {
        val notes = mutableListOf<String>()
        var glfwVersion: String? = null
        var gl: GlCapabilities? = null
        var glFailure: String? = null
        var vulkan: VulkanCapabilities? = null
        var vulkanFailure: String? = null

        if (attemptGl) {
            if (!platform.displayPlausible && !forceAttempt) {
                glFailure = "no display advertised (DISPLAY/WAYLAND_DISPLAY unset); skipped window/context creation"
                notes.add("run under xvfb-run or a real desktop session to probe OpenGL")
            } else {
                val attempt = GlContext.probeCapabilities()
                glfwVersion = attempt.glfwVersion
                gl = attempt.capabilities
                glFailure = attempt.failure
            }
        } else {
            glFailure = "not attempted"
        }

        if (attemptVulkan) {
            val attempt = VulkanBackend.probeCapabilities()
            vulkan = attempt.capabilities
            vulkanFailure = attempt.failure
            if (vulkan != null && vulkan.usableDevices.isEmpty() && vulkan.devices.isNotEmpty()) {
                notes.add("Vulkan loader present but no device exposes a graphics queue")
            }
        } else {
            vulkanFailure = "not attempted"
        }

        if (gl != null && !gl.meetsBaseline) {
            notes.add("OpenGL ${gl.version} is below the 3.3 baseline; GL backend will not start")
        }

        return ProbeReport(
            platform = platform,
            lwjglVersion = LwjglInfo.VERSION,
            glfwVersion = glfwVersion,
            gl = gl,
            glFailure = glFailure,
            vulkan = vulkan,
            vulkanFailure = vulkanFailure,
            recommended = recommend(gl, vulkan, preferVulkan),
            notes = notes,
        )
    }
}
