package dev.ma3d.kmp

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class VirtualInputTest {
    @Test
    public fun faceButtonGlyphsFollowPositionPerFamily() {
        assertEquals("A", GlyphCatalog.glyphFor("pad.a", GlyphFamily.XBOX).label)
        assertEquals("Cross", GlyphCatalog.glyphFor("pad.a", GlyphFamily.PLAYSTATION).label)
        assertEquals("B", GlyphCatalog.glyphFor("pad.a", GlyphFamily.NINTENDO).label)
        assertEquals("A", GlyphCatalog.glyphFor("pad.east", GlyphFamily.NINTENDO).label)
        assertEquals("L1", GlyphCatalog.glyphFor("pad.left_bumper", GlyphFamily.PLAYSTATION).label)
        assertEquals("ZL", GlyphCatalog.glyphFor("pad.l2", GlyphFamily.NINTENDO).label)
        assertEquals("Space", GlyphCatalog.glyphFor("key.space", GlyphFamily.KEYBOARD_MOUSE).label)
        assertEquals("Jump", GlyphCatalog.glyphFor("touch.button_jump", GlyphFamily.TOUCH).label)
    }

    @Test
    public fun unknownGlyphFallsBackToText() {
        val glyph = GlyphCatalog.glyphFor("pad.paddle_left", GlyphFamily.XBOX)
        assertTrue(glyph.isFallback)
        assertEquals("Paddle Left", glyph.label)
    }

    @Test
    public fun promptPrefersMatchingDeviceBinding() {
        val bindings =
            listOf(
                InputBinding(InputDeviceKind.KEYBOARD, "key.space"),
                InputBinding(InputDeviceKind.GAMEPAD, "pad.a"),
                InputBinding(InputDeviceKind.TOUCH, "touch.button_jump"),
            )
        assertEquals("A", GlyphCatalog.promptFor(bindings, GlyphFamily.XBOX)?.label)
        assertEquals("Space", GlyphCatalog.promptFor(bindings, GlyphFamily.KEYBOARD_MOUSE)?.label)
        assertEquals("Jump", GlyphCatalog.promptFor(bindings, GlyphFamily.TOUCH)?.label)
        assertNull(GlyphCatalog.promptFor(emptyList(), GlyphFamily.XBOX))
    }

    @Test
    public fun lastDeviceTrackerSwitchesWithGyroHysteresis() {
        val tracker = LastDeviceTracker()
        assertEquals(GlyphFamily.TOUCH, tracker.family)
        assertTrue(
            tracker.onActivity(InputDeviceKind.GAMEPAD, 1f, 100L, GlyphFamily.PLAYSTATION),
        )
        assertEquals(GlyphFamily.PLAYSTATION, tracker.family)
        // Small gyro noise must not steal the prompt from the gamepad.
        assertFalse(tracker.onActivity(InputDeviceKind.GYRO, 0.1f, 200L))
        assertEquals(GlyphFamily.PLAYSTATION, tracker.family)
        assertTrue(tracker.onActivity(InputDeviceKind.KEYBOARD, 1f, 300L))
        assertEquals(GlyphFamily.KEYBOARD_MOUSE, tracker.family)
        assertEquals(2, tracker.switchCount)
    }

    @Test
    public fun scaledRadialDeadzoneRescalesToFullDeflection() {
        val config = StickShapingConfig(innerDeadzone = 0.2f, outerDeadzone = 0.9f)
        assertEquals(Vec2f.ZERO, StickShaping.shape(Vec2f(0.1f, 0f), config))
        val full = StickShaping.shape(Vec2f(1f, 0f), config)
        assertTrue(abs(full.x - 1f) < 0.001f, "full deflection reaches 1: $full")
        val half = StickShaping.shape(Vec2f(0.55f, 0f), config)
        assertTrue(abs(half.x - 0.5f) < 0.01f, "midpoint rescales linearly: $half")
        // Direction is preserved on diagonals.
        val diagonal = StickShaping.shape(Vec2f(0.6f, 0.6f), config)
        assertTrue(abs(diagonal.x - diagonal.y) < 0.001f)
        assertTrue(diagonal.length() <= 1f)
    }

    @Test
    public fun axialAndHybridModesDifferOnDiagonals() {
        val axial =
            StickShaping.shape(
                Vec2f(0.15f, 0.9f),
                StickShapingConfig(innerDeadzone = 0.2f, mode = DeadzoneMode.AXIAL),
            )
        assertEquals(0f, axial.x)
        assertTrue(axial.y > 0f)
        val hybrid =
            StickShaping.shape(
                Vec2f(0.15f, 0.9f),
                StickShapingConfig(innerDeadzone = 0.2f, mode = DeadzoneMode.HYBRID),
            )
        assertTrue(hybrid.length() > 0f)
        assertTrue(hybrid.length() <= 1f)
    }

    @Test
    public fun responseCurvesKeepEndpoints() {
        for (curve in ResponseCurve.entries) {
            assertEquals(0f, StickShaping.applyCurve(0f, curve))
            assertEquals(1f, StickShaping.applyCurve(1f, curve))
        }
        assertTrue(
            StickShaping.applyCurve(0.5f, ResponseCurve.QUADRATIC) < 0.5f,
        )
        assertTrue(
            StickShaping.applyCurve(0.5f, ResponseCurve.AGGRESSIVE) > 0.5f,
        )
    }

    @Test
    public fun antiDeadzoneAndTriggerHysteresis() {
        val lifted = StickShaping.antiDeadzone(Vec2f(0.1f, 0f), 0.25f)
        assertTrue(lifted.x > 0.25f && lifted.x < 0.4f)
        assertEquals(Vec2f.ZERO, StickShaping.antiDeadzone(Vec2f.ZERO, 0.25f))
        assertEquals(0f, StickShaping.shapeTrigger(0.03f))
        assertTrue(StickShaping.shapeTrigger(1f) == 1f)
        assertFalse(StickShaping.triggerPressed(0.5f, wasPressed = false))
        assertTrue(StickShaping.triggerPressed(0.5f, wasPressed = true))
        assertFalse(StickShaping.triggerPressed(0.3f, wasPressed = true))
    }

    @Test
    public fun virtualLayoutRespectsSafeAreaAndHitTargets() {
        val layout = VirtualLayout.twinStickDefaults()
        val screen = RectDp(0f, 0f, 800f, 360f)
        val insets = SafeAreaInsets(left = 40f, right = 40f, bottom = 16f)
        val pause = layout.control("touch.button_pause")
        assertNotNull(pause)
        val rect = pause.rectIn(insets.applyTo(screen))
        assertTrue(rect.right <= 760f + 0.01f, "pause stays out of the cutout: $rect")
        // Hit rect is at least the 48dp accessibility target.
        val hit = pause.hitRectIn(insets.applyTo(screen))
        assertTrue(hit.width >= 48f)
        val problems = layout.problems(screen, insets)
        assertTrue(problems.isEmpty(), "default layout has no problems: $problems")
    }

    @Test
    public fun virtualRuntimeTracksMultitouchJoystickAndButton() {
        val layout = VirtualLayout.twinStickDefaults()
        val runtime = VirtualControlRuntime(layout)
        val screen = RectDp(0f, 0f, 800f, 360f)
        val stick = layout.control("touch.joystick_left")
        assertNotNull(stick)
        val center = stick.rectIn(screen).center
        val assigned = runtime.onPointerDown(1, center, screen)
        assertEquals("touch.joystick_left", assigned)
        runtime.onPointerMove(1, Vec2f(center.x + 64f, center.y))
        val vector = runtime.joystickVector("touch.joystick_left")
        assertTrue(vector.x > 0.8f, "full right deflection: $vector")
        // Second pointer on jump while the stick is held (multitouch).
        val jump = layout.control("touch.button_jump")
        assertNotNull(jump)
        runtime.onPointerDown(2, jump.rectIn(screen).center, screen)
        assertTrue(runtime.isPressed("touch.button_jump"))
        assertEquals(2, runtime.activePointerCount)
        runtime.onPointerUp(2)
        assertFalse(runtime.isPressed("touch.button_jump"))
        runtime.cancelAll()
        assertEquals(0, runtime.activePointerCount)
        assertEquals(Vec2f.ZERO, runtime.joystickVector("touch.joystick_left"))
    }

    @Test
    public fun radialMenuSelectsSectors() {
        val menu = RadialMenu(listOf("sword", "bow", "bomb", "potion"))
        assertEquals(-1, menu.select(Vec2f(0.1f, 0f)))
        assertEquals("sword", menu.selectedId(Vec2f(0f, -1f)))
        assertEquals("bow", menu.selectedId(Vec2f(1f, 0f)))
        assertEquals("bomb", menu.selectedId(Vec2f(0f, 1f)))
        assertEquals("potion", menu.selectedId(Vec2f(-1f, 0f)))
        val direction = menu.sectorDirection(1)
        assertTrue(abs(direction.x - 1f) < 0.001f && abs(direction.y) < 0.001f)
    }

    @Test
    public fun hapticCompilerAppliesCooldownAndCap() {
        val compiler = HapticPatternCompiler(cooldownMillis = 100L)
        val compiled = compiler.compile("confirm", nowMillis = 1_000L)
        assertNotNull(compiled)
        assertEquals(compiled.first.size, compiled.second.size)
        assertTrue(compiled.second.all { it in 0..255 })
        assertNull(compiler.compile("confirm", nowMillis = 1_050L), "cooldown blocks retrigger")
        assertNotNull(compiler.compile("confirm", nowMillis = 1_200L))
        assertNull(compiler.compile("unknown-pattern", nowMillis = 2_000L))
        compiler.enabled = false
        assertNull(compiler.compile("tap", nowMillis = 3_000L))
        val (low, high) = HapticPatternCompiler().rumbleMotors("explosion")
        assertTrue(low > high, "explosion is low-frequency dominant")
    }
}

