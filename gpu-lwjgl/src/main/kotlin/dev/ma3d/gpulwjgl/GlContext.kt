package dev.ma3d.gpulwjgl

import org.lwjgl.glfw.GLFW
import org.lwjgl.glfw.GLFWErrorCallback
import org.lwjgl.opengl.GL
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL20
import org.lwjgl.opengl.GL30
import org.lwjgl.opengl.GL31
import org.lwjgl.opengl.GL32
import org.lwjgl.system.MemoryUtil

/**
 * GLFW runtime + OpenGL context lifecycle.
 *
 * Safety contract: every entry point that can fail because of the
 * environment (no display, no GPU, missing natives) returns a declared
 * failure instead of throwing or aborting. GLFW's error callback is
 * installed before init so driver/windowing errors are captured as text.
 * Once initialized, GLFW stays initialized for the process lifetime:
 * terminate/re-init cycles are unreliable on macOS/Cocoa, and the OS
 * reclaims everything at exit. Windows and contexts themselves are always
 * destroyed deterministically.
 */
public object GlfwRuntime {
    private val lock: Any = Any()
    private var initialized: Boolean = false
    private var initFailure: String? = null
    private var errorCallback: GLFWErrorCallback? = null

    @Volatile
    public var lastError: String? = null
        private set

    public val isInitialized: Boolean
        get() = synchronized(lock) { initialized }

    /** GLFW version string, or null when the natives cannot even load. */
    public fun versionString(): String? =
        try {
            GLFW.glfwGetVersionString()
        } catch (failure: Throwable) {
            lastError = "GLFW natives failed to load: ${failure.message}"
            null
        }

    /**
     * Initializes GLFW once. Returns null on success, or the failure reason.
     * Safe to call repeatedly and from the probe on headless machines.
     */
    public fun ensureInitialized(): String? {
        synchronized(lock) {
            if (initialized) return null
            initFailure?.let { return it }
            try {
                val callback =
                    GLFWErrorCallback.create { error, description ->
                        lastError = "GLFW error $error: ${MemoryUtil.memUTF8(description)}"
                    }
                errorCallback = callback
                GLFW.glfwSetErrorCallback(callback)
                if (!GLFW.glfwInit()) {
                    val reason = lastError ?: "glfwInit returned false (no display or no GPU driver)"
                    initFailure = reason
                    return reason
                }
                initialized = true
                return null
            } catch (failure: Throwable) {
                val reason = "GLFW initialization threw ${failure.javaClass.simpleName}: ${failure.message}"
                initFailure = reason
                return reason
            }
        }
    }

    /** Explicit teardown for applications that own the process lifecycle. */
    public fun shutdown() {
        synchronized(lock) {
            if (!initialized) return
            try {
                GLFW.glfwTerminate()
            } catch (ignored: Throwable) {
                // Nothing useful to do during teardown.
            }
            errorCallback?.free()
            errorCallback = null
            initialized = false
            initFailure = null
        }
    }
}

public data class GlProbeAttempt(
    public val glfwVersion: String?,
    public val capabilities: GlCapabilities?,
    public val failure: String?,
)

public data class GlContextAttempt(
    public val context: GlContext?,
    public val failure: String?,
)

/**
 * A live OpenGL context bound to a (possibly hidden) GLFW window. The
 * context is thread-affine: [makeCurrent] records the owning thread and
 * [checkCurrent] verifies it, because GL calls from the wrong thread are
 * undefined behavior that drivers punish inconsistently.
 */
