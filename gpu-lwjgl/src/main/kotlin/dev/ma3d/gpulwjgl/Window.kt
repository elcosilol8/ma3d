package dev.ma3d.gpulwjgl

import org.lwjgl.glfw.GLFW
import org.lwjgl.glfw.GLFWCharCallback
import org.lwjgl.glfw.GLFWCursorPosCallback
import org.lwjgl.glfw.GLFWFramebufferSizeCallback
import org.lwjgl.glfw.GLFWKeyCallback
import org.lwjgl.glfw.GLFWMouseButtonCallback
import org.lwjgl.glfw.GLFWScrollCallback
import org.lwjgl.glfw.GLFWWindowCloseCallback
import org.lwjgl.glfw.GLFWWindowSizeCallback

/**
 * Visible GLFW window: input events as data, framebuffer-size tracking for
 * resize handling, and the present path (swap buffers + event polling +
 * optional vsync) with frame statistics.
 *
 * Events are queued by GLFW callbacks and drained by the game loop via
 * [pollEvents], so input handling stays single-threaded and deterministic
 * per frame instead of re-entering game code from inside a callback.
 */
public sealed interface WindowEvent {
    public data class Key(
        public val key: Int,
        public val scancode: Int,
        public val action: Int,
        public val mods: Int,
    ) : WindowEvent {
        public val pressed: Boolean
            get() = action == GLFW.GLFW_PRESS || action == GLFW.GLFW_REPEAT

        public val released: Boolean
            get() = action == GLFW.GLFW_RELEASE
    }

    public data class MouseButton(
        public val button: Int,
        public val action: Int,
        public val mods: Int,
    ) : WindowEvent

    public data class CursorMoved(
        public val x: Double,
        public val y: Double,
    ) : WindowEvent

    public data class Scroll(
        public val deltaX: Double,
        public val deltaY: Double,
    ) : WindowEvent

    public data class CharTyped(
        public val codepoint: Int,
    ) : WindowEvent

    public data class Resized(
        public val width: Int,
        public val height: Int,
    ) : WindowEvent

    public data class FramebufferResized(
        public val width: Int,
        public val height: Int,
    ) : WindowEvent

    public data object CloseRequested : WindowEvent
}

/** Snapshot of polled input state, updated from the event stream. */
public class InputState {
    private val keysDown: MutableSet<Int> = mutableSetOf()
    private val buttonsDown: MutableSet<Int> = mutableSetOf()

    public var mouseX: Double = 0.0
        private set
    public var mouseY: Double = 0.0
        private set
    public var scrollDeltaX: Double = 0.0
        private set
    public var scrollDeltaY: Double = 0.0
        private set

    public fun apply(event: WindowEvent) {
        when (event) {
            is WindowEvent.Key ->
                if (event.action == GLFW.GLFW_RELEASE) keysDown.remove(event.key) else keysDown.add(event.key)
            is WindowEvent.MouseButton ->
                if (event.action == GLFW.GLFW_RELEASE) {
                    buttonsDown.remove(event.button)
                } else {
                    buttonsDown.add(event.button)
                }
            is WindowEvent.CursorMoved -> {
                mouseX = event.x
                mouseY = event.y
            }
            is WindowEvent.Scroll -> {
                scrollDeltaX += event.deltaX
                scrollDeltaY += event.deltaY
            }
            else -> Unit
        }
    }

    public fun isKeyDown(key: Int): Boolean = key in keysDown

    public fun isButtonDown(button: Int): Boolean = button in buttonsDown

    /** Call at frame end: scroll is a per-frame delta, keys/buttons persist. */
    public fun endFrame() {
        scrollDeltaX = 0.0
        scrollDeltaY = 0.0
    }

    public fun clear() {
        keysDown.clear()
        buttonsDown.clear()
        endFrame()
    }
}

public data class WindowConfig(
    public val width: Int = 1280,
    public val height: Int = 720,
    public val title: String = "Ma3d",
    public val vsync: Boolean = true,
    public val resizable: Boolean = true,
) {
    init {
        require(width > 0 && height > 0) { "window extent must be positive" }
    }
}