public class XrReadinessTest {
    @Test
    public fun sessionLifecycleFollowsOpenXrStates() {
        val machine = XrSessionMachine()
        assertFalse(machine.canRender)
        assertFalse(machine.onEvent(XrSessionEvent.BEGIN), "begin before ready is illegal")
        assertTrue(machine.onEvent(XrSessionEvent.RUNTIME_READY))
        assertTrue(machine.onEvent(XrSessionEvent.BEGIN))
        assertTrue(machine.canRender)
        assertFalse(machine.canReceiveInput)
        assertTrue(machine.onEvent(XrSessionEvent.VISIBLE))
        assertTrue(machine.onEvent(XrSessionEvent.FOCUSED))
        assertTrue(machine.canReceiveInput)
        assertTrue(machine.onEvent(XrSessionEvent.UNFOCUSED))
        assertTrue(machine.onEvent(XrSessionEvent.HIDDEN))
        assertTrue(machine.onEvent(XrSessionEvent.STOP))
        assertTrue(machine.onEvent(XrSessionEvent.EXIT))
        assertFalse(machine.isRunning)
        assertTrue(machine.onEvent(XrSessionEvent.RESET))
        assertEquals(XrSessionState.IDLE, machine.state)
        assertEquals(1, machine.rejectedCount)
    }

