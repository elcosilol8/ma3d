package dev.ma3d.platformjvm

import dev.ma3d.renderpbr.Framebuffer
import dev.ma3d.renderpbr.Tonemapper
import java.awt.Dimension
import java.awt.Graphics
import java.awt.GraphicsEnvironment
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.event.WindowStateListener
import java.awt.image.BufferedImage
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.SwingUtilities

/** Display availability checks that are safe to call in a headless JVM. */
public object Display {
    /** True when a real display exists and windows can be created. */
    public fun isAvailable(): Boolean = !GraphicsEnvironment.isHeadless()
}

/**
 * Thin Swing/Java2D adapter: shows a [Framebuffer] and feeds keyboard/mouse
 * events into an [InputState]. All game logic lives outside this class.
 *
 * Headless contract: loading this class never creates a window and never throws
 * without a display. [open] returns null when headless instead of exploding, so
 * the same binary runs in CI and on a desktop.
 */
public class SwingWindow private constructor(
    private val frame: JFrame,
    private val panel: FramebufferPanel,
    public val input: InputState,
    public val lifecycle: DesktopWindowLifecycle = DesktopWindowLifecycle(),
    public val closeGuard: CloseGuard = CloseGuard(),
    private val onResize: ((Int, Int) -> Unit)? = null,
    private val onCloseRequested: (() -> Boolean)? = null,
) {
    @Volatile
    public var isClosed: Boolean = false
        private set

    internal val resizeCoalescer: ResizeCoalescer = ResizeCoalescer()

    /** Current geometry, for save/restore across sessions. */
    public fun geometry(): SavedWindowGeometry =
        SavedWindowGeometry(
            x = frame.x,
            y = frame.y,
            width = frame.width,
            height = frame.height,
            maximized = frame.extendedState and JFrame.MAXIMIZED_BOTH == JFrame.MAXIMIZED_BOTH,
        )

    /** Applies lifecycle effects: the classic focus-loss input clear. */
    internal fun applyEffects(effects: LifecycleEffects) {
        if (effects.clearHeldInput) input.clear()
    }

    internal fun onLifecycleEvent(event: DesktopWindowEvent) {
        applyEffects(lifecycle.onEvent(event, closeGuard.hasUnsavedWork))
    }

    /** Polls coalesced resizes; call once per frame from the loop. */
    public fun pollResize(nowMillis: Long = System.currentTimeMillis()) {
        val size = resizeCoalescer.poll(nowMillis) ?: return
        panel.setCanvasSize(size.first, size.second)
        onResize?.invoke(size.first, size.second)
    }

    /** Tone-maps [framebuffer] and schedules a repaint on the EDT. */
    public fun present(
        framebuffer: Framebuffer,
        exposure: Float = 1f,
        tonemapper: Tonemapper = Tonemapper.ACES,
    ) {
        val image = framebuffer.toBufferedImage(exposure, tonemapper)
        SwingUtilities.invokeLater {
            panel.image = image
            panel.repaint()
        }
    }

    public fun close() {
        onLifecycleEvent(DesktopWindowEvent.CLOSED)
        SwingUtilities.invokeLater {
            frame.dispose()
        }
        isClosed = true
    }

    /**
     * Requests close through the guard: with unsaved work the
     * [onCloseRequested] callback decides (true = close anyway);
     * without it the window closes immediately.
     */
    public fun requestClose(): Boolean =
        when (closeGuard.requestClose()) {
            CloseGuard.Decision.CLOSE_NOW -> {
                close()
                true
            }
            CloseGuard.Decision.ALREADY_PROMPTING -> false
            CloseGuard.Decision.PROMPT -> {
                val confirmed = onCloseRequested?.invoke() ?: false
                if (confirmed) {
                    closeGuard.resolvePrompt(save = false)
                    close()
                } else {
                    closeGuard.cancelPrompt()
                }
                confirmed
            }
        }

    public companion object {
        /**
         * Opens a window titled [title] with a [width]x[height] canvas, or returns
         * null when no display is available (headless CI, SSH without X, ...).
         * Keyboard focus is taken by the canvas; losing focus clears held keys so
         * the camera never keeps moving after Alt-Tab.
         */
        public fun open(
            title: String,
            width: Int,
            height: Int,
            input: InputState = InputState(),
            resizable: Boolean = true,
            accessibleDescription: String = "Ma3d game window",
            onResize: ((Int, Int) -> Unit)? = null,
            onCloseRequested: (() -> Boolean)? = null,
        ): SwingWindow? {
            require(width > 0 && height > 0) { "window size must be positive, got ${width}x$height" }
            if (!Display.isAvailable()) {
                return null
            }
            var window: SwingWindow? = null
            SwingUtilities.invokeAndWait {
                val panel = FramebufferPanel(width, height)
                val frame = JFrame(title)
                frame.defaultCloseOperation = JFrame.DO_NOTHING_ON_CLOSE
                frame.add(panel)
                frame.pack()
                frame.isResizable = resizable
                frame.setLocationRelativeTo(null)
                // Screen readers (Narrator/NVDA/JAWS via Java Access
                // Bridge) get a name and description, not a blank frame.
                frame.accessibleContext.accessibleName = title
                frame.accessibleContext.accessibleDescription = accessibleDescription
                panel.accessibleContext.accessibleName = title
                panel.accessibleContext.accessibleDescription = accessibleDescription

                val created =
                    SwingWindow(
                        frame = frame,
                        panel = panel,
                        input = input,
                        onResize = onResize,
                        onCloseRequested = onCloseRequested,
                    )
                frame.addWindowListener(
                    object : WindowAdapter() {
                        override fun windowOpened(event: WindowEvent) {
                            created.onLifecycleEvent(DesktopWindowEvent.SHOWN)
                        }

                        override fun windowClosing(event: WindowEvent) {
                            created.onLifecycleEvent(DesktopWindowEvent.CLOSE_REQUESTED)
                            created.requestClose()
                        }

                        override fun windowClosed(event: WindowEvent) {
                            created.onLifecycleEvent(DesktopWindowEvent.CLOSED)
                            created.isClosed = true
                            input.clear()
                        }

                        override fun windowIconified(event: WindowEvent) {
                            created.onLifecycleEvent(DesktopWindowEvent.ICONIFIED)
                        }

                        override fun windowDeiconified(event: WindowEvent) {
                            created.onLifecycleEvent(DesktopWindowEvent.DEICONIFIED)
                        }

                        override fun windowActivated(event: WindowEvent) {
                            created.onLifecycleEvent(DesktopWindowEvent.FOCUS_GAINED)
                        }

                        override fun windowDeactivated(event: WindowEvent) {
                            created.onLifecycleEvent(DesktopWindowEvent.FOCUS_LOST)
                        }
                    },
                )
                frame.addWindowStateListener(
                    WindowStateListener { event ->
                        val maximized =
                            event.newState and JFrame.MAXIMIZED_BOTH == JFrame.MAXIMIZED_BOTH
                        created.onLifecycleEvent(
                            if (maximized) {
                                DesktopWindowEvent.MAXIMIZED
                            } else {
                                DesktopWindowEvent.RESTORED
                            },
                        )
                    },
                )
                panel.addComponentListener(
                    object : ComponentAdapter() {
                        override fun componentResized(event: ComponentEvent) {
                            if (panel.width > 0 && panel.height > 0) {
                                created.resizeCoalescer.onResize(panel.width, panel.height)
                            }
                        }
                    },
                )
                panel.addMouseWheelListener { event ->
                    input.addWheelDelta(event.preciseWheelRotation)
                }
                panel.isFocusable = true
                panel.addKeyListener(
                    object : KeyAdapter() {
                        override fun keyPressed(event: KeyEvent) {
                            KeyMapping.fromKeyCode(event.keyCode)?.let { input.keyPressed(it) }
                        }

                        override fun keyReleased(event: KeyEvent) {
                            KeyMapping.fromKeyCode(event.keyCode)?.let { input.keyReleased(it) }
                        }
                    },
                )
                panel.addFocusListener(
                    object : java.awt.event.FocusAdapter() {
                        override fun focusLost(event: java.awt.event.FocusEvent) {
                            input.clear()
                        }
                    },
                )
                val mouse = MouseTracker(input)
                panel.addMouseListener(mouse)
                panel.addMouseMotionListener(mouse)

                frame.isVisible = true
                panel.requestFocusInWindow()
                window = created
            }
            return window
        }
    }
}

