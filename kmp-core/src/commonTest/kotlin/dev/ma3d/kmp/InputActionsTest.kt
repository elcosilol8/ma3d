package dev.ma3d.kmp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class InputActionsTest {
    @Test
    public fun bindingEncodeParseRoundTrip() {
        val binding =
            InputBinding(
                InputDeviceKind.KEYBOARD,
                "key.w",
                modifiers = setOf("key.shift_left"),
                scale = -1f,
                part = 1,
            )
        assertEquals(binding, InputBinding.parse(binding.encode()))
        val plain = InputBinding(InputDeviceKind.GAMEPAD, "pad.a")
        assertEquals("gamepad:pad.a", plain.encode())
        assertEquals(plain, InputBinding.parse("gamepad:pad.a"))
    }

    @Test
    public fun gameplayDefaultsCoverDesktopAndAndroid() {
        val map = ActionMap.gameplayDefaults()
        assertTrue(map.unboundActions().isEmpty())
        assertTrue(map.conflicts().isEmpty(), "defaults must not conflict: ${map.conflicts()}")
        val devices =
            map.definitions
                .flatMap { map.bindingsFor(it.id) }
                .map { it.device }
                .toSet()
        assertEquals(InputDeviceKind.entries.toSet(), devices)
        // Same button in different contexts is not a conflict.
        assertTrue(map.bindingsFor("jump").any { it.control == "pad.a" })
        assertTrue(map.bindingsFor("confirm").any { it.control == "pad.a" })
    }

    @Test
    public fun actionMapTextRoundTrip() {
        val map = ActionMap.gameplayDefaults()
        val decoded = ActionMap.decode(map.encode())
        assertEquals(map.encode(), decoded.encode())
    }

    @Test
    public fun remapPolicies() {
        val map = ActionMap.gameplayDefaults()
        val space = InputBinding(InputDeviceKind.KEYBOARD, "key.space")
        // Reject: space belongs to jump in gameplay context.
        val (rejectedMap, rejected) = map.remap("fire", space, RemapPolicy.REJECT_ON_CONFLICT)
        assertTrue(rejected is RemapResult.Conflict)
        assertEquals(map.encode(), rejectedMap.encode())
        // Replace steals it.
        val (replacedMap, replaced) = map.remap("fire", space, RemapPolicy.REPLACE)
        assertTrue(replaced is RemapResult.Applied)
        assertEquals(listOf("jump"), (replaced as RemapResult.Applied).displaced)
        assertFalse(replacedMap.bindingsFor("jump").contains(space))
        assertTrue(replacedMap.bindingsFor("fire").contains(space))
        // Swap trades slots.
        val fireSlot0 = map.bindingsFor("fire")[0]
        val (swappedMap, swapped) = map.remap("fire", space, RemapPolicy.SWAP, slotIndex = 0)
        assertTrue(swapped is RemapResult.Applied)
        assertTrue(swappedMap.bindingsFor("jump").contains(fireSlot0))
        assertTrue(swappedMap.bindingsFor("fire").contains(space))
        // Unknown action rejected, not thrown.
        val (_, unknown) = map.remap("nope", space)
        assertTrue(unknown is RemapResult.Rejected)
    }

    @Test
    public fun evaluatorButtonsAxesAndContexts() {
        val evaluator = ActionEvaluator(ActionMap.gameplayDefaults())
        var values = evaluator.evaluate(mapOf("key.w" to 1f, "key.d" to 1f, "key.space" to 1f), dtSeconds = 0.016f)
        assertTrue(values.getValue("jump").pressed)
        assertTrue(values.getValue("jump").justPressed)
        // Diagonal WASD normalized to unit magnitude.
        val move = values.getValue("move")
        assertTrue(move.axisX > 0.7f && move.axisY > 0.7f)
        assertTrue(move.axisX * move.axisX + move.axisY * move.axisY <= 1.001f)
        values = evaluator.evaluate(mapOf("key.space" to 1f), dtSeconds = 0.016f)
        assertTrue(values.getValue("jump").pressed)
        assertFalse(values.getValue("jump").justPressed)
        assertTrue(values.getValue("jump").heldSeconds > 0f)
        values = evaluator.evaluate(emptyMap())
        assertTrue(values.getValue("jump").justReleased)
        // Menu context: confirm live, jump released.
        evaluator.setActiveContexts(setOf("menu"))
        values = evaluator.evaluate(mapOf("key.space" to 1f))
        assertTrue(values.getValue("confirm").pressed)
        assertFalse(values.getValue("jump").pressed)
    }

    @Test
    public fun evaluatorStickAndChordShadowing() {
        val definitions =
            listOf(
                ActionDefinition("move", ActionKind.AXIS_2D),
                ActionDefinition("walk", ActionKind.BUTTON),
                ActionDefinition("sprint_forward", ActionKind.BUTTON),
            )
        val map =
            ActionMap(
                definitions,
                mapOf(
                    "move" to listOf(InputBinding(InputDeviceKind.GAMEPAD, "pad.left_stick")),
                    "walk" to listOf(InputBinding(InputDeviceKind.KEYBOARD, "key.w")),
                    "sprint_forward" to
                        listOf(
                            InputBinding(
                                InputDeviceKind.KEYBOARD,
                                "key.w",
                                modifiers = setOf("key.shift_left"),
                            ),
                        ),
                ),
            )
        assertEquals(1, map.shadowedBindings().size)
        val evaluator = ActionEvaluator(map)
        var values =
            evaluator.evaluate(
                mapOf("pad.left_stick_x" to 0.6f, "pad.left_stick_y" to 0.8f, "key.w" to 1f),
            )
        assertEquals(0.6f, values.getValue("move").axisX, 0.001f)
        assertTrue(values.getValue("walk").pressed)
        values = evaluator.evaluate(mapOf("key.w" to 1f, "key.shift_left" to 1f))
        assertFalse(values.getValue("walk").pressed, "chord shadows plain binding")
        assertTrue(values.getValue("sprint_forward").pressed)
    }

    @Test
    public fun axisProcessing() {
        assertEquals(0f, AxisProcessing.axialDeadzone(0.1f, 0.15f))
        assertEquals(1f, AxisProcessing.axialDeadzone(1f, 0.15f), 0.001f)
        val (x, y) = AxisProcessing.radialDeadzone(0.05f, 0.05f, 0.15f)
        assertEquals(0f, x)
        assertEquals(0f, y)
        val (rx, ry) = AxisProcessing.radialDeadzone(1f, 0f, 0.15f)
        assertEquals(1f, rx, 0.001f)
        assertEquals(0f, ry, 0.001f)
        assertEquals(0.25f, AxisProcessing.responseCurve(0.5f, 2f), 0.001f)
        assertEquals(-0.25f, AxisProcessing.responseCurve(-0.5f, 2f), 0.001f)
        assertTrue(AxisProcessing.triggerPressed(0.6f, wasPressed = false))
        assertTrue(AxisProcessing.triggerPressed(0.4f, wasPressed = true))
        assertFalse(AxisProcessing.triggerPressed(0.4f, wasPressed = false))
        val calibration =
            StickCalibration.fromSamples(
                resting = listOf(0.02f to -0.01f, 0.04f to 0.01f),
                extremes = listOf(0.93f to 0f, 0f to 0.89f),
            )
        val (cx, cy) = calibration.apply(0.03f, 0f)
        assertTrue(kotlin.math.abs(cx) < 0.05f && kotlin.math.abs(cy) < 0.05f)
    }

    @Test
    public fun remapCaptureSession() {
        val session = RemapCaptureSession(timeoutMillis = 5_000)
        session.begin("jump", slotIndex = 0, nowMillis = 1_000)
        // Axis noise does not capture.
        assertEquals(null, session.onRawInput(InputDeviceKind.GAMEPAD, "pad.left_stick_x", 0.3f, 1_100))
        // Escape cancels.
        assertEquals(null, session.onRawInput(InputDeviceKind.KEYBOARD, "key.escape", 1f, 1_200))
        assertTrue(session.state is CaptureState.Cancelled)
        // Remapping cancel itself accepts Escape.
        session.begin("cancel", slotIndex = null, nowMillis = 2_000)
        val captured = session.onRawInput(InputDeviceKind.KEYBOARD, "key.escape", 1f, 2_100)
        assertEquals("key.escape", captured?.control)
        // Timeout.
        session.begin("fire", slotIndex = null, nowMillis = 3_000)
        assertTrue(session.tick(9_000) is CaptureState.Cancelled)
    }

    @Test
    public fun platformRolloutDecisions() {
        assertEquals(
            listOf(PlatformKind.DESKTOP_JVM, PlatformKind.ANDROID),
            PlatformRollout.firstClassPlatforms(),
        )
        assertTrue(PlatformRollout.shipsBeforeOrWith(PlatformKind.WEB_WASM, PlatformKind.IOS))
        assertEquals(SupportTier.FINAL, PlatformRollout.profile(PlatformKind.IOS).tier)
        assertTrue(PlatformRollout.profile(PlatformKind.ANDROID).hasGyro)
        assertFalse(PrivacyContract.TELEMETRY_ENABLED)
        assertFalse(PrivacyContract.isAllowedTransfer("save-games", userInitiated = false))
        assertTrue(PrivacyContract.isAllowedTransfer("save-games", userInitiated = true))
    }

    @Test
    public fun androidApiCapabilitiesAndRendererChoice() {
        val api24 = AndroidApiCapabilities.forApiLevel(24)
        assertEquals("1.0", api24.vulkanVersion)
        assertFalse(api24.scopedStorageEnforced)
        val api35 = AndroidApiCapabilities.forApiLevel(35)
        assertEquals("1.1", api35.vulkanVersion)
        assertTrue(api35.supports16KbPages)
        assertTrue(AndroidApiCapabilities.isSupported(24))
        assertFalse(AndroidApiCapabilities.isSupported(23))
        val phone =
            DeviceProfile(
                platform = PlatformKind.ANDROID,
                apiLevel = 34,
                abis = listOf(AndroidAbi.ARMEABI_V7A, AndroidAbi.ARM64_V8A),
                ramMegabytes = 8192,
                vulkanSupported = true,
                refreshRateHz = 120f,
            )
        assertEquals(AndroidAbi.ARM64_V8A, phone.preferredAbi())
        assertEquals("vulkan", RendererSelection.choose(phone).backend)
        assertEquals(QualityTier.ULTRA, QualityTiers.initialTier(phone))
        val oldPhone = phone.copy(apiLevel = 24, ramMegabytes = 2048, vulkanSupported = false, refreshRateHz = 60f)
        assertEquals("opengl-es", RendererSelection.choose(oldPhone).backend)
        assertEquals(QualityTier.LOW, QualityTiers.initialTier(oldPhone))
    }

    @Test
    public fun saveSlotPolicy() {
        val policy = SaveSlotPolicy(slotCount = 4)
        assertEquals("slot-0.ma3dsave", policy.slotFileName(0))
        assertEquals("autosave.ma3dsave", policy.slotFileName(3))
        assertTrue(policy.isAutosave(3))
        assertEquals("slot-1.ma3dsave.tmp", policy.tempFileName(1))
    }
}
