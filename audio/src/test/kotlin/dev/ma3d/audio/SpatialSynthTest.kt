package dev.ma3d.audio

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class SpatialSynthTest {
    private fun constantClip(
        value: Float = 0.5f,
        frames: Int = 4410,
    ): AudioClip = AudioClip(44100, FloatArray(frames) { value })

    @Test
    public fun mixerPanAttenuationAndBuses() {
        val mixer = SpatialMixer()
        mixer.addBus(AudioBus("sfx", gain = 0.5f))
        val left =
            mixer.play(
                MixerVoice(0, constantClip(), Vec3(-5f, 0f, 0f), busName = "sfx", attenuation = AttenuationModel.NONE),
            )
        assertNotNull(left)
        val (buffer, stats) = mixer.render(256)
        var leftEnergy = 0.0
        var rightEnergy = 0.0
        for (i in 0 until 256) {
            leftEnergy += buffer[i * 2] * buffer[i * 2]
            rightEnergy += buffer[i * 2 + 1] * buffer[i * 2 + 1]
        }
        assertTrue(leftEnergy > rightEnergy * 4, "source on the left should pan left")
        assertEquals(1, stats.activeVoices)
        assertTrue(stats.peakLeft <= 1f)
        // Distance attenuation: farther is quieter.
        val near = SpatialMixer()
        near.play(MixerVoice(0, constantClip(), Vec3(0f, 0f, -1f)))
        val far = SpatialMixer()
        far.play(MixerVoice(0, constantClip(), Vec3(0f, 0f, -50f)))
        val nearPeak = near.render(128).second.peakLeft
        val farPeak = far.render(128).second.peakLeft
        assertTrue(nearPeak > farPeak * 4)
        // Muted bus renders silence.
        val muted = SpatialMixer()
        muted.addBus(AudioBus("muted", muted = true))
        muted.play(MixerVoice(0, constantClip(), Vec3.ZERO, busName = "muted"))
        assertEquals(0f, muted.render(64).second.peakLeft)
    }

    @Test
    public fun mixerVoiceStealingAndDoppler() {
        val mixer = SpatialMixer(maxVoices = 2)
        val low = mixer.play(MixerVoice(0, constantClip(frames = 44100), Vec3.ZERO, priority = 1))
        mixer.play(MixerVoice(0, constantClip(frames = 44100), Vec3.ZERO, priority = 5))
        assertNotNull(low)
        val stolen = mixer.play(MixerVoice(0, constantClip(frames = 44100), Vec3.ZERO, priority = 3))
        assertNotNull(stolen)
        assertNull(mixer.voice(low.id))
        assertEquals(2, mixer.voiceCount)
        // A lower-priority newcomer is rejected when full of important voices.
        val full = SpatialMixer(maxVoices = 1)
        full.play(MixerVoice(0, constantClip(frames = 44100), Vec3.ZERO, priority = 10))
        assertNull(full.play(MixerVoice(0, constantClip(), Vec3.ZERO, priority = 1)))
        // Approaching source pitches up, receding pitches down.
        val approaching = MixerVoice(0, constantClip(), Vec3(0f, 0f, -20f), velocity = Vec3(0f, 0f, 30f))
        val receding = MixerVoice(0, constantClip(), Vec3(0f, 0f, -20f), velocity = Vec3(0f, 0f, -30f))
        assertTrue(mixer.dopplerFactor(approaching) > 1f)
        assertTrue(mixer.dopplerFactor(receding) < 1f)
    }

    @Test
    public fun hrtfDelaysAndShadowing() {
        val hrtf = AnalyticHrtf()
        val listener = ListenerPose()
        val right = hrtf.gainsFor(Vec3(10f, 0f, 0f), listener)
        assertTrue(right.leftDelaySamples > 10f, "right source delays left ear: ${right.leftDelaySamples}")
        assertEquals(0f, right.rightDelaySamples)
        assertTrue(right.rightGain > right.leftGain)
        assertTrue(abs(right.azimuthDegrees - 90f) < 1f)
        val front = hrtf.gainsFor(Vec3(0f, 0f, -10f), listener)
        assertEquals(0f, front.leftDelaySamples)
        assertEquals(front.leftGain, front.rightGain, 1e-6f)
        val rendered = hrtf.render(constantClip(0.5f, 1024), Vec3(10f, 0f, 0f), listener)
        assertEquals(2048, rendered.size)
        var leftEnergy = 0.0
        var rightEnergy = 0.0
        for (i in 0 until 1024) {
            leftEnergy += rendered[i * 2] * rendered[i * 2]
            rightEnergy += rendered[i * 2 + 1] * rendered[i * 2 + 1]
        }
        assertTrue(rightEnergy > leftEnergy)
    }

    @Test
    public fun fftConvolutionMatchesNaive() {
        val signal = FloatArray(37) { (it % 7 - 3) / 3f }
        val impulse = FloatArray(11) { (it % 5 - 2) / 4f }
        val fast = Fft2.convolve(signal, impulse)
        val naive = FloatArray(signal.size + impulse.size - 1)
        for (i in signal.indices) {
            for (j in impulse.indices) naive[i + j] += signal[i] * impulse[j]
        }
        assertEquals(naive.size, fast.size)
        for (i in naive.indices) assertEquals(naive[i], fast[i], 1e-4f)
        // FFT round-trip.
        val real = DoubleArray(64) { it.toDouble() }
        val imag = DoubleArray(64)
        Fft2.transform(real, imag, inverse = false)
        Fft2.transform(real, imag, inverse = true)
        for (i in 0 until 64) assertEquals(i.toDouble(), real[i], 1e-9)
    }

    @Test
    public fun partitionedConvolverMatchesDirectWithLatency() {
        val impulse = PartitionedConvolver.syntheticImpulse(0.05, sampleRate = 8000, seed = 3L)
        val signal = FloatArray(4000) { if (it % 500 == 0) 1f else 0f }
        val convolver = PartitionedConvolver(impulse, partitionSize = 256, wetMix = 1f, dryMix = 0f)
        val wet = convolver.process(signal + FloatArray(2000))
        val direct = Fft2.convolve(signal, impulse)
        val latency = convolver.latencySamples
        var maxError = 0f
        for (i in direct.indices) {
            val rendered = wet[i + latency]
            maxError = maxOf(maxError, abs(rendered - direct[i]))
        }
        assertTrue(maxError < 0.02f, "partitioned convolution error $maxError")
        // Silence in, silence out (after tail).
        val quiet = PartitionedConvolver(impulse, partitionSize = 128)
        val out = quiet.process(FloatArray(1024))
        assertTrue(out.all { it == 0f })
    }

    @Test
    public fun fmAndGranularSynthesis() {
        val fm =
            FmSynth(
                operators =
                    listOf(
                        FmOperator(ratio = 1.0),
                        FmOperator(ratio = 3.01, level = 0.8f, decaySeconds = 0.2),
                    ),
            )
        fm.noteOn(69, 0.9f)
        val rendered = fm.render(4410)
        val rms = sqrt(rendered.sumOf { (it * it).toDouble() } / rendered.size)
        assertTrue(rms > 0.05, "FM render too quiet: $rms")
        assertTrue(rendered.all { it in -1f..1f })
        fm.noteOff(69)
        fm.render(44100)
        assertEquals(0, fm.activeVoices)
        // Parallel algorithm also sounds.
        val parallel = FmSynth(algorithm = FmAlgorithm.PARALLEL)
        parallel.noteOn(60)
        assertTrue(parallel.render(2048).any { abs(it) > 0.01f })

        val source = AudioClip.sine(440.0, 1.0, 44100)
        val granularA = GranularSynth(source, seed = 99L)
        val granularB = GranularSynth(source, seed = 99L)
        val a = granularA.render(8192)
        val b = granularB.render(8192)
        assertTrue(a.contentEquals(b), "granular must be deterministic for a seed")
        assertTrue(a.any { abs(it) > 0.01f })
        assertTrue(granularA.activeGrains > 0)
    }

    @Test
    public fun midiSequencerTempoMapAndRender() {
        val sequencer = MidiSequencer(ticksPerQuarter = 480)
        sequencer.setTempo(0, 120.0)
        sequencer.setTempo(960, 60.0)
        // 2 quarters at 120bpm = 1s, then 2 quarters at 60bpm = 2s.
        assertEquals(1.0, sequencer.tickToSeconds(960), 1e-9)
        assertEquals(3.0, sequencer.tickToSeconds(1920), 1e-9)
        assertEquals(1920L, sequencer.secondsToTick(3.0))
        sequencer.addNote(MidiNoteEvent(0, 69, 0.9f, 480))
        sequencer.addNote(MidiNoteEvent(480, 72, 0.9f, 480))
        sequencer.addNote(MidiNoteEvent(960, 76, 0.9f, 480))
        val synth = FmSynth()
        val rendered = sequencer.render(synth, 1.5)
        assertEquals((1.5 * 44100).toInt(), rendered.size)
        assertTrue(rendered.any { abs(it) > 0.01f })
        // Quantise + transpose.
        val sloppy = MidiSequencer()
        sloppy.addNote(MidiNoteEvent(123, 60, 0.8f, 100))
        assertEquals(1, sloppy.quantize(120))
        assertEquals(120L, sloppy.notes()[0].tick)
        sloppy.transpose(12)
        assertEquals(72, sloppy.notes()[0].note)
    }

    @Test
    public fun streamingRingBufferUnderrunAndResample() {
        val stream = StreamingSource(sourceSampleRate = 22050, outputSampleRate = 44100, capacityFrames = 1024)
        val pushed = stream.push(FloatArray(512) { 0.25f })
        assertEquals(512, pushed)
        val out = stream.pull(256)
        assertEquals(256, out.size)
        assertTrue(out.all { abs(it - 0.25f) < 0.01f || it == 0f })
        // Drain fully, then underruns are counted and silence returned.
        stream.pull(4096)
        val underrunsBefore = stream.underrunFrames
        val silence = stream.pull(128)
        assertTrue(silence.all { it == 0f })
        assertTrue(stream.underrunFrames > underrunsBefore)
        stream.markEndOfStream()
        assertTrue(stream.isDrained)
        // Overrun: capacity is respected.
        val small = StreamingSource(44100, 44100, capacityFrames = 64)
        assertEquals(64, small.push(FloatArray(200) { 1f }))
        assertTrue(small.overrunFrames > 0)
        // Pump feeds until low-water or EOS.
        var chunksLeft = 3
        val pumped = StreamingSource(44100, 44100, capacityFrames = 16384)
        val pump =
            StreamPump(
                pumped,
                provider = {
                    if (chunksLeft-- > 0) FloatArray(4096) { 0.1f } else null
                },
                lowWaterFrames = 16384,
            )
        pump.pump()
        assertTrue(pumped.endOfStream)
        assertEquals(3 * 4096, pumped.bufferedFrames)
    }
}