    @Test
    public fun instanceLossIsRecoverable() {
        val machine = XrSessionMachine()
        machine.onEvent(XrSessionEvent.RUNTIME_READY)
        machine.onEvent(XrSessionEvent.BEGIN)
        assertTrue(machine.onEvent(XrSessionEvent.INSTANCE_LOSS))
        assertEquals(XrSessionState.LOSS_PENDING, machine.state)
        assertTrue(machine.onEvent(XrSessionEvent.RESET))
        assertEquals(XrSessionState.IDLE, machine.state)
    }

    @Test
    public fun playAreaGuardianRampsNearBoundary() {
        val area = XrPlayArea(3f, 2f)
        assertEquals(6f, area.areaSquareMeters)
        assertTrue(area.contains(1.4f, 0.9f))
        assertFalse(area.contains(1.6f, 0f))
        assertEquals(0f, area.guardianIntensity(0f, 0f))
        assertTrue(area.guardianIntensity(1.3f, 0f) > 0.5f)
        assertEquals(1f, area.guardianIntensity(2f, 0f))
    }

    @Test
    public fun viewConfigurationScalesAndClamps() {
        val view = XrView(0, Vec3f(-0.032f, 0f, 0f), 55f, 50f, 50f, 50f)
        val config =
            XrViewConfiguration(
                views = listOf(view, view.copy(eyeIndex = 1)),
                recommendedWidth = 1832,
                recommendedHeight = 1920,
                maxWidth = 3664,
                maxHeight = 3840,
            )
        assertTrue(config.isStereo)
        assertEquals(105f, view.horizontalFovDegrees)
        assertTrue(view.aspectRatio() > 0.9f)
        assertEquals(916 to 960, config.scaledSize(0.5f))
        assertEquals(3664 to 3840, config.scaledSize(4f))
    }