public class GlContext private constructor(
    public val windowHandle: Long,
    public val capabilities: GlCapabilities,
    public val visible: Boolean,
) : AutoCloseable {
    private var ownerThread: Thread? = null
    private var closed: Boolean = false

    public val isClosed: Boolean
        get() = closed

    public fun makeCurrent() {
        check(!closed) { "GL context already closed" }
        GLFW.glfwMakeContextCurrent(windowHandle)
        GL.createCapabilities()
        ownerThread = Thread.currentThread()
    }

    public fun releaseCurrent() {
        GLFW.glfwMakeContextCurrent(MemoryUtil.NULL)
        GL.setCapabilities(null)
        ownerThread = null
    }

    public val isCurrentOnThisThread: Boolean
        get() = ownerThread == Thread.currentThread() && GLFW.glfwGetCurrentContext() == windowHandle

    public fun checkCurrent(operation: String) {
        check(isCurrentOnThisThread) {
            "$operation requires the GL context current on this thread " +
                "(owner=${ownerThread?.name}, current=${Thread.currentThread().name})"
        }
    }

    public fun swapBuffers() {
        check(!closed) { "GL context already closed" }
        GLFW.glfwSwapBuffers(windowHandle)
    }

    public fun setSwapInterval(interval: Int) {
        GLFW.glfwSwapInterval(interval)
    }

    /** Framebuffer size in pixels (differs from window size on HiDPI). */
    public fun framebufferSize(): Pair<Int, Int> {
        val width = IntArray(1)
        val height = IntArray(1)
        GLFW.glfwGetFramebufferSize(windowHandle, width, height)
        return width[0] to height[0]
    }

    public fun windowSize(): Pair<Int, Int> {
        val width = IntArray(1)
        val height = IntArray(1)
        GLFW.glfwGetWindowSize(windowHandle, width, height)
        return width[0] to height[0]
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            if (GLFW.glfwGetCurrentContext() == windowHandle) {
                GLFW.glfwMakeContextCurrent(MemoryUtil.NULL)
                GL.setCapabilities(null)
            }
            GLFW.glfwDestroyWindow(windowHandle)
        } catch (ignored: Throwable) {
            // Teardown must not throw; the process is done with this context.
        }
        ownerThread = null
    }

    public companion object {
        /**
         * Creates a hidden window + context for offscreen rendering and
         * probing. Tries GL 3.3 core first, then 3.3 compatibility, then
         * driver defaults; the first that yields a context wins and its
         * real capabilities are reported. Never throws.
         */
        public fun createHidden(
            width: Int = 64,
            height: Int = 64,
        ): GlContextAttempt = create(width, height, visible = false, title = "ma3d-offscreen")

        public fun createVisible(
            width: Int,
            height: Int,
            title: String,
        ): GlContextAttempt = create(width, height, visible = true, title = title)

        private fun create(
            width: Int,
            height: Int,
            visible: Boolean,
            title: String,
        ): GlContextAttempt {
            val initFailure = GlfwRuntime.ensureInitialized()
            if (initFailure != null) return GlContextAttempt(null, initFailure)
            val platform = NativePlatform.detect()
            val attempts =
                listOf(
                    Triple(3, 3, true),
                    Triple(3, 3, false),
                    Triple(0, 0, false),
                )
            var lastFailure: String? = null
            for ((major, minor, core) in attempts) {
                try {
                    GLFW.glfwDefaultWindowHints()
                    GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, if (visible) GLFW.GLFW_TRUE else GLFW.GLFW_FALSE)
                    GLFW.glfwWindowHint(GLFW.GLFW_RESIZABLE, GLFW.GLFW_TRUE)
                    if (major > 0) {
                        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, major)
                        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, minor)
                        if (core) {
                            GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_PROFILE, GLFW.GLFW_OPENGL_CORE_PROFILE)
                            if (platform.os == HostOs.MACOS) {
                                GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_FORWARD_COMPAT, GLFW.GLFW_TRUE)
                            }
                        }
                    }
                    val window = GLFW.glfwCreateWindow(width, height, title, MemoryUtil.NULL, MemoryUtil.NULL)
                    if (window == MemoryUtil.NULL) {
                        lastFailure =
                            GlfwRuntime.lastError
                                ?: "glfwCreateWindow failed for GL $major.$minor core=$core"
                        continue
                    }
                    GLFW.glfwMakeContextCurrent(window)
                    GL.createCapabilities()
                    val capabilities = readCapabilities()
                    GLFW.glfwMakeContextCurrent(MemoryUtil.NULL)
                    GL.setCapabilities(null)
                    return GlContextAttempt(GlContext(window, capabilities, visible), null)
                } catch (failure: Throwable) {
                    lastFailure =
                        "GL context creation (GL $major.$minor core=$core) threw " +
                        "${failure.javaClass.simpleName}: ${failure.message}"
                }
            }
            return GlContextAttempt(null, lastFailure ?: "no GL context could be created")
        }

        /** Reads capability strings/limits; context must be current. */
        public fun readCapabilities(): GlCapabilities {
            val versionString = GL11.glGetString(GL11.GL_VERSION).orEmpty()
            val version = GlVersion.parse(versionString) ?: GlVersion(0, 0)
            val extensions = mutableSetOf<String>()
            if (version >= GlVersion(3, 0)) {
                val count = GL11.glGetInteger(GL30.GL_NUM_EXTENSIONS)
                for (i in 0 until count) {
                    GL30.glGetStringi(GL11.GL_EXTENSIONS, i)?.let { extensions.add(it) }
                }
            } else {
                GL11
                    .glGetString(GL11.GL_EXTENSIONS)
                    ?.split(' ')
                    ?.filter { it.isNotBlank() }
                    ?.let { extensions.addAll(it) }
            }
            val profileMask =
                if (version >= GlVersion(3, 2)) {
                    GL11.glGetInteger(GL32.GL_CONTEXT_PROFILE_MASK)
                } else {
                    0
                }
            return GlCapabilities(
                version = version,
                versionString = versionString,
                vendor = GL11.glGetString(GL11.GL_VENDOR).orEmpty(),
                renderer = GL11.glGetString(GL11.GL_RENDERER).orEmpty(),
                glslVersion = GL11.glGetString(GL20.GL_SHADING_LANGUAGE_VERSION).orEmpty(),
                coreProfile = profileMask and GL32.GL_CONTEXT_CORE_PROFILE_BIT != 0,
                maxTextureSize = GL11.glGetInteger(GL11.GL_MAX_TEXTURE_SIZE),
                maxColorAttachments = GL11.glGetInteger(GL30.GL_MAX_COLOR_ATTACHMENTS),
                maxVertexAttribs = GL11.glGetInteger(GL20.GL_MAX_VERTEX_ATTRIBS),
                maxTextureUnits = GL11.glGetInteger(GL20.GL_MAX_TEXTURE_IMAGE_UNITS),
                maxUniformBlockSize = GL11.glGetInteger(GL31.GL_MAX_UNIFORM_BLOCK_SIZE),
                extensions = extensions,
            )
        }

        /** Probe entry point: create hidden context, read caps, destroy. */
        public fun probeCapabilities(): GlProbeAttempt {
            val glfwVersion = GlfwRuntime.versionString()
            val attempt = createHidden()
            val context =
                attempt.context
                    ?: return GlProbeAttempt(glfwVersion, null, attempt.failure)
            val capabilities = context.capabilities
            context.close()
            return GlProbeAttempt(glfwVersion, capabilities, null)
        }
    }
}
