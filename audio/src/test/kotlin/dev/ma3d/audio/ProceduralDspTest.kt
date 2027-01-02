package dev.ma3d.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class ProceduralDspTest {
    private fun rms(samples: FloatArray): Double {
        var sum = 0.0
        for (sample in samples) sum += sample.toDouble() * sample
        return kotlin.math.sqrt(sum / maxOf(1, samples.size))
    }

    @Test
    public fun seededNoiseIsDeterministicAndBounded() {
        val a = SeededNoise(42L).render(4096)
        val b = SeededNoise(42L).render(4096)
        assertTrue(a.contentEquals(b))
        assertTrue(a.all { it >= -1f && it < 1f })
        assertTrue(rms(a) in 0.4..0.75)
        val zeroSeed = SeededNoise(0L).render(16)
        assertTrue(zeroSeed.any { it != 0f })
    }

    @Test
    public fun karplusStrongPlucksDecaysAndPitches() {
        val string = KarplusStrongString(44100, seed = 3L)
        string.pluck(220.0, velocity = 0.9f, damping = 0.996)
        val early = string.render(4410)
        val earlyEnergy = rms(early)
        val late = string.render(44100)
        assertTrue(earlyEnergy > 0.05, "pluck should sound: $earlyEnergy")
        assertTrue(rms(late.copyOfRange(39690, 44100)) < earlyEnergy, "string must decay")
        val estimated = Fft.dominantFrequency(string.render(4096), 44100)
        assertTrue((1..4).any { abs(estimated - 220.0 * it) < 25.0 }, "pitch estimate $estimated")
        string.silence()
        assertEquals(0f, string.next())
        assertFailsWith<IllegalArgumentException> { string.pluck(5.0) }
    }

    @Test
    public fun karplusStrongDampingControlsDecay() {
        val bright = KarplusStrongString(44100, seed = 9L)
        val muted = KarplusStrongString(44100, seed = 9L)
        bright.pluck(330.0, damping = 0.999)
        muted.pluck(330.0, damping = 0.90)
        bright.render(22050)
        muted.render(22050)
        assertTrue(bright.energy() > muted.energy() * 2f, "damping must shorten the ring")
    }

    @Test
    public fun fmVoiceDecaysAndPresetsDiffer() {
        val bell = FmVoice.bell()
        bell.noteOn(523.25, 0.8f)
        val bellSamples = bell.render(44100)
        assertTrue(rms(bellSamples.copyOfRange(0, 4410)) > rms(bellSamples.copyOfRange(39690, 44100)))
        assertTrue(bellSamples.all { abs(it) <= 1f })
        val piano = FmVoice.electricPiano()
        piano.noteOn(523.25, 0.8f)
        val pianoSamples = piano.render(4410)
        assertTrue(!bellSamples.copyOfRange(0, 4410).contentEquals(pianoSamples))
        val brass = FmVoice.brass()
        brass.noteOn(196.0, 0.7f)
        assertTrue(brass.render(4410).all { abs(it) <= 1.2f })
        brass.noteOff()
        assertEquals(0f, brass.next())
    }

    @Test
    public fun wavetableMorphsAndBandLimits() {
        val osc = WavetableOscillator(44100, 2048)
        osc.frequencyHz = 440.0
        osc.position = 0.0
        val sine = osc.render(4410)
        assertTrue(abs(Fft.dominantFrequency(sine.copyOf(4096), 44100) - 440.0) < 15.0)
        osc.reset()
        osc.position = 1.0
        val saw = osc.render(4410)
        assertTrue(rms(saw) > rms(sine) * 0.5)
        assertTrue(saw.all { abs(it) <= 1.05f })
        assertTrue(osc.audibleHarmonics(440.0) > osc.audibleHarmonics(8000.0))
        assertEquals(0, osc.audibleHarmonics(0.0))
        assertFailsWith<IllegalArgumentException> { WavetableOscillator(44100, 1000) }
    }

    @Test
    public fun granularSamplerProducesStereoCloud() {
        val source = FloatArray(44100) { kotlin.math.sin(2.0 * PI * 330.0 * it / 44100).toFloat() * 0.8f }
        val sampler = GranularSampler(source, 44100, seed = 5L)
        sampler.playheadSeconds = 0.5
        sampler.densityPerSecond = 60.0
        val stereo = sampler.renderStereo(22050)
        assertEquals(44100, stereo.size)
        assertTrue(rms(stereo) > 0.01, "grain cloud should be audible")
        assertTrue(stereo.all { abs(it) < 2f })
        val again = GranularSampler(source, 44100, seed = 5L)
        again.playheadSeconds = 0.5
        again.densityPerSecond = 60.0
        assertTrue(stereo.contentEquals(again.renderStereo(22050)), "seeded grains must reproduce")
        sampler.reset()
        assertEquals(0, sampler.activeGrains)
    }

    @Test
    public fun freeverbTailDecaysAndRt60GrowsWithRoom() {
        val impulse = FloatArray(44100 * 2)
        impulse[0] = 1f
        impulse[1] = 1f
        val small = FreeverbReverb(44100)
        small.roomSize = 0.2
        small.wet = 1f
        val smallOut = small.processStereo(impulse)
        val large = FreeverbReverb(44100)
        large.roomSize = 0.95
        large.wet = 1f
        val largeOut = large.processStereo(impulse)
        val tailStart = 22050 * 2
        assertTrue(rms(largeOut.copyOfRange(tailStart, largeOut.size)) > rms(smallOut.copyOfRange(tailStart, smallOut.size)))
        assertTrue(large.estimatedRt60Seconds() > small.estimatedRt60Seconds())
        assertTrue(smallOut.all { it.isFinite() })
        small.clear()
        assertTrue(small.processStereo(FloatArray(200)).all { it == 0f })
    }

    @Test
    public fun stateVariableTapsSeparateFrequencies() {
        val sampleRate = 44100
        val lowTone = FloatArray(4410) { kotlin.math.sin(2.0 * PI * 100.0 * it / sampleRate).toFloat() }
        val highTone = FloatArray(4410) { kotlin.math.sin(2.0 * PI * 8000.0 * it / sampleRate).toFloat() }
        val lowPass = StateVariableFilter(sampleRate, cutoffHz = 500.0)
        assertTrue(rms(lowPass.render(lowTone, SvfTap.LOW_PASS)) > 0.4)
        lowPass.reset()
        assertTrue(rms(lowPass.render(highTone, SvfTap.LOW_PASS)) < 0.1)
        val highPass = StateVariableFilter(sampleRate, cutoffHz = 500.0)
        assertTrue(rms(highPass.render(highTone, SvfTap.HIGH_PASS)) > 0.3)
        val notch = StateVariableFilter(sampleRate, cutoffHz = 1000.0, resonance = 0.9)
        val notchOut = notch.render(FloatArray(4410) { kotlin.math.sin(2.0 * PI * 1000.0 * it / sampleRate).toFloat() }, SvfTap.NOTCH)
        assertTrue(rms(notchOut.copyOfRange(2205, 4410)) < 0.6, "notch attenuates at cutoff")
    }

    @Test
    public fun ladderFilterResonatesWithoutExploding() {
        val filter = LadderFilter(44100, cutoffHz = 800.0, resonance = 0.95)
        filter.drive = 4.0
        val noise = SeededNoise(2L).render(44100)
        val out = filter.render(noise)
        assertTrue(out.all { it.isFinite() && abs(it) < 2f })
        assertTrue(rms(out.copyOfRange(22050, 44100)) > 0.001)
        filter.reset()
        assertEquals(0f, filter.process(0f))
    }

    @Test
    public fun waveshaperAndBitCrusherQuantise() {
        val shaper = Waveshaper(ShapeCurve.FOLD, drive = 3.0)
        assertTrue(abs(shaper.shape(0.9f)) <= 0.8f)
        assertTrue(shaper.shape(0f) == 0f)
        val clipper = Waveshaper(ShapeCurve.HARD_CLIP, drive = 10.0)
        assertEquals(0.8f, clipper.shape(1f), 0.001f)
        val crusher = BitCrusher(bits = 2, downsampleFactor = 4)
        assertEquals(4, crusher.levels)
        val crushed = crusher.render(FloatArray(16) { it / 16f })
        for (block in 0 until 4) {
            val held = crushed[block * 4]
            assertTrue((block * 4 until block * 4 + 4).all { crushed[it] == held }, "sample-and-hold must hold")
        }
        assertTrue(crushed.all { abs(it) <= 1f })
    }

    @Test
    public fun pitchShifterOctaveUpDoublesFrequency() {
        val sampleRate = 44100
        val shifter = PitchShifter(sampleRate, windowSamples = 2048)
        shifter.ratio = 2.0
        val input = FloatArray(44100) { kotlin.math.sin(2.0 * PI * 220.0 * it / sampleRate).toFloat() * 0.7f }
        val shifted = shifter.render(input)
        val steady = shifted.copyOfRange(22050, 22050 + 16384)
        val estimated = Fft.dominantFrequency(steady, sampleRate)
        assertTrue(abs(estimated - 440.0) < 40.0, "shifted estimate $estimated")
        assertEquals(2048, shifter.latencySamples)
        shifter.reset()
        assertTrue(shifter.render(FloatArray(512)).all { it == 0f })
    }

    @Test
    public fun sphericalHeadModelMatchesWoodworth() {
        val head = SphericalHeadSpatializer(44100)
        assertEquals(0.0, head.interauralTimeDifference(0.0), 1e-9)
        val right = head.interauralTimeDifference(PI / 2)
        assertTrue(right in 0.00055..0.00075, "max ITD about 0.66 ms: $right")
        assertEquals(-right, head.interauralTimeDifference(-PI / 2), 1e-9)
        assertTrue(head.interauralLevelDifferenceDb(PI / 2, 6000.0) > head.interauralLevelDifferenceDb(PI / 2, 250.0))
        assertTrue(head.shadowCutoffHz(PI / 2) < head.shadowCutoffHz(0.0))
        assertTrue(head.pinnaNotchHz(0.6) > head.pinnaNotchHz(-0.6))
        val mono = FloatArray(4410) { kotlin.math.sin(2.0 * PI * 440.0 * it / 44100).toFloat() }
        val stereo = head.renderStereo(mono, azimuthRadians = PI / 2, distanceMeters = 2.0)
        val left = FloatArray(4410) { stereo[it * 2] }
        val rightChannel = FloatArray(4410) { stereo[it * 2 + 1] }
        assertTrue(rms(rightChannel) > rms(left), "source on the right must be louder right")
        val far = SphericalHeadSpatializer(44100).renderStereo(mono, 0.0, distanceMeters = 8.0)
        val near = SphericalHeadSpatializer(44100).renderStereo(mono, 0.0, distanceMeters = 1.0)
        assertTrue(rms(far) < rms(near) / 3.0)
    }

    @Test
    public fun noteMathRoundTrips() {
        assertEquals(440.0, NoteMath.midiToFrequency(69), 1e-9)
        assertEquals(69.0, NoteMath.frequencyToMidi(440.0), 1e-9)
        assertEquals(1200.0, NoteMath.centsBetween(440.0, 880.0), 1e-6)
        assertEquals(2.0, NoteMath.semitoneRatio(12.0), 1e-12)
        assertFailsWith<IllegalArgumentException> { NoteMath.midiToFrequency(128) }
    }
}
