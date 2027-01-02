package dev.ma3d.platformandroid

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class AndroidDeviceWiringTest {
    private fun gamepad(
        deviceId: Int,
        vendorId: Int = 1118,
        productId: Int = 654,
    ): ConnectedDevice =
        ConnectedDevice(
            deviceId = deviceId,
            name = "Pad $deviceId",
            vendorId = vendorId,
            productId = productId,
            capabilities =
                DeviceCapabilities.fromSourceMask(
                    DeviceCapabilities.SOURCE_GAMEPAD or
                        DeviceCapabilities.SOURCE_JOYSTICK,
                    hasVibrator = true,
                ),
        )

    @Test
    public fun sourceMaskDecoding() {
        val pad =
            DeviceCapabilities.fromSourceMask(
                DeviceCapabilities.SOURCE_GAMEPAD or DeviceCapabilities.SOURCE_JOYSTICK,
            )
        assertTrue(pad.isGamepad)
        assertTrue(pad.isJoystick)
        assertTrue(pad.isPlayerDevice)
        val keyboard =
            DeviceCapabilities.fromSourceMask(DeviceCapabilities.SOURCE_KEYBOARD)
        assertTrue(keyboard.isKeyboard)
        assertFalse(keyboard.isPlayerDevice)
        val stylus =
            DeviceCapabilities.fromSourceMask(
                DeviceCapabilities.SOURCE_STYLUS or
                    DeviceCapabilities.SOURCE_TOUCHSCREEN,
            )
        assertTrue(stylus.isStylus)
        assertTrue(stylus.isTouchscreen)
    }

    @Test
    public fun hotplugSlotsAndReconnectReclaimsSlot() {
        val registry = InputDeviceRegistry()
        registry.onDeviceAdded(gamepad(10))
        registry.onDeviceAdded(gamepad(11, productId = 999))
        assertEquals(0, registry.playerSlot(10))
        assertEquals(1, registry.playerSlot(11))
        val removed = registry.onDeviceRemoved(10)
        assertEquals(0, removed.freedPlayerSlot)
        assertTrue(removed.mustClearHeldInput)
        assertNull(registry.playerSlot(10))
        // Same pad reconnects with a new device id: same player slot.
        registry.onDeviceAdded(gamepad(42))
        assertEquals(0, registry.playerSlot(42))
        assertEquals(42, registry.deviceForPlayer(0)?.deviceId)
        assertTrue(registry.hasExternalControls())
        // Removing an unknown device is a no-op.
        assertNull(registry.onDeviceRemoved(777).removed)
    }

    @Test
    public fun motionRangeNormalizationWithFlatAndFuzz() {
        val stick =
            MotionRangeModel(axis = 0, min = -1f, max = 1f, flat = 0.1f, fuzz = 0.02f)
        assertEquals(0f, stick.normalize(0.05f))
        assertEquals(0f, stick.normalize(-0.12f))
        assertEquals(1f, stick.normalize(1f), 0.001f)
        assertEquals(-1f, stick.normalize(-1f), 0.001f)
        assertTrue(stick.normalize(0.56f) in 0.49f..0.51f)
        val trigger = MotionRangeModel(axis = 17, min = 0f, max = 1f, flat = 0.05f)
        assertEquals(0f, trigger.normalize(0.03f))
        assertEquals(1f, trigger.normalize(1f), 0.001f)
        // Non-normalized hardware range (some pads report 0..255).
        val raw = MotionRangeModel(axis = 0, min = 0f, max = 255f)
        assertEquals(0.5f, raw.normalize(127.5f), 0.01f)
    }

    @Test
    public fun insetsSafeRectAndIme() {
        val insets =
            WindowInsetsModel(
                systemTop = 80,
                systemBottom = 120,
                cutoutLeft = 90,
                imeBottom = 900,
                imeVisible = true,
            )
        val safe = insets.safeRect(2400, 1080)
        assertEquals(listOf(90, 80, 2400, 960), safe.toList())
        assertEquals(180, insets.visibleHeightAboveIme(1080))
        assertFalse(insets.isCramped(2400, 1080))
        assertTrue(
            WindowInsetsModel(systemTop = 500, systemBottom = 500)
                .isCramped(1080, 1080),
        )
    }

    @Test
    public fun savedStateCodecRoundTripAndCorruption() {
        val values =
            mapOf(
                "scene.zoom" to "1.4",
                "player.name" to "a=b\nc\\d",
                "paused" to "true",
            )
        val encoded = SavedStateCodec.encode(values)
        assertEquals(values, SavedStateCodec.decode(encoded))
        assertEquals(emptyMap(), SavedStateCodec.decode(SavedStateCodec.encode(emptyMap())))
        // Corruption and foreign versions decode to null, never crash.
        assertNull(SavedStateCodec.decode(encoded.replace("1.4", "9.9")))
        assertNull(SavedStateCodec.decode("ma3d-state-v99\nx=1\nchecksum=00000000"))
        assertNull(SavedStateCodec.decode(""))
        assertNull(SavedStateCodec.decode("garbage"))
    }

    @Test
    public fun pressurePolicyShedsInOrder() {
        assertTrue(PressurePolicy.forTrimLevel(0).isEmpty())
        assertEquals(
            listOf(ShedAction.CLEAR_INPUT_STATE),
            PressurePolicy.forTrimLevel(PressurePolicy.TRIM_UI_HIDDEN),
        )
        val complete = PressurePolicy.forTrimLevel(PressurePolicy.TRIM_COMPLETE)
        assertEquals(ShedAction.SAVE_AND_EXIT, complete.last())
        assertEquals(1f, PressurePolicy.renderScaleForThermal(ThermalState.NONE))
        assertTrue(
            PressurePolicy.renderScaleForThermal(ThermalState.CRITICAL) < 0.6f,
        )
        assertEquals(
            30,
            PressurePolicy.frameCapFor(ThermalState.CRITICAL, 90, true, 120),
        )
        assertEquals(
            30,
            PressurePolicy.frameCapFor(ThermalState.NONE, 10, false, 120),
        )
        assertEquals(
            120,
            PressurePolicy.frameCapFor(ThermalState.NONE, 90, true, 120),
        )
    }

    @Test
    public fun refreshRateNegotiationAvoidsJudder() {
        val supported = listOf(60f, 90f, 120f)
        assertEquals(
            120f,
            RefreshRateNegotiation.choose(supported, simulationHz = 60, capHz = 120),
        )
        assertEquals(
            60f,
            RefreshRateNegotiation.choose(supported, simulationHz = 60, capHz = 60),
        )
        assertTrue(RefreshRateNegotiation.isJudderFree(120f, 60))
        assertFalse(RefreshRateNegotiation.isJudderFree(90f, 60))
        assertEquals(
            60f,
            RefreshRateNegotiation.choose(emptyList(), simulationHz = 60, capHz = 120),
        )
    }
}
