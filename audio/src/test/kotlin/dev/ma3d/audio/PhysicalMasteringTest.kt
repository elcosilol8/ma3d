package dev.ma3d.audio

import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PhysicalMasteringTest {
    private fun rms(samples: FloatArray): Double {
        var sum = 0.0
        for (sample in samples) sum += sample.toDouble() * sample
        return sqrt(sum / samples.size)
    }

    private fun dominantFrequency(
        samples: FloatArray,
        sampleRate: Int,
    ): Double {
        var crossings = 0
        for (i in 1 until samples.size) {
            if ((samples[i] >= 0) != (samples[i - 1] >= 0)) crossings++
        }
        return crossings / 2.0 * sampleRate / samples.size
    }

    @Test
    fun pluckedStringSoundsAtPitchAndDecays() {
        val string = PhysicalModeling.PluckedString(sampleRate = 48000)
        string.pluck(frequencyHz = 220.0, velocity = 0.8f, damping = 0.996)
        val first = FloatArray(4800)
        string.render(first)
        val later = FloatArray(48000)
        string.render(later)
        assertTrue(rms(first) > 0.01, "pluck RMS ${rms(first)}")
        // Pitch by autocorrelation: zero crossings are dominated by the
        // bright harmonics of a fresh pluck.
        val segment = later.copyOfRange(0, 9600)
        var bestLag = 0
        var bestCorrelation = Double.NEGATIVE_INFINITY
        for (lag in 96..480) {
            var correlation = 0.0
            for (i in 0 until segment.size - lag) correlation += segment[i].toDouble() * segment[i + lag]
            if (correlation > bestCorrelation) {
                bestCorrelation = correlation
                bestLag = lag
            }
        }
        val frequency = 48000.0 / bestLag
        assertTrue(frequency in 200.0..245.0, "estimated frequency $frequency (lag $bestLag)")
        assertTrue(rms(later.copyOfRange(40000, 48000)) < rms(first), "string should decay")
        // Deterministic: same seed, same render.
        val again = PhysicalModeling.PluckedString(sampleRate = 48000)
        again.pluck(frequencyHz = 220.0, velocity = 0.8f, damping = 0.996)
        val renderedAgain = FloatArray(4800)
        again.render(renderedAgain)
        assertContentEquals(first, renderedAgain)
    }

    @Test
    fun modalResonatorRingsAndDecays() {
        val bell = PhysicalModeling.ModalResonator(sampleRate = 48000)
        bell.strike(440.0, PhysicalModeling.ModalResonator.bellModes(), velocity = 1f)
        val samples = FloatArray(48000)
        bell.render(samples)
        assertTrue(samples.maxOf { abs(it) } > 0.05f)
        assertTrue(rms(samples.copyOfRange(40000, 48000)) < rms(samples.copyOfRange(0, 8000)))
        val drum = PhysicalModeling.ModalResonator(sampleRate = 48000)
        drum.strike(120.0, PhysicalModeling.ModalResonator.drumModes())
        val drumSamples = FloatArray(24000)
        drum.render(drumSamples)
        assertTrue(rms(drumSamples.copyOfRange(0, 4000)) > rms(drumSamples.copyOfRange(20000, 24000)))
    }

    @Test
    fun formantVoiceProducesVoicedSignal() {
        val voice = PhysicalModeling.FormantVoice(sampleRate = 48000)
        voice.fundamentalHz = 120.0
        voice.setVowel(PhysicalModeling.FormantVoice.VOWEL_A)
        val samples = FloatArray(48000)
        voice.render(samples)
        assertTrue(rms(samples) > 0.001, "voice RMS ${rms(samples)}")
        assertTrue(samples.all { it.isFinite() && abs(it) < 2f })
        voice.morphVowel(PhysicalModeling.FormantVoice.VOWEL_A, PhysicalModeling.FormantVoice.VOWEL_I, 0.5)
        val morphed = FloatArray(4800)
        voice.render(morphed)
        assertTrue(morphed.any { it != 0f })
    }

    @Test
    fun wavetableMorphsAndStaysInRange() {
        val oscillator = PhysicalModeling.WavetableOscillator(sampleRate = 48000)
        oscillator.addHarmonicTable(doubleArrayOf(1.0))
        oscillator.addHarmonicTable(doubleArrayOf(1.0, 0.5, 0.33, 0.25, 0.2))
        assertEquals(2, oscillator.tableCount)
        oscillator.morphPosition = 0.0
        val sine = FloatArray(4800)
        oscillator.render(sine, frequencyHz = 440.0)
        val frequency = dominantFrequency(sine, 48000)
        assertTrue(frequency in 400.0..480.0, "wavetable frequency $frequency")
        oscillator.morphPosition = 1.0
        oscillator.resetPhase()
        val rich = FloatArray(4800)
        oscillator.render(rich, frequencyHz = 440.0)
        assertTrue(rich.maxOf { abs(it) } <= 1.01f)
        assertTrue(rms(rich) > rms(sine) * 0.6)
    }

    @Test
    fun phaseVocoderStretchesAndShifts() {
        val vocoder = PhysicalModeling.PhaseVocoder(frameSize = 2048, hopSize = 512)
        val input = FloatArray(48000) { (sin(2.0 * PI * 440.0 * it / 48000.0) * 0.5).toFloat() }
        val stretched = vocoder.timeStretch(input, factor = 2.0)
        assertEquals(96000, stretched.size)
        val stretchedFrequency = dominantFrequency(stretched.copyOfRange(20000, 60000), 48000)
        assertTrue(stretchedFrequency in 400.0..480.0, "stretched frequency $stretchedFrequency")
        val shifted = vocoder.pitchShift(input, semitones = 12.0)
        assertEquals(input.size, shifted.size)
        val shiftedFrequency = dominantFrequency(shifted.copyOfRange(10000, 30000), 48000)
        assertTrue(shiftedFrequency in 760.0..1000.0, "shifted frequency $shiftedFrequency")
    }

    @Test
    fun crossoverReconstructsSignal() {
        val crossover = PhysicalModeling.LinkwitzRileyCrossover(48000, 1000.0)
        var inputEnergy = 0.0
        var outputEnergy = 0.0
        var lowEnergy = 0.0
        var highEnergy = 0.0
        for (i in 0 until 4800) {
            val input = sin(2.0 * PI * 440.0 * i / 48000.0).toFloat()
            val (low, high) = crossover.process(input)
            if (i > 2400) {
                // LR4 low+high is an allpass: energy is preserved even though
                // phase shifts, so compare energies, not samples.
                inputEnergy += input.toDouble() * input
                val summed = low + high
                outputEnergy += summed.toDouble() * summed
                lowEnergy += low.toDouble() * low
                highEnergy += high.toDouble() * high
            }
        }
        assertTrue(abs(outputEnergy / inputEnergy - 1.0) < 0.1, "crossover energy ratio ${outputEnergy / inputEnergy}")
        assertTrue(lowEnergy > highEnergy * 4, "440 Hz should land mostly in the low band")
    }

    @Test
    fun compressorReducesDynamics() {
        val compressor =
            MasteringChain.Compressor(
                sampleRate = 48000,
                thresholdDb = -20.0,
                ratio = 4.0,
                attackMillis = 1.0,
                releaseMillis = 50.0,
                kneeDb = 0.0,
            )
        // Static curve: -8 dB in, threshold -20, ratio 4 -> -20 + 12/4 = -17.
        assertEquals(-9.0, compressor.staticGainDb(-8.0), 1e-9)
        assertEquals(0.0, compressor.staticGainDb(-30.0), 1e-9)
        val loud = FloatArray(48000) { (sin(2.0 * PI * 440.0 * it / 48000.0) * 0.9).toFloat() }
        val before = rms(loud)
        compressor.processBlock(loud)
        assertTrue(rms(loud) < before * 0.7, "compressed RMS ${rms(loud)} vs $before")
        assertTrue(compressor.gainReductionDb < -3.0)
    }

    @Test
    fun multibandCompressorPreservesSignal() {
        val multiband = MasteringChain.MultibandCompressor(sampleRate = 48000)
        val samples =
            FloatArray(48000) {
                (sin(2.0 * PI * 60.0 * it / 48000.0) * 0.6 + sin(2.0 * PI * 8000.0 * it / 48000.0) * 0.2).toFloat()
            }
        multiband.processBlock(samples)
        assertTrue(samples.all { it.isFinite() })
        assertTrue(rms(samples) > 0.05)
        val (low, _, _) = multiband.gainReductionsDb()
        assertTrue(low < 0.0, "low band should compress, got $low")
    }

    @Test
    fun limiterRespectsCeiling() {
        val limiter =
            MasteringChain.LookaheadLimiter(
                sampleRate = 48000,
                ceilingDb = -1.0,
                lookaheadSamples = 256,
            )
        val samples =
            FloatArray(48000) {
                val burst = if (it % 4800 < 240) 1.5 else 0.3
                (sin(2.0 * PI * 440.0 * it / 48000.0) * burst).toFloat()
            }
        limiter.processBlock(samples)
        val ceiling = MasteringChain.dbToGain(-1.0)
        assertTrue(samples.maxOf { abs(it) } <= ceiling + 1e-6, "peak ${samples.maxOf { abs(it) }}")
        assertTrue(limiter.gainReductionDb <= 0.0)
    }

    @Test
    fun loudnessMeterMeasuresKnownLevel() {
        val meter = MasteringChain.LoudnessMeter(sampleRate = 48000, channelCount = 2)
        // Full-scale-ish stereo sine at 1 kHz: K-weighting is near unity there,
        // so integrated loudness should sit a few LU below 0.
        val samples = FloatArray(48000 * 2 * 3)
        for (frame in 0 until 48000 * 3) {
            val value = (sin(2.0 * PI * 1000.0 * frame / 48000.0) * 0.5).toFloat()
            samples[frame * 2] = value
            samples[frame * 2 + 1] = value
        }
        meter.processInterleaved(samples)
        val integrated = meter.integratedLufs()
        assertTrue(integrated in -12.0..-3.0, "integrated $integrated LUFS")
        assertTrue(meter.samplePeakDb in -6.5..-5.5)
        val gain = meter.gainToTargetDb(-14.0)
        assertTrue(abs(integrated + gain - -14.0) < 0.01)
        val silence = MasteringChain.LoudnessMeter(sampleRate = 48000, channelCount = 1)
        silence.processInterleaved(FloatArray(48000 * 2))
        assertTrue(silence.integratedLufs() == Double.NEGATIVE_INFINITY)
    }

    @Test
    fun ditherQuantisesToTargetDepth() {
        val ditherer = MasteringChain.Ditherer(targetBits = 16, seed = 5L)
        val samples = FloatArray(10000) { sin(it * 0.01).toFloat() * 0.5f }
        val pcm = ditherer.toPcm(samples)
        assertTrue(pcm.all { it in -32768..32767 })
        val again = MasteringChain.Ditherer(targetBits = 16, seed = 5L)
        assertContentEquals(pcm, again.toPcm(samples))
        val quiet = MasteringChain.Ditherer(targetBits = 8, seed = 1L)
        val quietPcm = quiet.toPcm(FloatArray(1000) { 0.001f })
        assertTrue(quietPcm.all { it in -2..2 })
    }

    @Test
    fun sampleRateConverterChangesLengthAndPreservesTone() {
        val converter = MasteringChain.SampleRateConverter(kernelHalfWidth = 16)
        val input = FloatArray(44100) { (sin(2.0 * PI * 440.0 * it / 44100.0) * 0.5).toFloat() }
        val upsampled = converter.convert(input, sourceRate = 44100, targetRate = 48000)
        assertEquals(48000, upsampled.size)
        val frequency = dominantFrequency(upsampled.copyOfRange(10000, 30000), 48000)
        assertTrue(frequency in 410.0..470.0, "converted frequency $frequency")
        assertTrue(rms(upsampled) in 0.25..0.45, "converted RMS ${rms(upsampled)}")
        val downsampled = converter.convert(upsampled, sourceRate = 48000, targetRate = 22050)
        assertEquals(22050, downsampled.size)
        assertContentEquals(input, converter.convert(input, 44100, 44100))
    }
}
