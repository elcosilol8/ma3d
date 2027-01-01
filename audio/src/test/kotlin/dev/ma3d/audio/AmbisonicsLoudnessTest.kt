package dev.ma3d.audio

import dev.ma3d.math.Vec3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class AmbisonicsLoudnessTest {
    @Test
    public fun harmonicsCardinalDirections() {
        // Front (+X): W=1, Y=0, Z=0, X=1.
        val front = Ambisonics.harmonics(AmbisonicOrder.FIRST, Vec3(1f, 0f, 0f))
        assertEquals(1.0, front[0], 1e-12)
        assertEquals(0.0, front[1], 1e-12)
        assertEquals(0.0, front[2], 1e-12)
        assertEquals(1.0, front[3], 1e-12)
        // Left (+Y) and up (+Z).
        val left = Ambisonics.harmonics(AmbisonicOrder.FIRST, Vec3(0f, 1f, 0f))
        assertEquals(1.0, left[1], 1e-12)
        val up = Ambisonics.harmonics(AmbisonicOrder.SECOND, Vec3(0f, 0f, 1f))
        assertEquals(1.0, up[2], 1e-12)
        assertEquals(1.0, up[6], 1e-12) // R = (3z^2-1)/2 = 1 at zenith
        // World conversion round-trips.
        val world = Vec3(0.3f, -0.5f, 0.8f)
        val back = Ambisonics.directionToWorld(Ambisonics.directionFromWorld(world))
        assertEquals(world.x, back.x, 1e-6f)
        assertEquals(world.y, back.y, 1e-6f)
        assertEquals(world.z, back.z, 1e-6f)
        // World forward (-Z) is ambisonics front (+X).
        val forward = Ambisonics.directionFromWorld(Vec3(0f, 0f, -1f))
        assertEquals(1f, forward.x, 1e-6f)
        assertEquals(0f, forward.y, 1e-6f)
        assertEquals(0f, forward.z, 1e-6f)
    }

    @Test
    public fun encodeDecodeStereoPansCorrectly() {
        val frames = 256
        val source = FloatArray(frames) { sin(2.0 * PI * it / 32.0).toFloat() }

        fun energyOf(direction: Vec3): Pair<Double, Double> {
            val buffer = AmbisonicBuffer.silent(AmbisonicOrder.FIRST, frames)
            Ambisonics.encode(buffer, source, direction)
            val decoded = AmbisonicDecoder.stereo(AmbisonicOrder.FIRST).decode(buffer)
            val left = decoded[0].sumOf { (it * it).toDouble() }
            val right = decoded[1].sumOf { (it * it).toDouble() }
            return left to right
        }
        val (leftEnergy, rightEnergy) = energyOf(Vec3(0f, 1f, 0f)) // hard left
        assertTrue(leftEnergy > rightEnergy * 3, "left source: L=$leftEnergy R=$rightEnergy")
        val (left2, right2) = energyOf(Vec3(0f, -1f, 0f)) // hard right
        assertTrue(right2 > left2 * 3)
        val (left3, right3) = energyOf(Vec3(1f, 0f, 0f)) // centre
        assertEquals(left3, right3, left3 * 0.01)
        // Rear source is quieter in stereo than front (sampling decoder).
        val (leftRear, _) = energyOf(Vec3(-1f, 0f, 0f))
        assertTrue(leftRear < left3)
    }

    @Test
    public fun rotationMovesSoundField() {
        val frames = 128
        val source = FloatArray(frames) { 0.5f }
        val buffer = AmbisonicBuffer.silent(AmbisonicOrder.SECOND, frames)
        // Source at front.
        Ambisonics.encode(buffer, source, Vec3(1f, 0f, 0f))
        val energyBefore = buffer.energy()
        // Yaw +90° (counter-clockwise from above): front -> left.
        Ambisonics.rotate(buffer, yaw = PI / 2, pitch = 0.0, roll = 0.0)
        // Energy preserved by rotation (orthogonal transform).
        assertEquals(energyBefore, buffer.energy(), energyBefore * 1e-5)
        // Now Y channel carries the directional component, X ~ 0.
        val yEnergy = buffer.channels[1].sumOf { (it * it).toDouble() }
        val xEnergy = buffer.channels[3].sumOf { (it * it).toDouble() }
        assertTrue(yEnergy > xEnergy * 100, "after yaw: Y=$yEnergy X=$xEnergy")
        // Rotate back.
        Ambisonics.rotate(buffer, yaw = -PI / 2, pitch = 0.0, roll = 0.0)
        val xEnergyBack = buffer.channels[3].sumOf { (it * it).toDouble() }
        assertTrue(xEnergyBack > yEnergy * 0.9)
        // Pitch: front -> down for positive pitch about Y? R_y maps
        // +X toward -Z, so Z channel goes negative.
        val pitched = AmbisonicBuffer.silent(AmbisonicOrder.FIRST, frames)
        Ambisonics.encode(pitched, source, Vec3(1f, 0f, 0f))
        Ambisonics.rotate(pitched, yaw = 0.0, pitch = PI / 2, roll = 0.0)
        assertTrue(pitched.channels[2][0] < -0.4f, "pitched Z=${pitched.channels[2][0]}")
    }

    @Test
    public fun secondOrderRotationMatchesReencode() {
        // Encode at d, rotate by yaw, compare against encoding at R*d.
        val frames = 16
        val source = FloatArray(frames) { 1f }
        val direction = Ambisonics.directionFromAzimuthElevation(0.4, 0.3)
        val rotated = AmbisonicBuffer.silent(AmbisonicOrder.SECOND, frames)
        Ambisonics.encode(rotated, source, direction)
        Ambisonics.rotate(rotated, yaw = 0.7, pitch = 0.0, roll = 0.0)
        val expectedDirection = Ambisonics.directionFromAzimuthElevation(0.4 + 0.7, 0.3)
        val expected = AmbisonicBuffer.silent(AmbisonicOrder.SECOND, frames)
        Ambisonics.encode(expected, source, expectedDirection)
        for (channel in 0 until 9) {
            assertEquals(
                expected.channels[channel][0].toDouble(),
                rotated.channels[channel][0].toDouble(),
                1e-5,
                "channel $channel",
            )
        }
    }

    @Test
    public fun intensityVectorPointsAtSource() {
        val frames = 512
        val source = FloatArray(frames) { sin(2.0 * PI * it / 64.0).toFloat() }
        val buffer = AmbisonicBuffer.silent(AmbisonicOrder.FIRST, frames)
        val direction = Ambisonics.directionFromAzimuthElevation(PI / 3, 0.0)
        Ambisonics.encode(buffer, source, direction)
        val (estimated, magnitude) = Ambisonics.intensityVector(buffer)
        assertTrue(magnitude > 0.95, "single source magnitude $magnitude")
        assertEquals(direction.x, estimated.x, 0.02f)
        assertEquals(direction.y, estimated.y, 0.02f)
        // Diffuse: equal sources all around cancel.
        val diffuse = AmbisonicBuffer.silent(AmbisonicOrder.FIRST, frames)
        for (azimuth in listOf(0.0, PI / 2, PI, 3 * PI / 2)) {
            Ambisonics.encode(
                diffuse,
                source,
                Ambisonics.directionFromAzimuthElevation(azimuth, 0.0),
            )
        }
        val (_, diffuseMagnitude) = Ambisonics.intensityVector(diffuse)
        assertTrue(diffuseMagnitude < 0.05, "diffuse magnitude $diffuseMagnitude")
    }

    @Test
    public fun decoderLayoutsProduceExpectedChannels() {
        val buffer = AmbisonicBuffer.silent(AmbisonicOrder.FIRST, 64)
        Ambisonics.encode(buffer, FloatArray(64) { 0.25f }, Vec3(1f, 0f, 0f))
        assertEquals(2, AmbisonicDecoder.stereo(AmbisonicOrder.FIRST).decode(buffer).size)
        assertEquals(4, AmbisonicDecoder.quad(AmbisonicOrder.FIRST).decode(buffer).size)
        assertEquals(5, AmbisonicDecoder.surround51(AmbisonicOrder.FIRST).decode(buffer).size)
        assertEquals(8, AmbisonicDecoder.binauralRing(AmbisonicOrder.FIRST).decode(buffer).size)
        // Centre speaker loudest for a front source in 5.1.
        val decoded = AmbisonicDecoder.surround51(AmbisonicOrder.FIRST).decode(buffer)
        val energies = decoded.map { channel -> channel.sumOf { (it * it).toDouble() } }
        assertEquals(2, energies.indices.maxByOrNull { energies[it] })
    }

    @Test
    public fun loudnessOfKnownSignals() {
        val sampleRate = 48000
        // Full-scale 1 kHz sine, stereo, 3 seconds. K-weighting at 1 kHz
        // is ~0 dB; integrated should be near -3.01 LUFS (sine RMS) minus
        // the -0.691 offset, i.e. about -3.7 LUFS... per BS.1770 a
        // full-scale sine in one channel reads -3.01 LUFS by design of
        // the offset; stereo sums two channels: +3 dB.
        val frames = sampleRate * 3
        val sine =
            FloatArray(frames) { i ->
                sin(2.0 * PI * 1000.0 * i / sampleRate).toFloat()
            }
        val meter = LoudnessMeter(sampleRate)
        meter.process(arrayOf(sine, sine))
        val integrated = meter.integratedLufs()
        assertTrue(integrated in -1.5..1.5, "stereo FS sine integrated $integrated LUFS")
        // Half amplitude: -6.02 LU lower.
        val quiet = FloatArray(frames) { sine[it] * 0.5f }
        val meter2 = LoudnessMeter(sampleRate)
        meter2.process(arrayOf(quiet, quiet))
        assertEquals(integrated - 6.02, meter2.integratedLufs(), 0.15)
        // Silence: -inf, no crash.
        val silent = LoudnessMeter(sampleRate)
        silent.process(arrayOf(FloatArray(frames), FloatArray(frames)))
        assertEquals(Double.NEGATIVE_INFINITY, silent.integratedLufs())
        // Gating: loud half + silent half reads like the loud half alone.
        val gatedSignal = FloatArray(frames) { i -> if (i < frames / 2) sine[i] else 0f }
        val meter3 = LoudnessMeter(sampleRate)
        meter3.process(arrayOf(gatedSignal, gatedSignal))
        assertEquals(integrated, meter3.integratedLufs(), 0.6)
        val report = meter.report()
        assertTrue(report.truePeakDbtp in -0.5..0.5, "true peak ${report.truePeakDbtp}")
        assertTrue(report.samplePeakDbfs in -0.1..0.0)
    }

    @Test
    public fun truePeakCatchesInterSamplePeaks() {
        // Sine at fs/4 phase-shifted so samples miss the crest:
        // sample peak = sin(pi/4)=0.707, true peak = 1.0.
        val detector = TruePeakDetector(channels = 1)
        val samples =
            FloatArray(4096) { i ->
                sin(2.0 * PI * i / 4.0 + PI / 4).toFloat()
            }
        detector.processBlock(0, samples)
        assertTrue(detector.peakLinear() > 0.95, "true peak ${detector.peakLinear()}")
        assertTrue(detector.peakDbtp() > -0.5)
    }

    @Test
    public fun resamplerPreservesToneAndLength() {
        val inputRate = 44100
        val outputRate = 48000
        val input =
            FloatArray(inputRate) { i ->
                (0.8 * sin(2.0 * PI * 1000.0 * i / inputRate)).toFloat()
            }
        val output = PolyphaseResampler.convert(input, inputRate, outputRate)
        assertTrue(abs(output.size - outputRate) <= 2, "size ${output.size}")

        // RMS preserved, no gross distortion.
        fun rms(data: FloatArray): Double = sqrt(data.sumOf { (it * it).toDouble() } / data.size)
        assertEquals(rms(input), rms(output), 0.01)
        assertTrue(output.maxOf { abs(it) } <= 0.85f)
        // Downsample 48k -> 16k: length and anti-aliasing (tone survives,
        // a 12 kHz tone above Nyquist is removed).
        val highTone =
            FloatArray(outputRate) { i ->
                (0.8 * sin(2.0 * PI * 12000.0 * i / outputRate)).toFloat()
            }
        val downsampled = PolyphaseResampler.convert(highTone, outputRate, 16000)
        assertTrue(abs(downsampled.size - 16000) <= 2, "size ${downsampled.size}")
        assertTrue(rms(downsampled) < 0.05, "aliased energy ${rms(downsampled)}")
        // Identity.
        val identity = PolyphaseResampler.convert(input, inputRate, inputRate)
        assertTrue(identity.contentEquals(input))
    }

    @Test
    public fun resamplerStreamingMatchesOneShot() {
        val inputRate = 48000
        val outputRate = 44100
        val input =
            FloatArray(20000) { i ->
                (
                    0.5 * sin(2.0 * PI * 440.0 * i / inputRate) +
                        0.25 * sin(2.0 * PI * 3000.0 * i / inputRate)
                ).toFloat()
            }
        val oneShot = PolyphaseResampler.convert(input, inputRate, outputRate)
        val streaming = PolyphaseResampler(inputRate, outputRate)
        val chunks = mutableListOf<FloatArray>()
        var pos = 0
        while (pos < input.size) {
            val end = minOf(pos + 1024, input.size)
            chunks.add(streaming.process(input.copyOfRange(pos, end)))
            pos = end
        }
        chunks.add(streaming.process(FloatArray(0), endOfStream = true))
        val joined = chunks.fold(FloatArray(0)) { acc, chunk -> acc + chunk }
        assertEquals(oneShot.size, joined.size)
        var maxDiff = 0f
        for (i in oneShot.indices) {
            maxDiff = maxOf(maxDiff, abs(oneShot[i] - joined[i]))
        }
        assertTrue(maxDiff < 1e-5f, "streaming vs one-shot diff $maxDiff")
    }

    @Test
    public fun loudnessTargetGainRespectsCeiling() {
        val report =
            LoudnessReport(
                integratedLufs = -20.0,
                loudnessRangeLu = 6.0,
                maxMomentaryLufs = -12.0,
                maxShortTermLufs = -14.0,
                truePeakDbtp = -3.0,
                samplePeakDbfs = -3.2,
            )
        // To -14 LUFS needs +6 dB but ceiling -1 dBTP allows only +2.
        assertEquals(2.0, LoudnessTarget.gainToTarget(report, -14.0), 1e-9)
        assertEquals(-3.0, LoudnessTarget.gainToTarget(report, -23.0), 1e-9)
        assertEquals(2.0, LoudnessTarget.dbToLinear(6.0206), 0.001)
    }
}
