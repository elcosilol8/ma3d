package dev.ma3d.android

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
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
import com.google.androidgamesdk.GameActivity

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
 * - immersive mode, keep-screen-on and refresh-rate preference come
 *   from [DisplayPolicy].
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
public class MainActivity :
    GameActivity(),
    Choreographer.FrameCallback,
    SensorEventListener {
    /** Runtime state machine; created in [onCreate] with density scaling. */
    public lateinit var runtime: AndroidRuntime
        private set

    /** Pure input bridge: multitouch velocity, gamepad shaping, gyro, haptics. */
    public val inputBridge: InputBridge = InputBridge()

    private val scene = DemoScene()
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
    }

    public override fun onStart() {
        super.onStart()
        runtime.onStart()
    }

    public override fun onResume() {
        super.onResume()
        runtime.onResume()
        registerGyro()
        startFrameLoop()
    }

    public override fun onPause() {
        inputBridge.reset()
        unregisterGyro()
        stopFrameLoop()
        runtime.onPause()
        super.onPause()
    }

    public override fun onStop() {
        runtime.onStop()
        super.onStop()
    }

    public override fun onDestroy() {
        stopFrameLoop()
        runtime.onDestroy()
        surfaceHolder = null
        super.onDestroy()
    }

    public override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        runtime.onWindowFocusChanged(hasFocus)
        applyImmersiveMode()
    }

    // -- GameActivity surface callbacks -----------------------------------

    public override fun surfaceCreated(holder: SurfaceHolder) {
        super.surfaceCreated(holder)
        surfaceHolder = holder
        val frame = holder.surfaceFrame
        runtime.onSurfaceCreated(frame.width(), frame.height())
        scene.resize(frame.width(), frame.height())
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
    }

    public override fun surfaceRedrawNeeded(holder: SurfaceHolder) {
        super.surfaceRedrawNeeded(holder)
        surfaceHolder = holder
        drawFrame()
    }

    public override fun surfaceDestroyed(holder: SurfaceHolder) {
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
            repeat(steps) { scene.step(runtime.clock.stepSeconds) }
            val gestures = runtime.gestures.onFrame(frameTimeNanos / 1_000_000L)
            gestures.forEach { scene.onGesture(it) }
            scene.setAttractor(runtime.gestures.primaryPosition())
            drawFrame()
        }
        if (frameLoopRunning && !runtime.isDestroyed) {
            Choreographer.getInstance().postFrameCallback(this)
        }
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

    // -- Gamepad / keyboard input ------------------------------------------

    public override fun onKeyDown(
        keyCode: Int,
        event: KeyEvent,
    ): Boolean {
        val button = gamepadButtonFor(keyCode)
        if (button != null && event.repeatCount == 0) {
            runtime.gamepad.setButton(button, down = true)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    public override fun onKeyUp(
        keyCode: Int,
        event: KeyEvent,
    ): Boolean {
        val button = gamepadButtonFor(keyCode)
        if (button != null) {
            runtime.gamepad.setButton(button, down = false)
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    public override fun onGenericMotionEvent(event: MotionEvent): Boolean {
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
}
