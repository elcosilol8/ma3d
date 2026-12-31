package dev.ma3d.audio

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class DspTest {
    @Test
    public fun oscillatorWaveformsAndFrequency() {
        val sine = Oscillator(Waveform.SINE, 440.0, 44100)
        val samples = sine.render(4096)
        val estimated = Fft.dominantFrequency(samples, 44100)
        assertTrue(abs(estimated - 440.0) < 15.0, "sine freq estimate: $estimated")

        val saw = Oscillator(Waveform.SAW, 220.0, 44100)
        val sawSamples = saw.render(4410)
        assertTrue(sawSamples.all { it in -1.2f..1.2f })
        assertTrue(AudioAnalysis.rms(sawSamples) > 0.4f)

        val noiseA = Oscillator(Waveform.NOISE, 440.0, 44100, seed = 5L).render(1000)
        val noiseB = Oscillator(Waveform.NOISE, 440.0, 44100, seed = 5L).render(1000)
        assertTrue(noiseA.contentEquals(noiseB))
    }

    @Test
    public fun adsrEnvelopeShape() {
        val envelope = AdsrEnvelope(0.01, 0.05, 0.6f, 0.1, sampleRate = 1000)
        envelope.noteOn()
        val attack = envelope.render(10)
        assertEquals(1f, attack.last(), 0.01f)
        val decayAndSustain = envelope.render(100)
        assertEquals(0.6f, decayAndSustain.last(), 0.01f)
        envelope.noteOff()
        val release = envelope.render(150)
        assertEquals(0f, release.last(), 0.01f)
        assertTrue(!envelope.isActive)
    }

    @Test
    public fun biquadResponses() {
        val lowpass = Biquad(BiquadType.LOWPASS, 1000.0, sampleRate = 44100)
        assertTrue(lowpass.magnitudeDbAt(100.0) > -1.0)
        assertTrue(lowpass.magnitudeDbAt(10000.0) < -20.0)
        val highpass = Biquad(BiquadType.HIGHPASS, 1000.0, sampleRate = 44100)
        assertTrue(highpass.magnitudeDbAt(100.0) < -20.0)
        assertTrue(highpass.magnitudeDbAt(10000.0) > -1.0)
        val peaking = Biquad(BiquadType.PEAKING, 1000.0, q = 1.0, gainDb = 12.0, sampleRate = 44100)
        assertTrue(peaking.magnitudeDbAt(1000.0) > 10.0)

        // Filtering a 100Hz sine with 1kHz lowpass keeps most energy.
        val signal = Oscillator(Waveform.SINE, 100.0, 44100).render(4410)
        val before = AudioAnalysis.rms(signal)
        lowpass.processBlock(signal)
        assertTrue(AudioAnalysis.rms(signal) > before * 0.8f)
    }

    @Test
    public fun delayChorusReverbProduceTails() {
        val impulse = FloatArray(44100)
        impulse[0] = 1f

        val delay = FeedbackDelay(delaySeconds = 0.1, feedback = 0.5f, mix = 0.5f)
        val delayed = impulse.copyOf()
        delay.processBlock(delayed)
        val echoIndex = (0.1 * 44100).toInt()
        assertTrue(abs(delayed[echoIndex]) > 0.2f, "echo at delay time: ${delayed[echoIndex]}")

        val reverb = SchroederReverb(wetMix = 0.5f)
        val reverbed = impulse.copyOf()
        reverb.processBlock(reverbed)
        val tailEnergy = AudioAnalysis.rms(reverbed.copyOfRange(22050, 44100))
        assertTrue(tailEnergy > 0.0001f, "reverb tail energy: $tailEnergy")

        val ir = ConvolutionReverb.syntheticIr(0.5, decaySeconds = 0.2)
        val convolution = ConvolutionReverb(ir, wetMix = 0.5f)
        val convolved = FloatArray(22050)
        convolved[0] = 1f
        convolution.processBlock(convolved)
        assertTrue(AudioAnalysis.rms(convolved) > 0.001f)

        val chorus = Chorus()
        val chorused = Oscillator(Waveform.SINE, 440.0, 44100).render(4410)
        chorus.processBlock(chorused)
        assertTrue(chorused.all { it.isFinite() })
    }

    @Test
    public fun compressorAndLimiter() {
        val compressor = Compressor(thresholdDb = -20.0, ratio = 10.0, makeupDb = 0.0)
        val loud = FloatArray(44100) { 0.9f }
        compressor.processBlock(loud)
        assertTrue(compressor.gainReductionDb > 5.0, "gain reduction: ${compressor.gainReductionDb}")
        assertTrue(loud.last() < 0.5f)

        val limiter = Limiter(ceiling = 0.8f)
        val hot = FloatArray(1000) { 2f }
        limiter.processBlock(hot)
        assertTrue(hot.all { abs(it) <= 0.8f + 1e-6f })
    }

    @Test
    public fun fftRoundtripAndSpectrum() {
        val real = DoubleArray(64) { kotlin.math.sin(it * 0.5) }
        val original = real.copyOf()
        val imaginary = DoubleArray(64)
        Fft.transform(real, imaginary)
        Fft.transform(real, imaginary, inverse = true)
        for (i in real.indices) {
            assertEquals(original[i], real[i], 1e-9)
            assertEquals(0.0, imaginary[i], 1e-9)
        }
        val spectrum =
            Fft.magnitudeSpectrum(
                Oscillator(Waveform.SINE, 1000.0, 8000).render(1024),
            )
        val peakBin = spectrum.indices.maxByOrNull { spectrum[it] } ?: 0
        val peakFrequency = peakBin * 8000.0 / 1024
        assertTrue(abs(peakFrequency - 1000.0) < 20.0, "peak at $peakFrequency")
    }

    @Test
    public fun sequencerAndTheory() {
        assertEquals(440.0, MusicTheory.midiToFrequency(69), 1e-9)
        assertEquals("A4", MusicTheory.noteName(69))
        assertEquals("C4", MusicTheory.noteName(60))
        val triad = MusicTheory.triad(60, MusicTheory.MAJOR_SCALE, 0)
        assertEquals(listOf(60, 64, 67), triad)

        val rhythm = StepSequencer.euclidean(3, 8)
        assertEquals(3, rhythm.count { it })
        assertEquals(8, rhythm.size)

        val sequencer = StepSequencer(bpm = 120.0)
        val steps =
            listOf(
                SequenceStep(60),
                SequenceStep(null),
                SequenceStep(64),
                SequenceStep(67),
                SequenceStep(72),
                SequenceStep(null),
                SequenceStep(67),
                SequenceStep(64),
            )
        val clip = sequencer.render(steps, repeats = 2)
        assertTrue(clip.peak() > 0.05f)
        assertTrue(clip.samples.all { it.isFinite() })
        val clipAgain = StepSequencer(bpm = 120.0).render(steps, repeats = 2)
        assertTrue(clip.samples.contentEquals(clipAgain.samples))
    }

    @Test
    public fun synthPolyphony() {
        val synth = Synth(maxVoices = 8)
        synth.noteOn(60)
        synth.noteOn(64)
        synth.noteOn(67)
        assertEquals(3, synth.activeVoiceCount)
        val rendered = synth.render(22050)
        assertTrue(AudioAnalysis.rms(rendered) > 0.01f)
        synth.allNotesOff()
        synth.render(44100)
        assertEquals(0, synth.activeVoiceCount)
    }

    @Test
    public fun hrtfDelaysFarEar() {
        val clip = AudioClip(44100, FloatArray(1000) { if (it == 0) 1f else 0f })
        // Source to the left (positive azimuth): right ear delayed.
        val stereo = HrtfSpatializer.renderStereo(clip, azimuthRadians = 1.2, distanceMeters = 1.0)

        fun firstNonZero(channel: Int): Int {
            var frame = 0
            while (frame * 2 + channel < stereo.size) {
                if (abs(stereo[frame * 2 + channel]) > 0.001f) return frame
                frame++
            }
            return -1
        }
        val leftStart = firstNonZero(0)
        val rightStart = firstNonZero(1)
        assertTrue(rightStart > leftStart, "ITD: left $leftStart right $rightStart")
        assertTrue(HrtfSpatializer.interauralTimeDifference(1.57) > 0.0005)
        assertEquals(0.0, HrtfSpatializer.interauralTimeDifference(0.0), 1e-12)

        val (azimuth, _, distance) =
            HrtfSpatializer.sphericalCoordinates(
                source = Vec3(-2f, 0f, -2f),
                listener = Vec3.ZERO,
                listenerForward = Vec3(0f, 0f, -1f),
                listenerRight = Vec3(1f, 0f, 0f),
                listenerUp = Vec3.UP,
            )
        assertTrue(azimuth > 0.5, "source left azimuth: $azimuth")
        assertEquals(2.828, distance, 0.01)
        assertTrue(HrtfSpatializer.dopplerFactor(34.3) > 1.09)
    }

    @Test
    public fun wavRoundtrip() {
        val clip = AudioClip.sine(330.0, 0.25, 22050)
        val encoded = WavWriter.encode(clip)
        val decoded = WavReader.decode(encoded)
        assertEquals(22050, decoded.sampleRate)
        assertEquals(1, decoded.channels)
        assertEquals(clip.samples.size, decoded.interleaved.size)
        for (i in clip.samples.indices step 97) {
            assertEquals(clip.samples[i], decoded.interleaved[i], 0.001f)
        }
    }

    @Test
    public fun analysisHelpers() {
        val sine = Oscillator(Waveform.SINE, 440.0, 44100).render(44100)
        assertEquals(0.707f, AudioAnalysis.rms(sine), 0.01f)
        assertTrue(AudioAnalysis.peakDbfs(sine) > -0.5)
        val centroid =
            AudioAnalysis.spectralCentroid(
                Oscillator(Waveform.SINE, 1000.0, 44100).render(4096),
                44100,
            )
        assertTrue(abs(centroid - 1000.0) < 100.0, "centroid: $centroid")
        val normalized = AudioAnalysis.normalize(floatArrayOf(0.1f, -0.2f), 1f)
        assertEquals(1f, normalized.maxOf { abs(it) }, 1e-6f)
        assertTrue(Distortion.tanhDrive(0.5f, 2f) > 0.5f)
        assertEquals(0.5f, Distortion.bitCrush(0.51f, 1), 1e-6f)
    }
}