    @Test
    public fun swapchainNegotiationPrefersSrgb() {
        val choice =
            XrSwapchainNegotiation.negotiate(
                setOf(
                    XrSwapchainFormat.RGBA8,
                    XrSwapchainFormat.SRGB8_ALPHA8,
                    XrSwapchainFormat.DEPTH24_STENCIL8,
                ),
                requestedSamples = 8,
                maxSamples = 4,
            )
        assertNotNull(choice)
        assertEquals(XrSwapchainFormat.SRGB8_ALPHA8, choice.colorFormat)
        assertEquals(XrSwapchainFormat.DEPTH24_STENCIL8, choice.depthFormat)
        assertEquals(4, choice.sampleCount)
        assertNull(
            XrSwapchainNegotiation.negotiate(setOf(XrSwapchainFormat.DEPTH32F)),
        )
    }

    @Test
    public fun posePredictionExtrapolatesAndCaps() {
        val pose =
            XrPose(
                position = Vec3f(0f, 1.6f, 0f),
                orientation = QuatF.IDENTITY,
                linearVelocity = Vec3f(1f, 0f, 0f),
                angularVelocityRadPerSec = Vec3f(0f, 1f, 0f),
                timestampNanos = 1_000L,
            )
        val predicted = pose.predicted(0.02f)
        assertTrue(abs(predicted.position.x - 0.02f) < 0.0001f)
        assertTrue(abs(predicted.orientation.length() - 1f) < 0.001f)
        assertTrue(predicted.orientation.y > 0f, "yaw prediction rotates")
        // Prediction beyond the cap is clamped, not extrapolated forever.
        val capped = pose.predicted(10f)
        assertTrue(abs(capped.position.x - 0.05f) < 0.0001f)
        val untracked = pose.copy(isTracked = false).predicted(0.02f)
        assertEquals(0f, untracked.position.x)
    }

    @Test
    public fun frameTimerLatencyAndBudget() {
        val timer = XrFrameTimer(refreshRateHz = 90f)
        val display = timer.onVsync(0L)
        assertEquals(timer.frameIntervalNanos, display)
        assertEquals(1, timer.latencyFrames(display - 1L))
        assertEquals(2, timer.latencyFrames(display + 1L))
        assertTrue(timer.motionToPhotonBudgetMillis(5f) > 0f)
        assertEquals(0f, timer.motionToPhotonBudgetMillis(100f))
    }