public class GlWindow private constructor(
    public val context: GlContext,
    public val config: WindowConfig,
) : AutoCloseable {
    private val eventQueue: MutableList<WindowEvent> = mutableListOf()
    private val callbacks: MutableList<org.lwjgl.system.Callback> = mutableListOf()
    private var closed: Boolean = false

    public val input: InputState = InputState()

    public var framebufferWidth: Int = 0
        private set
    public var framebufferHeight: Int = 0
        private set
    public var windowWidth: Int = config.width
        private set
    public var windowHeight: Int = config.height
        private set

    /** True after a framebuffer resize until the renderer acknowledges it. */
    public var resizePending: Boolean = false
        private set

    public val handle: Long
        get() = context.windowHandle

    public val shouldClose: Boolean
        get() = closed || GLFW.glfwWindowShouldClose(handle)

    public val isMinimized: Boolean
        get() = framebufferWidth == 0 || framebufferHeight == 0

    public val aspect: Float
        get() = ViewportMath.aspect(framebufferWidth, framebufferHeight)

    init {
        val (fbWidth, fbHeight) = context.framebufferSize()
        framebufferWidth = fbWidth
        framebufferHeight = fbHeight
        installCallbacks()
        context.makeCurrent()
        context.setSwapInterval(if (config.vsync) 1 else 0)
    }

    private fun installCallbacks() {
        val keyCallback =
            GLFWKeyCallback.create { _, key, scancode, action, mods ->
                eventQueue.add(WindowEvent.Key(key, scancode, action, mods))
            }
        GLFW.glfwSetKeyCallback(handle, keyCallback)
        callbacks.add(keyCallback)

        val mouseCallback =
            GLFWMouseButtonCallback.create { _, button, action, mods ->
                eventQueue.add(WindowEvent.MouseButton(button, action, mods))
            }
        GLFW.glfwSetMouseButtonCallback(handle, mouseCallback)
        callbacks.add(mouseCallback)

        val cursorCallback =
            GLFWCursorPosCallback.create { _, x, y ->
                eventQueue.add(WindowEvent.CursorMoved(x, y))
            }
        GLFW.glfwSetCursorPosCallback(handle, cursorCallback)
        callbacks.add(cursorCallback)

        val scrollCallback =
            GLFWScrollCallback.create { _, dx, dy ->
                eventQueue.add(WindowEvent.Scroll(dx, dy))
            }
        GLFW.glfwSetScrollCallback(handle, scrollCallback)
        callbacks.add(scrollCallback)

        val charCallback =
            GLFWCharCallback.create { _, codepoint ->
                eventQueue.add(WindowEvent.CharTyped(codepoint))
            }
        GLFW.glfwSetCharCallback(handle, charCallback)
        callbacks.add(charCallback)

        val sizeCallback =
            GLFWWindowSizeCallback.create { _, width, height ->
                windowWidth = width
                windowHeight = height
                eventQueue.add(WindowEvent.Resized(width, height))
            }
        GLFW.glfwSetWindowSizeCallback(handle, sizeCallback)
        callbacks.add(sizeCallback)

        val framebufferCallback =
            GLFWFramebufferSizeCallback.create { _, width, height ->
                framebufferWidth = width
                framebufferHeight = height
                resizePending = true
                eventQueue.add(WindowEvent.FramebufferResized(width, height))
            }
        GLFW.glfwSetFramebufferSizeCallback(handle, framebufferCallback)
        callbacks.add(framebufferCallback)

        val closeCallback =
            GLFWWindowCloseCallback.create {
                eventQueue.add(WindowEvent.CloseRequested)
            }
        GLFW.glfwSetWindowCloseCallback(handle, closeCallback)
        callbacks.add(closeCallback)
    }

    /**
     * Polls OS events and returns everything queued since the last call,
     * applying it to [input] on the way. The renderer checks
     * [resizePending] after this and recreates size-dependent resources.
     */
    public fun pollEvents(): List<WindowEvent> {
        GLFW.glfwPollEvents()
        if (eventQueue.isEmpty()) return emptyList()
        val events = eventQueue.toList()
        eventQueue.clear()
        events.forEach { input.apply(it) }
        return events
    }

    public fun acknowledgeResize() {
        resizePending = false
    }

    public fun setTitle(title: String) {
        GLFW.glfwSetWindowTitle(handle, title)
    }

    public fun setVsync(enabled: Boolean) {
        context.makeCurrent()
        context.setSwapInterval(if (enabled) 1 else 0)
    }

    public fun requestClose() {
        GLFW.glfwSetWindowShouldClose(handle, true)
    }

    /** Presents the back buffer (the GL swapchain flip). */
    public fun present() {
        context.swapBuffers()
    }

    override fun close() {
        if (closed) return
        closed = true
        callbacks.forEach { it.free() }
        callbacks.clear()
        context.close()
    }

    public companion object {
        /** Creates a visible window; failure is declared, never thrown. */
        public fun create(config: WindowConfig = WindowConfig()): Pair<GlWindow?, String?> {
            val attempt = GlContext.createVisible(config.width, config.height, config.title)
            val context = attempt.context ?: return null to attempt.failure
            if (!context.capabilities.meetsBaseline) {
                val version = context.capabilities.version
                context.close()
                return null to "OpenGL $version is below the 3.3 baseline"
            }
            return GlWindow(context, config) to null
        }
    }
}

/**
 * Present/swapchain pacing for a window: measures frame CPU time around
 * the swap, tracks how long present blocks (vsync wait), and keeps the
 * rolling [FrameStats]. With vsync on, present wait is where the frame
 * budget goes; with it off, the same numbers expose raw throughput.
 */
public class SwapchainPresenter(
    public val window: GlWindow,
    public val stats: FrameStats = FrameStats(),
) {
    private val timer: FrameTimer = FrameTimer()
    private var frameIndex: Long = 0

    public val framesPresented: Long
        get() = frameIndex

    public fun beginFrame() {
        timer.begin()
    }

    public fun timer(): FrameTimer = timer

    /**
     * Swaps buffers, polls events, records the frame sample and returns
     * the events. Skips presenting while minimized (0-size framebuffer),
     * which is the state that crashes naive resize handling.
     */
    public fun endFrame(): List<WindowEvent> {
        val presentStart = System.nanoTime()
        if (!window.isMinimized) {
            window.present()
        }
        val presentWait = System.nanoTime() - presentStart
        val events = window.pollEvents()
        stats.record(timer.finish(frameIndex, presentWaitNanos = presentWait))
        frameIndex++
        window.input.endFrame()
        return events
    }

    public fun summary(): FrameStatsSummary = stats.summary()
}
