package dev.ma3d.audio

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EngineAudioGraphTest {
    @Test fun `voice pool stealing policies`() {
        val pool = VoicePool(maxVoices = 2, policy = VoiceStealPolicy.LOWEST_PRIORITY)
        val quiet = pool.acquire("steps", priority = 0, audibility = 0.1f, nowFrame = 0L)!!
        val loud = pool.acquire("gun", priority = 5, audibility = 0.9f, nowFrame = 1L)!!
        // Higher priority newcomer steals the low-priority voice.
        val explosion = pool.acquire("explosion", priority = 10, audibility = 1f, nowFrame = 2L)
        assertTrue(explosion != null)
        assertNull(pool.voice(quiet))
        assertTrue(pool.voice(loud) != null)
        assertEquals(1L, pool.stolenCount)
        // Low priority quiet newcomer is rejected instead of stealing.
        assertNull(pool.acquire("steps", priority = 0, audibility = 0.05f, nowFrame = 3L))
        assertEquals(1L, pool.rejectedCount)
        assertTrue(pool.release(loud))
        assertFalse(pool.release(loud))

        val rejectPool = VoicePool(maxVoices = 1, policy = VoiceStealPolicy.REJECT)
        assertTrue(rejectPool.acquire("a") != null)
        assertNull(rejectPool.acquire("b"))
        assertTrue(rejectPool.wouldExceedInstanceLimit("a", limit = 1))
    }

    @Test fun `automation curves evaluate per frame`() {
        val fade = ParameterAutomation.fade(0L, 100L, from = 0f, to = 1f)
        assertEquals(0f, fade.valueAt(-10L))
        assertEquals(1f, fade.valueAt(200L))
        assertTrue(abs(fade.valueAt(50L) - 0.5f) < 1e-6f)
        val hold =
            ParameterAutomation(
                listOf(
                    AutomationPoint(0L, 0.25f, AutomationCurve.HOLD),
                    AutomationPoint(10L, 0.75f),
                ),
            )
        assertEquals(0.25f, hold.valueAt(9L))
        assertEquals(0.75f, hold.valueAt(10L))
        val values = FloatArray(5)
        ParameterAutomation.constant(0.5f).fill(1000L, values)
        assertTrue(values.all { it == 0.5f })
    }

    @Test fun `graph chain gain lowpass delay limiter bypass`() {
        val graph = AudioGraph(sampleRate = 48000)
        graph.addNode(GainNode("gain", gain = 2f))
        graph.addNode(LowPassNode("lp", cutoffHz = 1000f))
        graph.addNode(LimiterNode("limiter", ceiling = 0.9f))
        val block = FloatArray(200) { 0.5f }
        graph.process(block)
        assertTrue(StereoBlock.peak(block) <= 0.9f)
        assertTrue(graph.peakOf("gain") > 0.9f)
        assertEquals(100L, graph.framesRendered)
        graph.setBypassed("gain", bypass = true)
        assertTrue(graph.isBypassed("gain"))
        graph.reset()
        val quiet = FloatArray(20) { 0.1f }
        graph.process(quiet)
        assertTrue(StereoBlock.peak(quiet) < 0.2f)

        val delay = StereoDelayNode("echo", delayFrames = 4, feedback = 0f, wetMix = 1f)
        val impulse = FloatArray(16)
        impulse[0] = 1f
        impulse[1] = 1f
        delay.process(impulse, 0L, 48000)
        assertEquals(1f, impulse[8])
        assertEquals(1f, impulse[9])
    }

    @Test fun `hrtf dataset directionality and interpolation`() {
        val dataset = HrtfDataset.synthetic()
        val front = dataset.sample(0f, 0f)
        assertTrue(abs(front.leftGain - front.rightGain) < 0.05f)
        assertTrue(abs(front.leftDelaySamples - front.rightDelaySamples) < 2f)
        val right = dataset.sample(90f, 0f)
        assertTrue(right.rightGain > right.leftGain)
        assertTrue(right.leftDelaySamples > right.rightDelaySamples)
        val left = dataset.sample(-90f, 0f)
        assertTrue(left.leftGain > left.rightGain)
        assertTrue(left.rightDelaySamples > left.leftDelaySamples)
        // Azimuth wraps: 180 and -180 agree.
        val backA = dataset.sample(179f, 0f)
        val backB = dataset.sample(-179f, 0f)
        assertTrue(abs(backA.leftGain - backB.rightGain) < 0.1f)
        val listener = ListenerPose()
        val fromRight = dataset.sampleFor(Vec3(10f, 0f, 0f), listener)
        assertTrue(fromRight.rightGain > fromRight.leftGain)
    }

    @Test fun `hrtf renderer delays far ear`() {
        val renderer = HrtfRenderer(HrtfDataset.synthetic(), sampleRate = 48000)
        val mono = FloatArray(256)
        mono[0] = 1f
        val stereo = renderer.render(mono, azimuthDegrees = 90f, elevationDegrees = 0f)
        var leftPeakFrame = -1
        var rightPeakFrame = -1
        var leftPeak = 0f
        var rightPeak = 0f
        for (frame in 0 until 256) {
            if (abs(stereo[frame * 2]) > leftPeak) {
                leftPeak = abs(stereo[frame * 2])
                leftPeakFrame = frame
            }
            if (abs(stereo[frame * 2 + 1]) > rightPeak) {
                rightPeak = abs(stereo[frame * 2 + 1])
                rightPeakFrame = frame
            }
        }
        assertTrue(rightPeak > leftPeak)
        assertTrue(leftPeakFrame > rightPeakFrame, "left $leftPeakFrame right $rightPeakFrame")
    }

    @Test fun `portal occlusion finds least attenuated path`() {
        val graph = PortalOcclusionGraph()
        graph.addPortal(
            PortalOcclusionGraph.Portal("hall", "kitchen", attenuation = 0.3f, lowPassHz = 800f),
        )
        graph.addPortal(
            PortalOcclusionGraph.Portal("hall", "garden", attenuation = 0.8f, lowPassHz = 4000f),
        )
        graph.addPortal(
            PortalOcclusionGraph.Portal("garden", "kitchen", attenuation = 0.8f, lowPassHz = 3000f),
        )
        val same = graph.occlusion("hall", "hall")
        assertFalse(same.occluded)
        assertEquals(1f, same.gain)
        val result = graph.occlusion("hall", "kitchen")
        // Via garden: 0.8 * 0.8 = 0.64 beats direct 0.3 (both fully open: gain 1
        // when openFraction=1, so close them first for a meaningful test).
        assertEquals(1f, result.gain)
        graph.setPortalOpen("hall", "kitchen", 0f)
        graph.setPortalOpen("hall", "garden", 0f)
        graph.setPortalOpen("garden", "kitchen", 0f)
        val closed = graph.occlusion("hall", "kitchen")
        assertTrue(abs(closed.gain - 0.64f) < 1e-6f)
        assertEquals(listOf("hall", "garden", "kitchen"), closed.path)
        assertEquals(3000f, closed.lowPassHz)
        assertTrue(closed.occluded)
        val unreachable = graph.occlusion("hall", "attic")
        assertEquals(0f, unreachable.gain)
        assertTrue(unreachable.occluded)
    }

    @Test fun `stinger scheduler quantizes to bar`() {
        val scheduler = StingerScheduler(beatsPerBar = 4)
        scheduler.advanceToBeat(5L)
        assertEquals(8L, scheduler.request("combat", StingerScheduler.Quantize.NEXT_BAR))
        assertEquals(6L, scheduler.request("hit", StingerScheduler.Quantize.NEXT_BEAT))
        assertEquals(5L, scheduler.request("ui", StingerScheduler.Quantize.IMMEDIATE))
        val fired = scheduler.advanceToBeat(8L)
        assertEquals(listOf("ui", "hit", "combat"), fired.map { it.id })
        assertEquals(0, scheduler.pendingCount)
        scheduler.request("combat")
        assertTrue(scheduler.cancel("combat"))
    }

    @Test fun `chunked stream loops with crossfade and seeks`() {
        val source =
            ChunkedStreamSource(totalFrames = 1000L, chunkFrames = 128) { start, frames ->
                FloatArray(frames) { index -> ((start + index) % 100L).toFloat() / 100f }
            }
        val first = source.pull(10)
        assertEquals(0f, first[0])
        assertTrue(abs(first[9] - 0.09f) < 1e-6f)
        source.seek(990L)
        source.setLoopPoints(0L, 1000L)
        source.looping = true
        source.crossfadeFrames = 16
        val wrapped = source.pull(30)
        assertEquals(30, wrapped.size)
        assertTrue(wrapped.all { it in 0f..1f })
        assertTrue(source.chunksDecoded > 0L)
        assertTrue(source.chunksToPrefetch(512L).isNotEmpty())
        val finite =
            ChunkedStreamSource(totalFrames = 10L, chunkFrames = 4) { _, frames ->
                FloatArray(frames) { 0.5f }
            }
        val drained = finite.pull(15)
        assertEquals(5L, finite.underrunFrames)
        assertTrue(finite.isFinished)
        assertEquals(0f, drained[14])
    }
}