    @Test
    public fun actionSetFallsBackToSimpleController() {
        val set = XrActionSet.gameplayDefaults()
        assertTrue(set.bindingsFor(XrActionSet.TOUCH_PROFILE).isNotEmpty())
        val fallback = set.bindingsFor("/interaction_profiles/unknown/device")
        assertEquals(
            set.bindingsFor(XrActionSet.SIMPLE_CONTROLLER_PROFILE).size,
            fallback.size,
        )
        // Simple controller has no squeeze/thumbstick: flagged as unbound.
        val unbound = set.unboundActions(XrActionSet.SIMPLE_CONTROLLER_PROFILE)
        assertTrue("squeeze" in unbound && "thumbstick" in unbound)
        assertTrue(set.unboundActions(XrActionSet.TOUCH_PROFILE).contains("menu"))
    }

    @Test
    public fun comfortVignetteAndSnapTurn() {
        val vignette = XrComfortVignette()
        assertEquals(1f, vignette.update(0f, 0f, 0.016f))
        var radius = 1f
        repeat(60) { radius = vignette.update(4f, 0f, 0.016f) }
        assertTrue(radius < 0.75f, "fast virtual movement narrows FOV: $radius")
        repeat(180) { radius = vignette.update(0f, 0f, 0.016f) }
        assertTrue(radius > 0.99f, "vignette releases when still: $radius")

        val turner = XrSnapTurner(stepDegrees = 30f)
        assertEquals(30f, turner.update(0.9f))
        assertEquals(0f, turner.update(0.9f), "held stick does not repeat")
        assertEquals(0f, turner.update(0f))
        assertEquals(-30f, turner.update(-0.9f))
        assertEquals(0f, turner.totalTurnedDegrees)
    }

    @Test
    public fun foveationAndHandGestures() {
        assertEquals(
            XrFoveationLevel.HIGH,
            XrFoveationPolicy.choose(gpuUtilization = 0.97f, eyeTracked = true),
        )
        assertEquals(
            XrFoveationLevel.NONE,
            XrFoveationPolicy.choose(gpuUtilization = 0.5f, eyeTracked = false),
        )
        assertTrue(XrFoveationPolicy.estimatedSavings(XrFoveationLevel.HIGH) > 0.4f)

        assertEquals(
            1f,
            XrHandGestures.pinchStrength(Vec3f.ZERO, Vec3f(0.01f, 0f, 0f)),
        )
        assertEquals(
            0f,
            XrHandGestures.pinchStrength(Vec3f.ZERO, Vec3f(0.2f, 0f, 0f)),
        )
        val straight =
            listOf(Vec3f.ZERO, Vec3f(0.03f, 0f, 0f), Vec3f(0.06f, 0f, 0f), Vec3f(0.09f, 0f, 0f))
        assertTrue(XrHandGestures.fingerCurl(straight) < 0.01f)
        val curled =
            listOf(Vec3f.ZERO, Vec3f(0.03f, 0f, 0f), Vec3f(0.03f, -0.03f, 0f), Vec3f(0f, -0.03f, 0f))
        assertTrue(XrHandGestures.fingerCurl(curled) > 0.5f)
        assertEquals(26, XrHandJoint.entries.size)
    }

    @Test
    public fun blendPolicyPrefersAlphaForPassthrough() {
        assertEquals(
            XrBlendMode.OPAQUE,
            XrBlendPolicy.choose(
                XrFormFactor.HEAD_MOUNTED_DISPLAY,
                setOf(XrBlendMode.OPAQUE, XrBlendMode.ALPHA_BLEND),
                wantsPassthrough = false,
            ),
        )
        assertEquals(
            XrBlendMode.ALPHA_BLEND,
            XrBlendPolicy.choose(
                XrFormFactor.HANDHELD_AR,
                setOf(XrBlendMode.ALPHA_BLEND, XrBlendMode.ADDITIVE),
                wantsPassthrough = true,
            ),
        )
        assertTrue(XrBlendPolicy.requiresNonBlackContent(XrBlendMode.ADDITIVE))
    }
}
