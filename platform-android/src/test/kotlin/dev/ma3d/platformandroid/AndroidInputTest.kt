package dev.ma3d.platformandroid

import dev.ma3d.kmp.ActionEvaluator
import dev.ma3d.kmp.ActionMap
import dev.ma3d.kmp.InputDeviceKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class AndroidInputTest {
    @Test
    public fun keyCodesMapToSharedControls() {
        assertEquals("pad.a", AndroidKeyCodes.controlId(AndroidKeyCodes.KEYCODE_BUTTON_A))
        assertEquals("key.space", AndroidKeyCodes.controlId(AndroidKeyCodes.KEYCODE_SPACE))
        assertEquals("key.w", AndroidKeyCodes.controlId(51)) // KEYCODE_W
        assertEquals(InputDeviceKind.GAMEPAD, AndroidKeyCodes.deviceKind(AndroidKeyCodes.KEYCODE_BUTTON_X))
        assertEquals(InputDeviceKind.KEYBOARD, AndroidKeyCodes.deviceKind(AndroidKeyCodes.KEYCODE_SPACE))
        assertTrue(AndroidKeyCodes.isReserved(AndroidKeyCodes.KEYCODE_VOLUME_UP))
        assertNull(AndroidKeyCodes.bindingFor(AndroidKeyCodes.KEYCODE_VOLUME_DOWN))
        assertEquals("pad.start", AndroidKeyCodes.bindingFor(AndroidKeyCodes.KEYCODE_BUTTON_START)?.control)
    }

    @Test
    public fun gamepadProfilesAndPrompts() {
        val xbox = GamepadProfiles.identify(GamepadProfiles.VENDOR_MICROSOFT, 0x02FD, "Xbox Wireless")
        assertEquals(GamepadFamily.XBOX, xbox.family)
        val dualSense = GamepadProfiles.identify(GamepadProfiles.VENDOR_SONY, 0x0CE6, "DualSense")
        assertEquals("cross", GamepadProfiles.promptName(dualSense, "pad.a"))
        assertEquals("triangle", GamepadProfiles.promptName(dualSense, "pad.y"))
        val pro = GamepadProfiles.identify(GamepadProfiles.VENDOR_NINTENDO, 0x2009, "Pro Controller")
        assertTrue(pro.swapFaceButtons)
        // Position-normalized: Nintendo A (right) reads as pad.b position.
        assertEquals("pad.b", GamepadProfiles.normalizeFaceButton(pro, "pad.a"))
        assertEquals("pad.a", GamepadProfiles.normalizeFaceButton(pro, "pad.a", labelFaithful = true))
        val generic = GamepadProfiles.identify(0x1234, 0x5678, "Pad")
        assertEquals(GamepadFamily.GENERIC, generic.family)
    }

    @Test
    public fun translatorFeedsActionEvaluator() {
        val translator = AndroidInputTranslator()
        translator.onKey(AndroidKeyCodes.KEYCODE_BUTTON_A, pressed = true)
        translator.onAxis(AndroidAxes.AXIS_X, 0f)
        translator.onAxis(AndroidAxes.AXIS_Y, -1f) // stick pushed up: Android Y negative
        val evaluator = ActionEvaluator(ActionMap.gameplayDefaults())
        val values = evaluator.evaluate(translator.snapshot())
        assertTrue(values.getValue("jump").pressed)
        assertTrue(values.getValue("move").axisY > 0.9f, "up on stick is +Y in action space")
        // Hat switch drives dpad buttons.
        translator.onAxis(AndroidAxes.AXIS_HAT_X, 1f)
        assertEquals(1f, translator.snapshot()["pad.dpad_right"])
        translator.reset()
        assertTrue(translator.pressedControls().isEmpty())
    }

    @Test
    public fun gyroAimCalibrationAndRatchet() {
        val gyro = GyroAim(sensitivityDegreesPerTurn = 360f)
        repeat(40) { gyro.calibrate(Triple(0.01f, 0f, 0f)) }
        assertTrue(gyro.isCalibrated)
        // Landscape: rotation about device Z is yaw. 1 rad/s for 0.1s at
        // 360 deg/turn sensitivity ~= 5.7 degrees (smoothing reduces first step).
        var totalYaw = 0f
        repeat(20) {
            totalYaw += gyro.update(0.016f, Triple(0.01f, 0f, -1f), DisplayRotation.ROTATION_90).first
        }
        assertTrue(totalYaw > 5f, "yaw accumulated: $totalYaw")
        gyro.ratchet(held = true)
        val frozen = gyro.update(0.016f, Triple(0f, 0f, -1f), DisplayRotation.ROTATION_90)
        assertEquals(0f, frozen.first)
        gyro.ratchet(held = false)
        gyro.resetAim()
        assertEquals(0f, gyro.aimYawDegrees)
    }

    @Test
    public fun touchLayoutAndRuntime() {
        val layout = TouchControlLayout.twinStickDefaults()
        assertTrue(layout.outOfBounds(800f, 400f).isEmpty(), layout.outOfBounds(800f, 400f).toString())
        val encoded = layout.encode()
        assertEquals(encoded, TouchControlLayout.decode(encoded).encode())
        val runtime = TouchControlRuntime(layout, widthDp = 800f, heightDp = 400f)
        // Press jump button (bottom-right area).
        val jump = layout.control("touch.button_jump")!!
        val (jx, jy) = jump.centerDp(800f, 400f)
        assertEquals("touch.button_jump", runtime.onPointerDown(1, jx, jy))
        assertTrue(runtime.isPressed("touch.button_jump"))
        assertEquals(1f, runtime.rawValues()["touch.button_jump"])
        runtime.onPointerUp(1)
        assertFalse(runtime.isPressed("touch.button_jump"))
        // Floating joystick: origin where the thumb lands.
        assertEquals("touch.joystick_left", runtime.onPointerDown(2, 120f, 300f))
        runtime.onPointerMove(2, 190f, 300f)
        val (vx, vy) = runtime.joystickVector("touch.joystick_left")
        assertTrue(vx > 0.5f && kotlin.math.abs(vy) < 0.1f, "vector $vx,$vy")
        runtime.cancelAll()
        assertEquals(0, runtime.activePointerCount)
        // Overlap detection on a tiny surface.
        assertTrue(layout.overlapProblems(320f, 240f).isNotEmpty())
        // Layout edit is immutable.
        val moved = layout.moved("touch.button_jump", 120f, 240f)
        assertEquals(90f, layout.control("touch.button_jump")!!.offsetXDp)
        assertEquals(120f, moved.control("touch.button_jump")!!.offsetXDp)
    }

    @Test
    public fun hapticsModel() {
        val haptics = HapticsModel(intensity = 0.5f, cooldownMillis = 40)
        val compiled = haptics.compile("confirm", nowMillis = 1_000)
        assertNotNull(compiled)
        val (timings, amplitudes) = compiled
        assertEquals(4, timings.size)
        assertTrue(amplitudes[1] in 1..128)
        // Cooldown blocks immediate retrigger.
        assertNull(haptics.compile("confirm", nowMillis = 1_010))
        assertNotNull(haptics.compile("confirm", nowMillis = 1_100))
        haptics.enabled = false
        assertNull(haptics.compile("tap", nowMillis = 2_000))
        assertTrue(haptics.validatePatterns().isEmpty())
        assertEquals(15L, haptics.totalDurationMillis("tap"))
    }

    @Test
    public fun displayModeAndFramePacing() {
        val modes =
            listOf(
                DisplayModeModel(1, 2400, 1080, 60f),
                DisplayModeModel(2, 2400, 1080, 120f),
                DisplayModeModel(3, 1600, 720, 120f),
            )
        assertEquals(2, DisplayModeSelection.choose(modes, RefreshRatePreference.MAXIMUM)?.modeId)
        assertEquals(1, DisplayModeSelection.choose(modes, RefreshRatePreference.BATTERY_SAVER)?.modeId)
        assertEquals(2, DisplayModeSelection.choose(modes, RefreshRatePreference.MATCH_SIMULATION, 60)?.modeId)
        assertNull(DisplayModeSelection.choose(listOf(modes[0]), RefreshRatePreference.MAXIMUM))

        val pacing = FramePacingModel(refreshRateHz = 60f)
        val interval = pacing.frameIntervalNanos
        assertEquals(
            FramePacingVerdict.ON_TIME,
            pacing.recordFrame(vsyncNanos = 0, presentedNanos = interval / 2),
        )
        assertEquals(
            FramePacingVerdict.JANK,
            pacing.recordFrame(vsyncNanos = interval, presentedNanos = interval + interval * 3),
        )
        assertTrue(pacing.jankPercent > 0)
        assertTrue(pacing.submissionDeadlineNanos(0) < interval)
    }

    @Test
    public fun storagePermissionsAndLifecyclePolicy() {
        val storage = StorageLayout("dev.ma3d.game", apiLevel = 34)
        assertTrue(storage.scopedStorageEnforced)
        assertEquals("files/slot-0.ma3dsave", storage.relativePath(StorageArea.INTERNAL_PRIVATE, "slot-0.ma3dsave"))
        assertEquals(
            "delete-temp-keep-slot",
            AtomicSaveProtocol.recoveryAction(slotExists = true, tempExists = true),
        )
        assertEquals("none", AtomicSaveProtocol.recoveryAction(slotExists = true, tempExists = false))

        val flow = PermissionFlow()
        assertEquals(
            PermissionFlow.NextStep.NOT_NEEDED_AT_THIS_API,
            flow.nextStep(AndroidPermission.POST_NOTIFICATIONS, apiLevel = 32, shouldShowRationale = false),
        )
        assertEquals(
            PermissionFlow.NextStep.ASK_DIRECTLY,
            flow.nextStep(AndroidPermission.POST_NOTIFICATIONS, apiLevel = 34, shouldShowRationale = false),
        )
        flow.record(AndroidPermission.POST_NOTIFICATIONS, PermissionState.DENIED)
        assertEquals(
            PermissionFlow.NextStep.SHOW_RATIONALE_THEN_ASK,
            flow.nextStep(AndroidPermission.POST_NOTIFICATIONS, apiLevel = 34, shouldShowRationale = true),
        )
        flow.record(AndroidPermission.POST_NOTIFICATIONS, PermissionState.DENIED_PERMANENTLY)
        assertEquals(
            PermissionFlow.NextStep.OPEN_SETTINGS,
            flow.nextStep(AndroidPermission.POST_NOTIFICATIONS, apiLevel = 34, shouldShowRationale = false),
        )

        assertTrue(LifecycleStatePolicy.validateBundle(mapOf("scene-id" to "level1")).isEmpty())
        assertTrue(LifecycleStatePolicy.validateBundle(mapOf("whole-save" to "x")).isNotEmpty())
        assertEquals(OrientationPolicy.LANDSCAPE_LOCKED, OrientationSelection.forGame(false, false))
        assertEquals(OrientationPolicy.SENSOR, OrientationSelection.forStudio())
        val hot = BatteryState(levelPercent = 50, charging = false, thermalState = ThermalState.SEVERE)
        assertNotNull(ThermalGuardrails.advice(hot, "es"))
        assertEquals(30, ThermalGuardrails.refreshCapHz(hot))
    }
}
