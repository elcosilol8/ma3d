package dev.ma3d.net

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

public class AuthorityReconciliationTest {
    @Test
    public fun authorityModesAndTransfers() {
        val registry = AuthorityRegistry()
        registry.register(1, AuthorityMode.SERVER)
        registry.register(2, AuthorityMode.OWNER_CLIENT, ownerClientId = 7)
        registry.register(3, AuthorityMode.TRANSFERABLE, ownerClientId = 7)
        assertTrue(registry.canWrite(1, EntityAuthority.SERVER_ID, version = 1))
        assertFalse(registry.canWrite(1, 7, version = 1))
        assertTrue(registry.canWrite(2, 7, version = 1))
        assertFalse(registry.canWrite(2, 8, version = 1))
        // Server entity cannot transfer.
        assertIs<AuthorityResult.Denied>(registry.transfer(1, 7))
        // Transferable: owner can hand over; version bumps, stale writes fail.
        val granted = registry.transfer(3, 8, requestedBy = 7)
        assertIs<AuthorityResult.Granted>(granted)
        assertEquals(2, granted.authority.version)
        assertFalse(registry.canWrite(3, 7, version = 1))
        assertTrue(registry.canWrite(3, 8, version = 2))
        // Owner-client: only the server can reassign (disconnect).
        assertIs<AuthorityResult.Denied>(registry.transfer(2, 8, requestedBy = 7))
        assertIs<AuthorityResult.Granted>(registry.transfer(2, 8))
    }

    @Test
    public fun disconnectRevertsOrRemoves() {
        val registry = AuthorityRegistry()
        registry.register(1, AuthorityMode.OWNER_CLIENT, ownerClientId = 7)
        registry.register(2, AuthorityMode.TRANSFERABLE, ownerClientId = 7)
        registry.register(3, AuthorityMode.OWNER_CLIENT, ownerClientId = 8)
        val affected = registry.handleDisconnect(7, removeOwned = true)
        assertEquals(listOf(1, 2), affected)
        assertEquals(null, registry.authorityOf(1))
        assertEquals(EntityAuthority.SERVER_ID, registry.authorityOf(2)?.ownerClientId)
        assertEquals(8, registry.authorityOf(3)?.ownerClientId)
    }

    @Test
    public fun movementSimulationIsDeterministicAndGrounded() {
        var state = PredictedState(Vec3.ZERO, Vec3.ZERO)
        val input = InputCommand(1, 0, moveX = 0f, moveZ = 1f, yawRadians = 0f)
        repeat(60) { state = MovementSimulation.step(state, input, 1f / 60f) }
        assertTrue(state.position.z < -3f, "moved forward: ${state.position}")
        assertEquals(0f, state.position.y, 0.001f)
        assertTrue(state.grounded)
        // Jump leaves the ground and lands again.
        val jump =
            InputCommand(2, 1, 0f, 0f, 0f, buttons = 1 shl InputCommand.BUTTON_JUMP)
        var airborne = MovementSimulation.step(state, jump, 1f / 60f)
        assertFalse(airborne.grounded)
        repeat(120) { airborne = MovementSimulation.step(airborne, InputCommand(3, 2, 0f, 0f, 0f), 1f / 60f) }
        assertTrue(airborne.grounded)
        assertEquals(0f, airborne.position.y, 0.001f)
    }

    @Test
    public fun reconciliationReplaysUnacknowledgedInputs() {
        val dt = 1f / 60f
        val client = PredictionReconciler(PredictedState(Vec3.ZERO, Vec3.ZERO), dt)
        val sent = mutableListOf<InputCommand>()
        repeat(10) { tick ->
            sent += client.applyLocalInput(tick.toLong(), moveX = 0f, moveZ = 1f, yawRadians = 0f)
        }
        // Server processed the first 6 identically.
        var serverState = PredictedState(Vec3.ZERO, Vec3.ZERO)
        for (command in sent.take(6)) {
            serverState = MovementSimulation.step(serverState, command, dt)
        }
        val predictedBefore = client.predictedState
        val report = client.reconcile(acknowledgedSequence = 6, authoritativeState = serverState)
        assertEquals(4, report.replayedInputs)
        assertEquals(0f, report.correctionDistance, 0.0001f)
        assertEquals(predictedBefore.position, report.state.position)
        assertEquals(4, client.pendingCount)
        // Stale snapshot is ignored.
        val stale = client.reconcile(3, PredictedState(Vec3(99f, 0f, 0f), Vec3.ZERO))
        assertEquals(0, stale.replayedInputs)
        assertEquals(predictedBefore.position, stale.state.position)
    }

