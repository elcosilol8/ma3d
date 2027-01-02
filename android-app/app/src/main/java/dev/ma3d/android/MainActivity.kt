package dev.ma3d.android

import android.content.Context
import android.content.res.Configuration
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.input.InputManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.Choreographer
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import com.google.androidgamesdk.GameActivity
import kotlin.math.abs

/**
 * Ma3d Android runtime activity, built on AndroidX Jetpack
 * **GameActivity** (`androidx.games:games-activity`, ADR-0009).
 *
 * GameActivity owns the game surface and forwards lifecycle, surface
 * and input events the way native games expect; this subclass drives
 * the Kotlin runtime on top of it:
 *
 * - surface callbacks ([surfaceCreated]/[surfaceChanged]/
 *   [surfaceDestroyed]/[surfaceRedrawNeeded], the
 *   `SurfaceHolder.Callback2` methods GameActivity implements) feed
 *   [AndroidRuntime],
 * - a [Choreographer] frame loop steps the simulation at a fixed
 *   timestep ([FrameClock]) and renders through [SoftwareRenderer]
 *   until the GPU presenter lands,
 * - touch is translated into [PointerEvent]s for [GestureRecognizer]
 *   (tap/drag/pinch/swipe/long-press), gamepads into [GamepadState],
 * - every event family (touch with history, stylus, mouse, keyboard,
 *   gamepad axes/buttons) also feeds [CompleteInputTranslator]; its
 *   snapshots queue in [InputFrameQueue] and [GameInputConsumer]
 *   applies them to the scene each frame, so input is consumed by
 *   the game, not merely translated,
 * - TalkBack gets a virtual view hierarchy ([TalkBackHost] +
 *   [AccessibilityNodeProvider] on the decor view): heading, live
 *   status, burst/pause buttons and a zoom slider, with real actions
 *   mutating the scene and announcements spoken by the platform,
 * - immersive mode, keep-screen-on and refresh-rate preference come
 *   from [DisplayPolicy].
 *
 * Real-device limits (documented, emulator-verifiable otherwise):
 * physical stylus tilt/pressure curves, gyro bias, haptic strength,
 * gamepad rumble and TalkBack speech timing depend on hardware; CI
 * proves event plumbing, node materialization and scene effects on
 * an emulator, not those physical properties.
 *
 * The Java class lives in `com.google.androidgamesdk` (the Maven
 * artifact is `androidx.games:games-activity`, but it does not ship
 * an `androidx.games.*` class), and it extends `AppCompatActivity`,
 * which the artifact's POM does not declare: appcompat is an explicit
 * dependency and the manifest theme is an AppCompat theme.
 *
 * GameActivity also requires a native library: its `onCreate` loads
 * `libmain.so` (`android.app.lib_name`) and calls into it, throwing
 * `UnsatisfiedLinkError` when it is missing. `app/src/main/cpp`
 * builds that library from a minimal `android_main` linked against
 * the prefab `game-activity_static` module; the engine logic itself
 * is Kotlin until the native renderer lands in the same library.
 */