/** JPanel that blits the latest presented image, scaled to fill the panel. */
private class FramebufferPanel(
    width: Int,
    height: Int,
) : JPanel() {
    var image: BufferedImage? = null

    init {
        preferredSize = Dimension(width, height)
        isDoubleBuffered = true
    }

    fun setCanvasSize(
        width: Int,
        height: Int,
    ) {
        preferredSize = Dimension(width, height)
        revalidate()
        repaint()
    }

    override fun paintComponent(graphics: Graphics) {
        super.paintComponent(graphics)
        val current = image ?: return
        graphics.drawImage(current, 0, 0, width, height, null)
    }
}

/** Translates AWT mouse events into [InputState] deltas and button state. */
private class MouseTracker(
    private val input: InputState,
) : MouseAdapter() {
    private var lastX: Int = -1
    private var lastY: Int = -1

    override fun mousePressed(event: MouseEvent) {
        input.mouseButtonPressed(event.button)
        lastX = event.x
        lastY = event.y
    }

    override fun mouseReleased(event: MouseEvent) {
        input.mouseButtonReleased(event.button)
    }

    override fun mouseDragged(event: MouseEvent) {
        if (lastX >= 0) {
            input.addMouseDelta(event.x - lastX, event.y - lastY)
        }
        lastX = event.x
        lastY = event.y
    }

    override fun mouseMoved(event: MouseEvent) {
        lastX = event.x
        lastY = event.y
    }
}
