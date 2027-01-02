package dev.ma3d.audio

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Wave8SpatialHrtfTest {
    @Test fun `biquad low pass attenuates highs`() {
        val filter = DetBiquad(48000)
        filter.setLowPass(1000.0)
        assertTrue(filter.magnitudeAt(100.0) > 0.9)
        assertTrue(filter.magnitudeAt(10000.0) < 0.1)
        val samples = Loudness.sineTone(100.0, 48000, 4800)
        filter.processBlock(samples)
        assertTrue(samples.all { it.isFinite() })
        val shelf = DetBiquad(48000)
        shelf.setHighShelf(1500.0, -18.0)
        assertTrue(shelf.magnitudeAt(8000.0) < shelf.magnitudeAt(200.0))
    }

    @Test fun `fractional delay shifts signal`() {
        val delay = DetFractionalDelay(64)
        delay.delaySamples = 2.5
        val input = FloatArray(8)
        input[0] = 1f
        val output = FloatArray(8) { delay.process(input[it]) }
        assertEquals(0.5f, output[2])
        assertEquals(0.5f, output[3])
        assertEquals(0f, output[0])
    }

    @Test fun `hrtf itd ild and notch behave physically`() {
        val hrtf = HrtfModel()
        assertEquals(0.0, hrtf.itdSeconds(0.0), 1e-9)
        assertTrue(hrtf.itdSeconds(Math.PI / 2) > 0.0005)
        assertTrue(hrtf.itdSeconds(-Math.PI / 2) < -0.0005)
        assertTrue(hrtf.ildDb(Math.PI / 2) < -10.0)
        assertEquals(0.0, hrtf.ildDb(0.0), 1e-9)
        assertTrue(hrtf.pinnaNotchHz(Math.PI / 2) > hrtf.pinnaNotchHz(-Math.PI / 2))
        // Source hard right: right ear louder than left at high frequency.
        hrtf.setDirection(Vec3(1f, 0f, 0f))
        val input = Loudness.sineTone(6000.0, 48000, 4800)
        val output = FloatArray(input.size * 2)
        hrtf.process(input, output)
        val left = FloatArray(input.size) { output[it * 2] }
        val right = FloatArray(input.size) { output[it * 2 + 1] }
        assertTrue(Loudness.rmsDb(right) > Loudness.rmsDb(left) + 3.0)
    }

    @Test fun `distance models and doppler`() {
        assertEquals(1f, DistanceAttenuation.gain(DistanceModel.INVERSE, 0.5f, 1f, 100f))
        val near = DistanceAttenuation.gain(DistanceModel.INVERSE_SQUARE, 2f, 1f, 100f)
        assertEquals(0.25f, near, 0.001f)
        assertEquals(0f, DistanceAttenuation.gain(DistanceModel.LINEAR, 100f, 1f, 100f))
        assertTrue(
            DistanceAttenuation.airAbsorptionCutoffHz(10f) >
                DistanceAttenuation.airAbsorptionCutoffHz(100f),
        )
        val approaching =
            Doppler.pitchFactor(
                sourceVelocity = Vec3(-30f, 0f, 0f),
                listenerVelocity = Vec3.ZERO,
                sourcePosition = Vec3(100f, 0f, 0f),
                listenerPosition = Vec3.ZERO,
            )
        assertTrue(approaching > 1f)
        val receding =
            Doppler.pitchFactor(
                Vec3(30f, 0f, 0f),
                Vec3.ZERO,
                Vec3(100f, 0f, 0f),
                Vec3.ZERO,
            )
        assertTrue(receding < 1f)
    }

    @Test fun `occlusion smooths and reverb produces tail`() {
        val occlusion = OcclusionFilter()
        occlusion.targetOcclusion = 1f
        val stereo = FloatArray(9600) { 0.5f }
        repeat(50) { occlusion.processStereo(stereo.copyOf()) }
        assertTrue(occlusion.occlusion > 0.9f)
        assertTrue(occlusion.gain < 0.4f)
        assertTrue(occlusion.cutoffHz < 1000.0)

        val reverb = DetSchroederReverb()
        val impulse = FloatArray(4800)
        impulse[0] = 1f
        val wet = FloatArray(impulse.size * 2)
        reverb.process(impulse, wet)
        val tailEnergy = wet.drop(2000).sumOf { (it * it).toDouble() }
        assertTrue(tailEnergy > 0.0)
        assertTrue(reverb.estimatedRt60Seconds() > 1.0)
    }

    @Test fun `reverb zones blend by priority and distance`() {
        val cave = ReverbZone(Vec3.ZERO, radius = 5f, fadeDistance = 5f, roomSize = 0.9f, wetGain = 0.6f, priority = 1)
        val (roomInside, wetInside) = ReverbZoneBlender.blend(listOf(cave), Vec3.ZERO)
        assertEquals(0.9f, roomInside, 0.001f)
        assertEquals(0.6f, wetInside, 0.001f)
        val (roomOutside, _) = ReverbZoneBlender.blend(listOf(cave), Vec3(100f, 0f, 0f))
        assertEquals(0.1f, roomOutside, 0.001f)
    }

    @Test fun `voice pool steals lowest priority and renders`() {
        val pool = SpatialVoicePool(maxVoices = 2)
        val first = pool.acquire(priority = 1, tick = 0L)!!
        val second = pool.acquire(priority = 5, tick = 0L)!!
        assertEquals(2, pool.activeCount)
        // Lower priority cannot steal.
        assertEquals(null, pool.acquire(priority = 0, tick = 1L))
        val stolen = pool.acquire(priority = 3, tick = 2L)!!
        assertEquals(first.slot, stolen.slot)
        pool.release(second)
        assertEquals(1, pool.activeCount)

        stolen.position = Vec3(2f, 0f, 0f)
        val input = Loudness.sineTone(440.0, 48000, 1024)
        val output = FloatArray(2048)
        pool.renderBlock(mapOf(stolen.slot to input), output, Vec3.ZERO)
        assertTrue(output.any { abs(it) > 0.001f })
        assertTrue(output.all { abs(it) <= 1f })
    }

    @Test fun `loudness measurement and normalization`() {
        val tone = Loudness.sineTone(440.0, 48000, 4800, amplitude = 0.5f)
        assertTrue(abs(Loudness.peakDb(tone) - -6.02) < 0.5)
        val normalized = Loudness.normalized(tone, -1.0)
        assertTrue(abs(Loudness.peakDb(normalized) - -1.0) < 0.1)
        assertEquals(1f, Loudness.dbToGain(0.0))
    }
}