@Suppress("TooManyFunctions") // GameActivity host: input, TalkBack, lifecycle in one activity
public class MainActivity :
    GameActivity(),
    Choreographer.FrameCallback,
    SensorEventListener {
    /** Runtime state machine; created in [onCreate] with density scaling. */
    public lateinit var runtime: AndroidRuntime
        private set

    /** Pure input bridge: multitouch velocity, gamepad shaping, gyro, haptics. */
    public val inputBridge: InputBridge = InputBridge()

    /** Complete input translator: every MotionEvent/KeyEvent family. */
    public val completeInput: CompleteInputTranslator = CompleteInputTranslator()

    /** Edges/values accumulated between input events and frames. */
    public val inputQueue: InputFrameQueue = InputFrameQueue()

    /** Virtual touch stick (left half) for phones without a gamepad. */
    public val virtualControls: VirtualTouchControls = VirtualTouchControls()

    /** Soft/hardware keyboard text buffer (chat, name entry). */
    public val textInput: TextInputBuffer = TextInputBuffer()

    private val scene = DemoScene()

    /** The scene input is consumed by; exposed for tests/diagnostics. */
    public val demoScene: DemoScene get() = scene

    /** TalkBack session: semantics tree, focus, actions, announcements. */
    public val talkBackHost: TalkBackHost = TalkBackHost(scene)

    /** Pure lifecycle/focus/surface coordinator fed by every callback. */
    public val lifecycleCoordinator: LifecycleCoordinator = LifecycleCoordinator()

    /** Last directive the coordinator produced (tests/diagnostics). */
    public var lastDirective: CoordinatorDirective? = null
        private set

    private val inputConsumer: GameInputConsumer = GameInputConsumer(scene)

    /** Last frame of consumed input and what it did (tests/diagnostics). */
    public var lastConsumed: ConsumedInput = ConsumedInput()
        private set

    /** True while a screen reader / touch exploration is active. */
    public var talkBackEnabled: Boolean = false
        private set

    /** Input devices currently connected (hotplug-tracked). */
    public var connectedInputDevices: Int = 0
        private set

    /** Last onTrimMemory level seen, -1 when none. */
    public var lastTrimLevel: Int = -1
        private set

    private var lastTalkBackSignature: String = ""

    private val renderer = SoftwareRenderer()
    private var surfaceHolder: SurfaceHolder? = null
    private var frameLoopRunning: Boolean = false
    private var sensorManager: SensorManager? = null
    private var lastGyroTimestampNanos: Long = 0L

    public override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val density = resources.displayMetrics.density
        runtime =
            AndroidRuntime(
                gestures =
                    GestureRecognizer(
                        tapSlopPx = 24f * density,
                        swipeMinDistancePx = 64f * density,
                        swipeMinVelocityPxPerSecond = 800f * density,
                    ),
            )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyPreferredRefreshRate()
        talkBackHost.strings = TalkBackStrings.forLanguage(currentLanguageTag())
        savedInstanceState?.let { restoreSceneState(it) }
        installTalkBackHierarchy()
        registerInputDeviceListener()
        registerPredictiveBack()
        refreshTalkBack(force = true)
        lastDirective = lifecycleCoordinator.onCreate(savedInstanceState != null)
    }

    private fun currentLanguageTag(): String = resources.configuration.locales[0]?.toLanguageTag() ?: "en"

    private fun restoreSceneState(state: Bundle) {
        val values =
            state
                .keySet()
                .filter { it.startsWith(SAVED_PREFIX) }
                .associate { it.removePrefix(SAVED_PREFIX) to (state.getString(it) ?: "") }
        if (values.isNotEmpty()) scene.restoreState(DemoSceneState.decode(values))
    }

    public override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        for ((key, value) in scene.snapshotState().encode()) {
            outState.putString(SAVED_PREFIX + key, value)
        }
    }

    public override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        talkBackHost.strings = TalkBackStrings.forLanguage(currentLanguageTag())
        refreshTalkBack(force = true)
        applyImmersiveMode()
        lastDirective = lifecycleCoordinator.onConfigurationChanged()
    }

    public override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        lastTrimLevel = level
        lastDirective = lifecycleCoordinator.onTrimMemory(lifecycleCoordinator.severityForTrimLevel(level))
        if (level >= TRIM_MEMORY_RUNNING_CRITICAL) {
            // Shed transient input state before the system kills us;
            // scene state survives via onSaveInstanceState.
            inputQueue.clear()
            virtualControls.reset()
        }
    }

    @Deprecated("Deprecated in Java")
    public override fun onBackPressed() {
        // Back is a game input (cancel), not an exit, while playing.
        feedKey(KeyEvent.KEYCODE_BACK, isDown = true, repeatCount = 0, metaState = 0, source = 0)
        feedKey(KeyEvent.KEYCODE_BACK, isDown = false, repeatCount = 0, metaState = 0, source = 0)
    }

    private fun registerPredictiveBack() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        onBackInvokedDispatcher.registerOnBackInvokedCallback(
            android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
        ) {
            feedKey(KeyEvent.KEYCODE_BACK, isDown = true, repeatCount = 0, metaState = 0, source = 0)
            feedKey(KeyEvent.KEYCODE_BACK, isDown = false, repeatCount = 0, metaState = 0, source = 0)
        }
    }

    public override fun onStart() {
        super.onStart()
        runtime.onStart()
        lastDirective = lifecycleCoordinator.onStart()
    }

    public override fun onResume() {
        super.onResume()
        runtime.onResume()
        lastDirective = lifecycleCoordinator.onResume()
        registerGyro()
        startFrameLoop()
    }

    public override fun onPause() {
        completeInput.onFocusLost()
        inputQueue.clear()
        virtualControls.reset()
        inputBridge.reset()
        unregisterGyro()
        stopFrameLoop()
        runtime.onPause()
        lastDirective = lifecycleCoordinator.onPause()
        super.onPause()
    }

    public override fun onStop() {
        runtime.onStop()
        lastDirective = lifecycleCoordinator.onStop()
        super.onStop()
    }

    public override fun onDestroy() {
        stopFrameLoop()
        runtime.onDestroy()
        lastDirective = lifecycleCoordinator.onDestroy()
        surfaceHolder = null
        super.onDestroy()
    }

    public override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        runtime.onWindowFocusChanged(hasFocus)
        lastDirective = lifecycleCoordinator.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            // Stuck-key guard: nothing stays held across focus loss.
            completeInput.onFocusLost()
            inputQueue.clear()
            virtualControls.reset()
            inputBridge.reset()
        }
        applyImmersiveMode()
    }

    // -- GameActivity surface callbacks -----------------------------------

    public override fun surfaceCreated(holder: SurfaceHolder) {
        super.surfaceCreated(holder)
        surfaceHolder = holder
        val frame = holder.surfaceFrame
        runtime.onSurfaceCreated(frame.width(), frame.height())
        lastDirective = lifecycleCoordinator.onSurfaceCreated(frame.width(), frame.height())
        scene.resize(frame.width(), frame.height())
        completeInput.resize(frame.width().toFloat(), frame.height().toFloat())
        refreshTalkBack(force = true)
        startFrameLoop()
    }

    public override fun surfaceChanged(
        holder: SurfaceHolder,
        format: Int,
        width: Int,
        height: Int,
    ) {
        super.surfaceChanged(holder, format, width, height)
        surfaceHolder = holder
        runtime.onSurfaceChanged(format, width, height)
        scene.resize(width, height)
        completeInput.resize(width.toFloat(), height.toFloat())
        refreshTalkBack(force = true)
    }

    public override fun surfaceRedrawNeeded(holder: SurfaceHolder) {
        super.surfaceRedrawNeeded(holder)
        surfaceHolder = holder
        drawFrame()
    }

    public override fun surfaceDestroyed(holder: SurfaceHolder) {
        completeInput.onFocusLost()
        inputQueue.clear()
        virtualControls.reset()
        runtime.onSurfaceDestroyed()
        if (surfaceHolder === holder) surfaceHolder = null
        super.surfaceDestroyed(holder)
    }

    // -- Frame loop ---------------------------------------------------------

    private fun startFrameLoop() {
        if (frameLoopRunning || runtime.isDestroyed) return
        frameLoopRunning = true
        Choreographer.getInstance().postFrameCallback(this)
    }

    private fun stopFrameLoop() {
        frameLoopRunning = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    public override fun doFrame(frameTimeNanos: Long) {
        if (!frameLoopRunning) return
        val steps = runtime.onFrame(frameTimeNanos)
        if (steps >= 0) {
            consumeQueuedInput()
            repeat(steps) { scene.step(runtime.clock.stepSeconds) }
            val gestures = runtime.gestures.onFrame(frameTimeNanos / 1_000_000L)
            gestures.forEach { scene.onGesture(it) }
            scene.setAttractor(runtime.gestures.primaryPosition())
            refreshTalkBack()
            drainTalkBackAnnouncements()
            drawFrame()
        }
        if (frameLoopRunning && !runtime.isDestroyed) {
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    /**
     * Drains queued complete-input into the scene once per frame:
     * edges fire actions, held values pan/zoom, wheel zooms, the
     * virtual stick merges with physical axes (stronger wins).
     */
    private fun consumeQueuedInput() {
        val (_, wheelY) = completeInput.drainWheel()
        if (wheelY != 0f) inputQueue.offerWheel(wheelY)
        var frame = inputQueue.drainFrame()
        if (virtualControls.stickActive) {
            val stick = virtualControls.stickAxes()
            frame =
                frame.copy(
                    axes =
                        frame.axes.copy(
                            moveX =
                                if (abs(stick.x) > abs(frame.axes.moveX)) {
                                    stick.x
                                } else {
                                    frame.axes.moveX
                                },
                            moveY =
                                if (abs(stick.y) > abs(frame.axes.moveY)) {
                                    stick.y
                                } else {
                                    frame.axes.moveY
                                },
                        ),
                )
        }
        if (frame != ControlFrame.NEUTRAL) {
            lastConsumed = inputConsumer.consume(frame, runtime.clock.stepSeconds.toFloat())
            if (lastConsumed.pauseToggled) {
                talkBackHost.enqueue(
                    TalkBackAnnouncement(
                        if (lastConsumed.nowPaused) {
                            talkBackHost.strings.pausedAnnouncement
                        } else {
                            talkBackHost.strings.resumedAnnouncement
                        },
                        AnnouncementPoliteness.ASSERTIVE,
                        coalesceKey = "pause",
                    ),
                )
            }
        }
    }

    // -- TalkBack virtual hierarchy -------------------------------------

    private fun installTalkBackHierarchy() {
        val decor = window.decorView
        decor.contentDescription = talkBackHost.strings.heading
        decor.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        decor.accessibilityDelegate =
            object : View.AccessibilityDelegate() {
                override fun getAccessibilityNodeProvider(host: View): AccessibilityNodeProvider = DemoNodeProvider()

                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: AccessibilityNodeInfo,
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = "android.view.ViewGroup"
                    info.contentDescription = talkBackHost.strings.heading
                    for (child in talkBackHost.tree.children) {
                        DemoSemantics.virtualId(child.id)?.let { info.addChild(host, it) }
                    }
                }
            }
        val manager = getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        talkBackEnabled = manager?.isEnabled == true && manager.isTouchExplorationEnabled
        manager?.addTouchExplorationStateChangeListener { enabled ->
            talkBackEnabled = enabled && manager.isEnabled
            if (talkBackEnabled) refreshTalkBack(force = true)
        }
    }

    /** Rebuilds semantics when scene state TalkBack speaks changed. */
    public fun refreshTalkBack(force: Boolean = false) {
        val signature =
            "${scene.paused}|${scene.burstCount}|${scene.zoomPercent().toInt()}|" +
                "${runtime.surfaceWidth}x${runtime.surfaceHeight}|${talkBackHost.strings.heading}"
        if (!force && signature == lastTalkBackSignature) return
        lastTalkBackSignature = signature
        talkBackHost.refresh(
            runtime.surfaceWidth,
            runtime.surfaceHeight,
            resources.displayMetrics.density,
        )
        if (talkBackEnabled) {
            try {
                window.decorView.sendAccessibilityEvent(
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                )
            } catch (error: IllegalStateException) {
                // Accessibility service went away between the enabled
                // check and the send (emulators report touch
                // exploration on with no service bound).
                talkBackEnabled = false
            }
        }
    }

    private fun drainTalkBackAnnouncements() {
        if (!talkBackEnabled) {
            talkBackHost.drainAnnouncements()
            return
        }
        for (announcement in talkBackHost.drainAnnouncements()) {
            try {
                window.decorView.announceForAccessibility(announcement.text)
            } catch (error: IllegalStateException) {
                talkBackEnabled = false
                return
            }
        }
    }

    /**
     * Materializes [TalkBackHost] nodes as real AccessibilityNodeInfos
     * and routes TalkBack actions back into the scene. This is the
     * only Android-bound TalkBack code; semantics live in the host.
     */
    private inner class DemoNodeProvider : AccessibilityNodeProvider() {
        @Suppress("DEPRECATION")
        override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? {
            val decor = window.decorView
            if (virtualViewId == HOST_VIEW_ID) {
                val info = AccessibilityNodeInfo.obtain(decor)
                info.className = "android.view.ViewGroup"
                info.contentDescription = talkBackHost.strings.heading
                for (child in talkBackHost.tree.children) {
                    DemoSemantics.virtualId(child.id)?.let { info.addChild(decor, it) }
                }
                return info
            }
            val nodeId = DemoSemantics.nodeId(virtualViewId) ?: return null
            val node = talkBackHost.node(nodeId) ?: return null
            val fields = TalkBackBridge.fieldsFor(node)
            val info = AccessibilityNodeInfo.obtain(decor, virtualViewId)
            info.className = fields.className
            info.contentDescription = fields.contentDescription
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                info.hintText = fields.hintText
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                info.stateDescription = fields.stateDescription
            }
            info.isEnabled = fields.isEnabled
            info.isFocusable = fields.isFocusable
            info.isClickable = fields.isClickable
            info.isAccessibilityFocused = talkBackHost.focusedNodeId == nodeId
            info.setParent(decor, HOST_VIEW_ID)
            info.setBoundsInParent(
                android.graphics.Rect(
                    node.bounds[0],
                    node.bounds[1],
                    node.bounds[2],
                    node.bounds[3],
                ),
            )
            info.setBoundsInScreen(
                android.graphics.Rect(
                    node.bounds[0],
                    node.bounds[1],
                    node.bounds[2],
                    node.bounds[3],
                ),
            )
            if (fields.rangeCurrent != null) {
                info.rangeInfo =
                    AccessibilityNodeInfo.RangeInfo.obtain(
                        AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT,
                        fields.rangeMin ?: 0f,
                        fields.rangeMax ?: 100f,
                        fields.rangeCurrent,
                    )
            }
            for (actionName in fields.actions) {
                when (actionName) {
                    "click" -> info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
                    "scroll_forward" ->
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
                    "scroll_backward" ->
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
                    "accessibility_focus" ->
                        info.addAction(
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS,
                        )
                }
            }
            if (node.role == "slider") {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
            }
            if (node.role == "heading" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.isHeading = true
            }
            if (node.id == DemoSemantics.STATUS_ID) {
                info.liveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            return info
        }

        override fun performAction(
            virtualViewId: Int,
            action: Int,
            arguments: Bundle?,
        ): Boolean {
            val nodeId = DemoSemantics.nodeId(virtualViewId) ?: return false
            val talkBackAction =
                when (action) {
                    AccessibilityNodeInfo.ACTION_CLICK -> TalkBackAction.CLICK
                    AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS ->
                        TalkBackAction.ACCESSIBILITY_FOCUS
                    AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS ->
                        TalkBackAction.CLEAR_ACCESSIBILITY_FOCUS
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> TalkBackAction.SCROLL_FORWARD
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> TalkBackAction.SCROLL_BACKWARD
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id ->
                        TalkBackAction.SET_PROGRESS
                    else -> return false
                }
            val progress =
                arguments?.getFloat(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE,
                )
            val result = talkBackHost.performAction(nodeId, talkBackAction, progress)
            if (result.handled) {
                refreshTalkBack(force = true)
                drainTalkBackAnnouncements()
                if (talkBackAction == TalkBackAction.ACCESSIBILITY_FOCUS) {
                    sendVirtualEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED)
                }
            }
            return result.handled
        }

        override fun findFocus(focus: Int): AccessibilityNodeInfo? {
            if (focus != AccessibilityNodeInfo.FOCUS_ACCESSIBILITY) return null
            val focused = talkBackHost.focusedNodeId ?: return null
            val virtualId = DemoSemantics.virtualId(focused) ?: return null
            return createAccessibilityNodeInfo(virtualId)
        }

        override fun findAccessibilityNodeInfosByText(
            text: String,
            virtualViewId: Int,
        ): List<AccessibilityNodeInfo> {
            if (text.isBlank()) return emptyList()
            return talkBackHost.tree.children
                .filter { it.label.contains(text, ignoreCase = true) }
                .mapNotNull { node ->
                    DemoSemantics.virtualId(node.id)?.let { createAccessibilityNodeInfo(it) }
                }
        }

        private fun sendVirtualEvent(
            virtualViewId: Int,
            eventType: Int,
        ) {
            val decor = window.decorView

            @Suppress("DEPRECATION")
            val event = AccessibilityEvent.obtain(eventType)
            event.setSource(decor, virtualViewId)
            event.className = "android.view.View"
            event.packageName = packageName
            try {
                decor.parent?.requestSendAccessibilityEvent(decor, event)
            } catch (error: IllegalStateException) {
                talkBackEnabled = false
            }
        }
    }

    // -- Input device hotplug --------------------------------------------

    private fun registerInputDeviceListener() {
        val manager = getSystemService(Context.INPUT_SERVICE) as? InputManager ?: return
        connectedInputDevices = InputDevice.getDeviceIds().size
        manager.registerInputDeviceListener(
            object : InputManager.InputDeviceListener {
                override fun onInputDeviceAdded(deviceId: Int) {
                    connectedInputDevices = InputDevice.getDeviceIds().size
                }

                override fun onInputDeviceRemoved(deviceId: Int) {
                    connectedInputDevices = InputDevice.getDeviceIds().size
                    // A removed gamepad must not leave buttons held.
                    runtime.gamepad.clear()
                    completeInput.onFocusLost()
                    inputQueue.clear()
                }

                override fun onInputDeviceChanged(deviceId: Int) {
                    connectedInputDevices = InputDevice.getDeviceIds().size
                }
            },
            null,
        )
    }

    // -- Complete-input conversion ----------------------------------------

    /** Feeds one key into the translator+queue; true when the game owns it. */
    public fun feedKey(
        keyCode: Int,
        isDown: Boolean,
        repeatCount: Int,
        metaState: Int,
        source: Int,
        unicodeChar: Int = 0,
    ): Boolean {
        val snapshot =
            completeInput.onKey(
                RawKeyEvent(
                    keyCode = keyCode,
                    isDown = isDown,
                    repeatCount = repeatCount,
                    metaState = metaState,
                    sourceMask = source,
                    unicodeChar = unicodeChar,
                ),
            )
        inputQueue.offer(snapshot)
        val controlId = AndroidKeyNames.controlIdFor(keyCode, source)
        return controlId.startsWith("pad.") ||
            inputQueue.bindings.actionFor(controlId) != null ||
            controlId in DIGITAL_CONTROLS
    }

    /** Converts a MotionEvent (history first) into translator batches. */
    public fun feedMotion(event: MotionEvent): InputSnapshot {
        var snapshot = completeInput.snapshot()
        for (batch in motionBatches(event)) {
            snapshot = completeInput.onMotion(batch)
            inputQueue.offer(snapshot)
        }
        return snapshot
    }

    private fun motionBatches(event: MotionEvent): List<RawMotionBatch> {
        val batches = mutableListOf<RawMotionBatch>()
        for (history in 0 until event.historySize) {
            batches +=
                RawMotionBatch(
                    action = MotionAction.MOVE,
                    actionPointerId = event.getPointerId(0),
                    pointers =
                        (0 until event.pointerCount).map { index ->
                            RawPointer(
                                pointerId = event.getPointerId(index),
                                position =
                                    Vec2(
                                        event.getHistoricalX(index, history),
                                        event.getHistoricalY(index, history),
                                    ),
                                tool = toolFor(event.getToolType(index)),
                                pressure = event.getHistoricalPressure(index, history),
                                buttonState = event.buttonState,
                            )
                        },
                    eventTimeMillis = event.getHistoricalEventTime(history),
                    sourceMask = event.source,
                )
        }
        batches +=
            RawMotionBatch(
                action = motionActionFor(event.actionMasked),
                actionPointerId = event.getPointerId(event.actionIndex),
                pointers =
                    (0 until event.pointerCount).map { index ->
                        RawPointer(
                            pointerId = event.getPointerId(index),
                            position = Vec2(event.getX(index), event.getY(index)),
                            tool = toolFor(event.getToolType(index)),
                            pressure = event.getPressure(index),
                            tiltRadians = event.getAxisValue(MotionEvent.AXIS_TILT, index),
                            orientationRadians = event.getOrientation(index),
                            hoverDistance = event.getAxisValue(MotionEvent.AXIS_DISTANCE, index),
                            buttonState = event.buttonState,
                        )
                    },
                eventTimeMillis = event.eventTime,
                sourceMask = event.source,
                axisValues = axisValuesFor(event),
            )
        return CompleteInputTranslator.expandHistorical(batches)
    }

    private fun axisValuesFor(event: MotionEvent): Map<String, Float> {
        val axes = mutableMapOf<String, Float>()
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
            axes["mouse.wheel_x"] = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
            axes["mouse.wheel_y"] = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
        }
        val isGamepad =
            event.source and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK ||
                event.source and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD
        if (isGamepad) {
            axes["pad.left_stick_x"] = event.getAxisValue(MotionEvent.AXIS_X)
            axes["pad.left_stick_y"] = event.getAxisValue(MotionEvent.AXIS_Y)
            axes["pad.right_stick_x"] = event.getAxisValue(MotionEvent.AXIS_Z)
            axes["pad.right_stick_y"] = event.getAxisValue(MotionEvent.AXIS_RZ)
            // Some pads report triggers as BRAKE/GAS instead.
            axes["pad.left_trigger"] =
                maxOf(
                    event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
                    event.getAxisValue(MotionEvent.AXIS_BRAKE),
                )
            axes["pad.right_trigger"] =
                maxOf(
                    event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
                    event.getAxisValue(MotionEvent.AXIS_GAS),
                )
            axes["pad.hat_x"] = event.getAxisValue(MotionEvent.AXIS_HAT_X)
            axes["pad.hat_y"] = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        }
        return axes
    }

    private fun toolFor(toolType: Int): RawTool =
        when (toolType) {
            MotionEvent.TOOL_TYPE_FINGER -> RawTool.FINGER
            MotionEvent.TOOL_TYPE_STYLUS -> RawTool.STYLUS
            MotionEvent.TOOL_TYPE_ERASER -> RawTool.ERASER
            MotionEvent.TOOL_TYPE_MOUSE -> RawTool.MOUSE
            else -> RawTool.UNKNOWN
        }

    private fun motionActionFor(actionMasked: Int): MotionAction =
        when (actionMasked) {
            MotionEvent.ACTION_DOWN -> MotionAction.DOWN
            MotionEvent.ACTION_POINTER_DOWN -> MotionAction.POINTER_DOWN
            MotionEvent.ACTION_POINTER_UP -> MotionAction.POINTER_UP
            MotionEvent.ACTION_UP -> MotionAction.UP
            MotionEvent.ACTION_CANCEL -> MotionAction.CANCEL
            MotionEvent.ACTION_HOVER_MOVE -> MotionAction.HOVER_MOVE
            MotionEvent.ACTION_HOVER_ENTER -> MotionAction.HOVER_ENTER
            MotionEvent.ACTION_HOVER_EXIT -> MotionAction.HOVER_EXIT
            MotionEvent.ACTION_SCROLL -> MotionAction.SCROLL
            MotionEvent.ACTION_BUTTON_PRESS -> MotionAction.BUTTON_PRESS
            MotionEvent.ACTION_BUTTON_RELEASE -> MotionAction.BUTTON_RELEASE
            else -> MotionAction.MOVE
        }

    private fun drawFrame() {
        val holder = surfaceHolder ?: return
        if (!runtime.canRender) return
        if (renderer.render(holder, scene.drawList())) {
            runtime.onFrameRendered()
        }
    }

    // -- Touch input --------------------------------------------------------

    public override fun onTouchEvent(event: MotionEvent): Boolean {
        feedMotion(event)
        feedVirtualControls(event)
        feedInputBridge(event)
        val gestures = mutableListOf<Gesture>()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val index = event.actionIndex
                gestures +=
                    runtime.gestures.onPointerEvent(
                        PointerEvent(
                            pointerId = event.getPointerId(index),
                            phase = PointerPhase.DOWN,
                            position = Vec2(event.getX(index), event.getY(index)),
                            timeMillis = event.eventTime,
                            pressure = event.getPressure(index),
                        ),
                    )
            }
            MotionEvent.ACTION_MOVE -> {
                for (index in 0 until event.pointerCount) {
                    gestures +=
                        runtime.gestures.onPointerEvent(
                            PointerEvent(
                                pointerId = event.getPointerId(index),
                                phase = PointerPhase.MOVE,
                                position = Vec2(event.getX(index), event.getY(index)),
                                timeMillis = event.eventTime,
                                pressure = event.getPressure(index),
                            ),
                        )
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val index = event.actionIndex
                gestures +=
                    runtime.gestures.onPointerEvent(
                        PointerEvent(
                            pointerId = event.getPointerId(index),
                            phase = PointerPhase.UP,
                            position = Vec2(event.getX(index), event.getY(index)),
                            timeMillis = event.eventTime,
                            pressure = event.getPressure(index),
                        ),
                    )
            }
            MotionEvent.ACTION_CANCEL -> {
                gestures +=
                    runtime.gestures.onPointerEvent(
                        PointerEvent(
                            pointerId = event.getPointerId(0),
                            phase = PointerPhase.CANCEL,
                            position = Vec2(event.x, event.y),
                            timeMillis = event.eventTime,
                        ),
                    )
            }
        }
        gestures.forEach { scene.onGesture(it) }
        scene.setAttractor(runtime.gestures.primaryPosition())
        return true
    }

    private fun feedVirtualControls(event: MotionEvent) {
        if (runtime.surfaceWidth <= 0 || runtime.surfaceHeight <= 0) return
        val index = event.actionIndex
        val normalized =
            Vec2(
                event.getX(index) / runtime.surfaceWidth,
                event.getY(index) / runtime.surfaceHeight,
            )
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN ->
                virtualControls.onPointer(
                    event.getPointerId(index),
                    normalized,
                    isDown = true,
                    isUp = false,
                )
            MotionEvent.ACTION_MOVE ->
                for (pointerIndex in 0 until event.pointerCount) {
                    virtualControls.onPointer(
                        event.getPointerId(pointerIndex),
                        Vec2(
                            event.getX(pointerIndex) / runtime.surfaceWidth,
                            event.getY(pointerIndex) / runtime.surfaceHeight,
                        ),
                        isDown = false,
                        isUp = false,
                    )
                }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP ->
                virtualControls.onPointer(
                    event.getPointerId(index),
                    normalized,
                    isDown = false,
                    isUp = true,
                )
            MotionEvent.ACTION_CANCEL -> virtualControls.reset()
        }
    }

    // -- Gamepad / keyboard input ------------------------------------------

    public override fun onKeyDown(
        keyCode: Int,
        event: KeyEvent,
    ): Boolean {
        val owned =
            feedKey(
                keyCode,
                isDown = true,
                repeatCount = event.repeatCount,
                metaState = event.metaState,
                source = event.source,
                unicodeChar = event.unicodeChar,
            )
        val button = gamepadButtonFor(keyCode)
        if (button != null && event.repeatCount == 0) {
            runtime.gamepad.setButton(button, down = true)
            return true
        }
        if (owned) return true
        // Text entry: printable keys commit, backspace deletes a
        // whole code point; game keys above never reach here.
        if (keyCode == KeyEvent.KEYCODE_DEL) {
            return textInput.deleteBeforeCursor()
        }
        if (event.unicodeChar > 0 && !event.isCtrlPressed && !event.isAltPressed) {
            textInput.commit(event.unicodeChar.toChar().toString())
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    public override fun onKeyUp(
        keyCode: Int,
        event: KeyEvent,
    ): Boolean {
        val owned =
            feedKey(
                keyCode,
                isDown = false,
                repeatCount = event.repeatCount,
                metaState = event.metaState,
                source = event.source,
            )
        val button = gamepadButtonFor(keyCode)
        if (button != null) {
            runtime.gamepad.setButton(button, down = false)
            return true
        }
        if (owned) return true
        return super.onKeyUp(keyCode, event)
    }

    public override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        // Hover/scroll/mouse-button events arrive here, not onTouchEvent.
        val handled = onGenericMotionEvent(event)
        return handled || super.dispatchGenericMotionEvent(event)
    }

    public override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        feedMotion(event)
        val isMouseOrStylus =
            event.source and InputDevice.SOURCE_MOUSE == InputDevice.SOURCE_MOUSE ||
                event.source and InputDevice.SOURCE_STYLUS == InputDevice.SOURCE_STYLUS
        if (isMouseOrStylus) return true
        val isGamepad =
            event.source and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK ||
                event.source and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD
        if (isGamepad && event.actionMasked == MotionEvent.ACTION_MOVE) {
            runtime.gamepad.setSticks(
                left =
                    Vec2(
                        event.getAxisValue(MotionEvent.AXIS_X),
                        event.getAxisValue(MotionEvent.AXIS_Y),
                    ),
                right =
                    Vec2(
                        event.getAxisValue(MotionEvent.AXIS_Z),
                        event.getAxisValue(MotionEvent.AXIS_RZ),
                    ),
            )
            runtime.gamepad.setTriggers(
                left = event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
                right = event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
            )
            inputBridge.onGamepadAxes(
                GamepadAxes(
                    leftX = event.getAxisValue(MotionEvent.AXIS_X),
                    leftY = event.getAxisValue(MotionEvent.AXIS_Y),
                    rightX = event.getAxisValue(MotionEvent.AXIS_Z),
                    rightY = event.getAxisValue(MotionEvent.AXIS_RZ),
                    leftTrigger = event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
                    rightTrigger = event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
                    hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X),
                    hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y),
                ),
            )
            val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
            val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
            runtime.gamepad.setButton(GamepadButton.DPAD_LEFT, hatX < -0.5f)
            runtime.gamepad.setButton(GamepadButton.DPAD_RIGHT, hatX > 0.5f)
            runtime.gamepad.setButton(GamepadButton.DPAD_UP, hatY < -0.5f)
            runtime.gamepad.setButton(GamepadButton.DPAD_DOWN, hatY > 0.5f)
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    private fun gamepadButtonFor(keyCode: Int): GamepadButton? =
        when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> GamepadButton.A
            KeyEvent.KEYCODE_BUTTON_B -> GamepadButton.B
            KeyEvent.KEYCODE_BUTTON_X -> GamepadButton.X
            KeyEvent.KEYCODE_BUTTON_Y -> GamepadButton.Y
            KeyEvent.KEYCODE_BUTTON_L1 -> GamepadButton.L1
            KeyEvent.KEYCODE_BUTTON_R1 -> GamepadButton.R1
            KeyEvent.KEYCODE_BUTTON_L2 -> GamepadButton.L2
            KeyEvent.KEYCODE_BUTTON_R2 -> GamepadButton.R2
            KeyEvent.KEYCODE_BUTTON_START -> GamepadButton.START
            KeyEvent.KEYCODE_BUTTON_SELECT -> GamepadButton.SELECT
            KeyEvent.KEYCODE_DPAD_UP -> GamepadButton.DPAD_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> GamepadButton.DPAD_DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> GamepadButton.DPAD_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> GamepadButton.DPAD_RIGHT
            KeyEvent.KEYCODE_BACK -> GamepadButton.BACK
            else -> null
        }

    // -- Gyroscope aim --------------------------------------------------------

    private fun registerGyro() {
        val manager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
        sensorManager = manager
        val gyro = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return
        lastGyroTimestampNanos = 0L
        manager.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME)
    }

    private fun unregisterGyro() {
        sensorManager?.unregisterListener(this)
        sensorManager = null
        lastGyroTimestampNanos = 0L
    }

    public override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_GYROSCOPE) return
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        if (!runtime.gyroAim.isCalibrated && runtime.gyroAim.isStill(x, y, z)) {
            runtime.gyroAim.calibrate(x, y, z)
        }
        val previous = lastGyroTimestampNanos
        lastGyroTimestampNanos = event.timestamp
        if (previous == 0L) return
        val dtSeconds = (event.timestamp - previous) / 1_000_000_000f
        if (dtSeconds <= 0f || dtSeconds > 0.1f) return
        inputBridge.onGyro(x, y, z, dtSeconds)
        @Suppress("DEPRECATION")
        val rotation = windowManager.defaultDisplay.rotation
        val delta = runtime.gyroAim.update(dtSeconds, x, y, z, rotation)
        if (delta != Vec2.ZERO) {
            scene.applyGyroAim(delta)
        }
    }

    public override fun onAccuracyChanged(
        sensor: Sensor,
        accuracy: Int,
    ) {
        // Gyro accuracy changes need no action; bias calibration absorbs drift.
    }

    // -- Display ------------------------------------------------------------

    private fun applyImmersiveMode() {
        val mode = DisplayPolicy.immersiveMode(runtime.hasWindowFocus)
        if (DisplayPolicy.usesInsetsController(Build.VERSION.SDK_INT)) {
            val controller = window.insetsController ?: return
            if (mode == DisplayPolicy.ImmersiveMode.STICKY) {
                controller.hide(WindowInsets.Type.systemBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                controller.show(WindowInsets.Type.systemBars())
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                if (mode == DisplayPolicy.ImmersiveMode.STICKY) {
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                        View.SYSTEM_UI_FLAG_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                        View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                } else {
                    View.SYSTEM_UI_FLAG_VISIBLE
                }
        }
    }

    private fun applyPreferredRefreshRate() {
        if (Build.VERSION.SDK_INT < DisplayPolicy.REFRESH_RATE_MIN_SDK) return
        val display =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display
            } else {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay
            } ?: return
        val rates = display.supportedModes.map { it.refreshRate }
        val preferred = DisplayPolicy.preferredRefreshRate(rates)
        val attributes = window.attributes
        attributes.preferredRefreshRate = preferred
        window.attributes = attributes
    }

    // -- Input bridge / haptics -------------------------------------------

    private fun feedInputBridge(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val index = event.actionIndex
                inputBridge.onPointerDown(
                    PointerSample(
                        pointerId = event.getPointerId(index),
                        position = Vec2(event.getX(index), event.getY(index)),
                        timeMillis = event.eventTime,
                        pressure = event.getPressure(index),
                        size = event.getSize(index),
                    ),
                )
            }
            MotionEvent.ACTION_MOVE -> {
                // Historical samples first: they carry the sub-frame motion
                // velocity tracking needs.
                for (history in 0 until event.historySize) {
                    for (index in 0 until event.pointerCount) {
                        inputBridge.onPointerSample(
                            PointerSample(
                                pointerId = event.getPointerId(index),
                                position =
                                    Vec2(
                                        event.getHistoricalX(index, history),
                                        event.getHistoricalY(index, history),
                                    ),
                                timeMillis = event.getHistoricalEventTime(history),
                                pressure = event.getHistoricalPressure(index, history),
                            ),
                        )
                    }
                }
                for (index in 0 until event.pointerCount) {
                    inputBridge.onPointerSample(
                        PointerSample(
                            pointerId = event.getPointerId(index),
                            position = Vec2(event.getX(index), event.getY(index)),
                            timeMillis = event.eventTime,
                            pressure = event.getPressure(index),
                            size = event.getSize(index),
                        ),
                    )
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                inputBridge.onPointerUp(event.getPointerId(event.actionIndex))
            }
            MotionEvent.ACTION_CANCEL -> {
                inputBridge.reset()
            }
        }
    }

    /**
     * Plays a named haptic pattern ("tap", "damage", ...) through the
     * device vibrator. No-op when haptics are disabled or unavailable.
     */
    public fun playHaptic(patternName: String) {
        val waveform = inputBridge.haptics.waveform(patternName) ?: return
        val vibrator: Vibrator? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val manager =
                    getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                manager?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        if (vibrator == null || !vibrator.hasVibrator()) return
        vibrator.vibrate(
            VibrationEffect.createWaveform(waveform.timingsMillis, waveform.amplitudes, -1),
        )
    }

    private companion object {
        const val HOST_VIEW_ID: Int = -1
        const val SAVED_PREFIX: String = "ma3d.scene."
        val DIGITAL_CONTROLS: Set<String> =
            setOf(
                "key.w",
                "key.a",
                "key.s",
                "key.d",
                "key.up",
                "key.down",
                "key.left",
                "key.right",
            )
    }
}
