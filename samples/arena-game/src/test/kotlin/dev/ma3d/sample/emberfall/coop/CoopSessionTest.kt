package dev.ma3d.sample.emberfall.coop

import dev.ma3d.sample.emberfall.rot.EmberfallRotHost
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Deterministic co-op: input delay + prediction + rollback must converge
 * to exactly the lockstep simulation, and the recorded replay must verify
 * offline. These are the properties real netcode stands on.
 */
public class CoopSessionTest {
    /** Hero 1's predetermined input for a tick (enter starts the game). */
    private fun player1Input(tick: Long): PlayerInput =
        when {
            tick == 2L -> PlayerInput.of("enter")
            tick % 120L < 40L -> PlayerInput.of("d", "f")
            tick % 120L < 80L -> PlayerInput.of("s", "g")
            else -> PlayerInput.of("a", "f")
        }

    /** Hero 2's predetermined input; changes often to force mispredictions. */
    private fun player2Input(tick: Long): PlayerInput =
        when ((tick / 17L) % 4L) {
            0L -> PlayerInput.of("right", "k")
            1L -> PlayerInput.of("down", "l")
            2L -> PlayerInput.of("left", "k")
            else -> PlayerInput.of("up")
        }

    @Test
    public fun rollbackConvergesToLockstep() {
        val ticks = 900L
        val seed = 4242L

        // Lockstep reference: both inputs known on time. Ticks 0..1 are
        // the input-delay window (hero 1 neutral), matching the session.
        val lockstep = EmberfallRotHost(seed = seed)
        for (tick in 0 until ticks) {
            val local = if (tick < 2L) PlayerInput.NONE else player1Input(tick)
            val frame = CoopFrame(tick, local, player2Input(tick))
            lockstep.tick(frame.toInputFrame())
        }
        val lockstepHash = lockstep.stateHash()

        // Session: hero 2's input arrives 5 ticks late, every tick.
        val game = EmberfallRotHost(seed = seed)
        val session = CoopSession(game, localPlayer = 1, inputDelay = 2)
        val latency = 5L
        for (tick in 0 until ticks) {
            if (tick >= latency) {
                assertTrue(session.receiveRemote(tick - latency, player2Input(tick - latency)))
            }
            session.advance(player1Input(tick + 2L))
        }
        for (tick in ticks - latency until ticks) {
            assertTrue(session.receiveRemote(tick, player2Input(tick)))
        }

        assertEquals(ticks - 1, session.confirmedTick)
        assertTrue(session.stats.rollbacks > 0, "expected rollbacks: ${session.stats}")
        assertTrue(session.stats.mispredictions > 0)
        assertTrue(
            session.stats.maxRollbackDepth in 1..6,
            "depth ${session.stats.maxRollbackDepth}",
        )
        assertEquals(lockstepHash, session.hashAt(ticks - 1))
        assertEquals(lockstepHash, game.stateHash())
        assertEquals(lockstep.summary(), game.summary())
    }

    @Test
    public fun recordedReplayVerifiesOffline() {
        val seed = 777L
        val game = EmberfallRotHost(seed = seed)
        val session = CoopSession(game, localPlayer = 1, inputDelay = 2)
        val autopilot = EmberfallRotAutopilot()
        // Drive hero 1 with the autopilot, hero 2 with a scripted pattern
        // delivered 3 ticks late; the confirmed stream becomes the replay.
        val pending = ArrayDeque<Pair<Long, PlayerInput>>()
        repeat(600) { tick ->
            val (first, _) = autopilot.inputs(game)
            pending.addLast(tick.toLong() to player2Input(tick.toLong()))
            if (pending.size > 3) {
                val (remoteTick, remoteInput) = pending.removeFirst()
                session.receiveRemote(remoteTick, remoteInput)
            }
            session.advance(first)
        }
        while (pending.isNotEmpty()) {
            val (remoteTick, remoteInput) = pending.removeFirst()
            session.receiveRemote(remoteTick, remoteInput)
        }

        val replay = session.recordedReplay(seed)
        assertEquals(600, replay.frames.size)
        assertTrue(replay.verify { EmberfallRotHost(seed = it) })

        val parsed = CoopReplay.parse(replay.serialize())
        assertEquals(replay, parsed)
        assertTrue(parsed.verify { EmberfallRotHost(seed = it) })
    }

    @Test
    public fun tooLateInputIsRejected() {
        val game = EmberfallRotHost(seed = 1L)
        val session = CoopSession(game, localPlayer = 1, inputDelay = 2, rollbackWindow = 30)
        repeat(120) { session.advance(PlayerInput.NONE) }
        assertFalse(session.receiveRemote(10L, PlayerInput.of("right")))
        assertEquals(1, session.stats.lateInputsRejected)
        // Recent inputs are still accepted.
        assertTrue(session.receiveRemote(115L, PlayerInput.of("right")))
    }

    @Test
    public fun playerInputCodecRoundTrips() {
        val inputs =
            listOf(
                PlayerInput.NONE,
                PlayerInput.of("w", "f", "shift"),
                PlayerInput.of("up", "k", "j", "i"),
                PlayerInput.of("enter"),
                PlayerInput(PlayerInput.KNOWN_KEYS),
            )
        for (input in inputs) {
            assertEquals(input, PlayerInput.decode(input.encode()))
        }
    }

    @Test
    public fun twoPeersAgreeOnConfirmedHash() {
        // Both peers simulate the same game; each owns one hero and
        // receives the other's input 4 ticks late. Confirmed hashes must
        // agree — that agreement is the desync detector.
        val seed = 2024L
        val ticks = 720L
        val peer1 = CoopSession(EmberfallRotHost(seed = seed), localPlayer = 1)
        val peer2 = CoopSession(EmberfallRotHost(seed = seed), localPlayer = 2)
        val latency = 4L
        for (tick in 0 until ticks) {
            if (tick >= latency) {
                val remoteTick = tick - latency
                // What each peer scheduled locally for remoteTick is what
                // the other peer must receive: input submitted at
                // remoteTick - delay, i.e. the predetermined stream.
                peer1.receiveRemote(remoteTick, player2Input(remoteTick))
                val localForTick =
                    if (remoteTick < 2L) PlayerInput.NONE else player1Input(remoteTick)
                peer2.receiveRemote(remoteTick, localForTick)
            }
            peer1.advance(player1Input(tick + 2L))
            peer2.advance(player2Input(tick + 2L))
        }
        for (tick in ticks - latency until ticks) {
            peer1.receiveRemote(tick, player2Input(tick))
            peer2.receiveRemote(tick, player1Input(tick))
        }
        val confirmed = minOf(peer1.confirmedTick, peer2.confirmedTick)
        assertTrue(confirmed >= ticks - latency - 1, "confirmed=$confirmed")
        assertEquals(peer1.hashAt(confirmed), peer2.hashAt(confirmed))
    }
}