    @Test
    public fun reconciliationReportsCorrectionAndSnap() {
        val dt = 1f / 60f
        val client = PredictionReconciler(PredictedState(Vec3.ZERO, Vec3.ZERO), dt)
        repeat(5) { tick -> client.applyLocalInput(tick.toLong(), 0f, 1f, 0f) }
        // Server says the player was blocked at the origin (wall).
        val report =
            client.reconcile(5, PredictedState(Vec3.ZERO, Vec3.ZERO))
        assertTrue(report.correctionDistance > 0.1f)
        assertEquals(1, client.totalCorrections)
        // Teleport: huge correction snaps.
        repeat(3) { tick -> client.applyLocalInput(10L + tick, 0f, 1f, 0f) }
        val snap =
            client.reconcile(8, PredictedState(Vec3(50f, 0f, 50f), Vec3.ZERO))
        assertTrue(snap.snapped)
    }

    @Test
    public fun serverInputBufferHandlesLossAndDuplicates() {
        val buffer = ServerInputBuffer()

        fun command(sequence: Int): InputCommand = InputCommand(sequence, sequence.toLong(), 0f, 1f, 0f)
        buffer.receive(listOf(command(1), command(2), command(2)))
        assertEquals(1, buffer.duplicatesDropped)
        assertEquals(1, buffer.consumeForTick()?.sequence)
        assertEquals(2, buffer.consumeForTick()?.sequence)
        // Packet 3 lost, 4 and 5 arrive.
        buffer.receive(listOf(command(4), command(5)))
        val repeated = buffer.consumeForTick(skipAfterStarved = 2)
        assertEquals(2, repeated?.sequence) // repeats last input while starved
        val skipped = buffer.consumeForTick(skipAfterStarved = 2)
        assertEquals(4, skipped?.sequence)
        assertEquals(5, buffer.consumeForTick()?.sequence)
        assertEquals(5, buffer.lastAcknowledgedSequence)
    }

    @Test
    public fun lagCompensatedShotHitsRewoundTarget() {
        val history = EntityHistory(capacityTicks = 128)
        // Target runs across the shooter's view: x = tick * 0.2.
        for (tick in 0L..60L) {
            history.record(2, tick, Vec3(tick * 0.2f, 1f, -10f), radius = 0.5f)
        }
        val hitscan = LagCompensatedHitscan(history, maxRewindTicks = 30)
        // Shooter fired at view tick 40 aiming at x=8; server is at tick 55,
        // where the target has moved to x=11 and the shot would miss.
        val rewound =
            hitscan.validateShot(
                shooterEntityId = 1,
                origin = Vec3(8f, 1f, 0f),
                direction = Vec3(0f, 0f, -1f),
                maxDistance = 50f,
                shooterViewTick = 40,
                serverTick = 55,
            )
        assertTrue(rewound.hit)
        assertEquals(2, rewound.entityId)
        assertEquals(15L, rewound.rewoundTicks)
        assertFalse(rewound.clampedRewind)
        val unrewound =
            hitscan.validateShot(
                shooterEntityId = 1,
                origin = Vec3(8f, 1f, 0f),
                direction = Vec3(0f, 0f, -1f),
                maxDistance = 50f,
                shooterViewTick = 55,
                serverTick = 55,
            )
        assertFalse(unrewound.hit)
        // Excessive rewind is clamped.
        val clamped =
            hitscan.validateShot(
                shooterEntityId = 1,
                origin = Vec3(8f, 1f, 0f),
                direction = Vec3(0f, 0f, -1f),
                maxDistance = 50f,
                shooterViewTick = 0,
                serverTick = 55,
            )
        assertTrue(clamped.clampedRewind)
        assertEquals(30L, clamped.rewoundTicks)
    }

    @Test
    public fun entityHistoryInterpolates() {
        val history = EntityHistory()
        history.record(1, 0, Vec3(0f, 0f, 0f), 0.5f)
        history.record(1, 10, Vec3(10f, 0f, 0f), 0.5f)
        val middle = assertNotNull(history.positionAt(1, 5))
        assertEquals(5f, middle.position.x, 0.001f)
        assertEquals(0f, history.positionAt(1, -5)?.position?.x)
        assertEquals(10f, history.positionAt(1, 99)?.position?.x)
    }

    @Test
    public fun snapshotInterpolationAndExtrapolationCap() {
        val interpolator = SnapshotInterpolator(interpolationDelayTicks = 6, maxExtrapolationTicks = 12)
        for (tick in 0L..30L step 3) {
            interpolator.addSnapshot(5, tick, Vec3(tick.toFloat(), 0f, 0f))
        }
        // Render tick = 36-6 = 30 -> x=30.
        assertEquals(30f, interpolator.sample(5, serverTickNow = 36)?.x)
        // Render tick 21 -> interpolated x=21.
        assertEquals(21f, interpolator.sample(5, serverTickNow = 27)?.x)
        // Far future: extrapolation capped at +12 ticks of velocity (1/tick).
        val extrapolated = assertNotNull(interpolator.sample(5, serverTickNow = 200))
        assertTrue(abs(extrapolated.x - 42f) < 0.01f, "x=${extrapolated.x}")
    }
}
