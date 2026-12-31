package dev.ma3d.audio

import dev.ma3d.math.Vec3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Spatial mixer, analytic HRTF, partitioned FFT convolution reverb,
 * FM/granular synthesis, a MIDI sequencer and a streaming ring buffer.
 * Everything renders offline into float buffers, deterministically, so the
 * same graph produces bit-identical output in tests and in the engine.
 */

public data class ListenerPose(
    public val position: Vec3 = Vec3.ZERO,
    public val forward: Vec3 = Vec3(0f, 0f, -1f),
    public val up: Vec3 = Vec3(0f, 1f, 0f),
    public val velocity: Vec3 = Vec3.ZERO,
) {
    public fun right(): Vec3 = forward.cross(up).normalizedOrZero()
}

internal fun Vec3.normalizedOrZero(): Vec3 {
    val len = length()
    return if (len > 1e-9f) this / len else Vec3.ZERO
}

public enum class AttenuationModel { INVERSE, LINEAR, EXPONENTIAL, NONE }

public class AudioBus(
    public val name: String,
    public var gain: Float = 1f,
    public var muted: Boolean = false,
) {
    init {
        require(name.isNotBlank()) { "bus name must not be blank" }
    }

    internal var peakLeft: Float = 0f
    internal var peakRight: Float = 0f

    public fun peak(): Float = max(peakLeft, peakRight)

    public fun resetPeak() {
        peakLeft = 0f
        peakRight = 0f
    }
}

@Suppress("LongParameterList") // voice descriptor: one field per mixer input, grouped by design.
public class MixerVoice(
    public val id: Int,
    public val clip: AudioClip,
    public var position: Vec3,
    public var velocity: Vec3 = Vec3.ZERO,
    public var gain: Float = 1f,
    public var pitch: Float = 1f,
    public var loop: Boolean = false,
    public var busName: String = "master",
    public var priority: Int = 0,
    public var occlusion: Float = 0f,
    public var reverbSend: Float = 0f,
    public val attenuation: AttenuationModel = AttenuationModel.INVERSE,
    public val minDistance: Float = 1f,
    public val maxDistance: Float = 100f,
) {
    internal var cursor: Double = 0.0
    internal var lowpassState: Float = 0f
    public var finished: Boolean = false
        internal set

    public fun restart() {
        cursor = 0.0
        finished = false
        lowpassState = 0f
    }

    public val progress: Float
        get() = if (clip.samples.isEmpty()) 1f else (cursor / clip.samples.size).toFloat().coerceIn(0f, 1f)
}

public data class RenderStats(
    public val activeVoices: Int,
    public val peakLeft: Float,
    public val peakRight: Float,
    public val rms: Float,
    public val clippedSamples: Int,
)

/**
 * Stereo 3D mixer: distance attenuation (3 models), constant-power pan,
 * doppler pitch shift, one-pole occlusion filtering, per-bus gain/mute,
 * reverb send tap and priority voice stealing at a voice cap.
 */
public class SpatialMixer(
    public val sampleRate: Int = 44100,
    public val maxVoices: Int = 32,
    public val speedOfSound: Float = 343f,
) {
    init {
        require(sampleRate > 0 && maxVoices >= 1) { "sampleRate/maxVoices must be positive" }
    }

    private val buses: LinkedHashMap<String, AudioBus> = linkedMapOf("master" to AudioBus("master"))
    private val voices: LinkedHashMap<Int, MixerVoice> = LinkedHashMap()
    private var nextId: Int = 1

    public var listener: ListenerPose = ListenerPose()
    public var masterGain: Float = 1f

    /** Last render's reverb-send mono tap, for feeding a reverb. */
    public var lastReverbSend: FloatArray = FloatArray(0)
        private set

    public fun addBus(bus: AudioBus): AudioBus {
        require(bus.name !in buses) { "duplicate bus: ${bus.name}" }
        buses[bus.name] = bus
        return bus
    }

    public fun bus(name: String): AudioBus? = buses[name]

    public fun buses(): List<AudioBus> = buses.values.toList()

    public val voiceCount: Int get() = voices.values.count { !it.finished }

    /**
     * Starts a voice; at the cap, the quietest lowest-priority voice is
     * stolen, or the new voice is rejected (returns null) if it would be
     * the least important one.
     */
    public fun play(voice: MixerVoice): MixerVoice? {
        require(voice.busName in buses) { "unknown bus: ${voice.busName}" }
        val active = voices.values.filter { !it.finished }
        if (active.size >= maxVoices) {
            val victim = active.minWithOrNull(compareBy({ it.priority }, { audibility(it) }))
            if (victim == null || voice.priority < victim.priority) return null
            voices.remove(victim.id)
        }
        val stored =
            MixerVoice(
                id = nextId++,
                clip = voice.clip,
                position = voice.position,
                velocity = voice.velocity,
                gain = voice.gain,
                pitch = voice.pitch,
                loop = voice.loop,
                busName = voice.busName,
                priority = voice.priority,
                occlusion = voice.occlusion,
                reverbSend = voice.reverbSend,
                attenuation = voice.attenuation,
                minDistance = voice.minDistance,
                maxDistance = voice.maxDistance,
            )
        voices[stored.id] = stored
        return stored
    }

    public fun stop(id: Int): Boolean = voices.remove(id) != null

    public fun stopAll() {
        voices.clear()
    }

    public fun voice(id: Int): MixerVoice? = voices[id]

    /** Estimated audibility at the listener; drives stealing and culling. */
    public fun audibility(voice: MixerVoice): Float {
        val distance = (voice.position - listener.position).length()
        return voice.gain * attenuationGain(voice, distance)
    }

    public fun attenuationGain(
        voice: MixerVoice,
        distance: Float,
    ): Float {
        val d = max(distance, 0.001f)
        return when (voice.attenuation) {
            AttenuationModel.NONE -> 1f
            AttenuationModel.INVERSE -> (voice.minDistance / max(d, voice.minDistance)).coerceIn(0f, 1f)
            AttenuationModel.LINEAR -> {
                if (d <= voice.minDistance) {
                    1f
                } else {
                    (1f - (d - voice.minDistance) / max(voice.maxDistance - voice.minDistance, 0.001f)).coerceIn(0f, 1f)
                }
            }
            AttenuationModel.EXPONENTIAL ->
                (voice.minDistance / max(d, voice.minDistance)).pow(2f).coerceIn(0f, 1f)
        }
    }

    /** Doppler pitch factor for a voice relative to the listener. */
    public fun dopplerFactor(voice: MixerVoice): Float {
        val toListener = (listener.position - voice.position).normalizedOrZero()
        if (toListener == Vec3.ZERO) return 1f
        val sourceToward = voice.velocity.dot(toListener)
        val listenerToward = listener.velocity.dot(toListener * -1f)
        val numerator = speedOfSound + listenerToward
        val denominator = max(speedOfSound - sourceToward, speedOfSound * 0.1f)
        return (numerator / denominator).coerceIn(0.5f, 2f)
    }

    /** Renders interleaved stereo; returns buffer plus statistics. */
    public fun render(frames: Int): Pair<FloatArray, RenderStats> {
        require(frames >= 0) { "frames must be >= 0" }
        val out = FloatArray(frames * 2)
        val send = FloatArray(frames)
        val right = listener.right()
        var activeCount = 0
        for (voice in voices.values) {
            if (voice.finished) continue
            val bus = buses[voice.busName] ?: continue
            if (bus.muted) continue
            activeCount++
            val delta = voice.position - listener.position
            val distance = delta.length()
            val gain = voice.gain * bus.gain * attenuationGain(voice, distance)
            if (gain <= 1e-6f) {
                advanceCursor(voice, frames)
                continue
            }
            val direction = delta.normalizedOrZero()
            val pan = direction.dot(right).coerceIn(-1f, 1f)
            val panAngle = (pan + 1f) * (PI.toFloat() / 4f)
            val gainLeft = gain * cos(panAngle)
            val gainRight = gain * sin(panAngle)
            val rate = voice.pitch * dopplerFactor(voice) * voice.clip.sampleRate.toFloat() / sampleRate
            val occlusionCoeff = 1f - voice.occlusion.coerceIn(0f, 1f) * 0.95f
            for (frame in 0 until frames) {
                val sample = sampleVoice(voice, rate) ?: break
                voice.lowpassState += occlusionCoeff * (sample - voice.lowpassState)
                val filtered = if (voice.occlusion > 0f) voice.lowpassState else sample
                out[frame * 2] += filtered * gainLeft
                out[frame * 2 + 1] += filtered * gainRight
                send[frame] += filtered * gain * voice.reverbSend
                bus.peakLeft = max(bus.peakLeft, abs(filtered * gainLeft))
                bus.peakRight = max(bus.peakRight, abs(filtered * gainRight))
            }
        }
        var peakL = 0f
        var peakR = 0f
        var sumSquares = 0.0
        var clipped = 0
        for (frame in 0 until frames) {
            for (channel in 0 until 2) {
                var value = out[frame * 2 + channel] * masterGain
                if (abs(value) > 1f) clipped++
                value = value.coerceIn(-1f, 1f)
                out[frame * 2 + channel] = value
                sumSquares += value.toDouble() * value
                if (channel == 0) peakL = max(peakL, abs(value)) else peakR = max(peakR, abs(value))
            }
        }
        lastReverbSend = send
        voices.values.removeAll { it.finished }
        val rms = if (frames > 0) sqrt(sumSquares / (frames * 2)).toFloat() else 0f
        return out to RenderStats(activeCount, peakL, peakR, rms, clipped)
    }

    private fun advanceCursor(
        voice: MixerVoice,
        frames: Int,
    ) {
        val rate = voice.pitch * voice.clip.sampleRate.toFloat() / sampleRate
        voice.cursor += frames * rate
        if (!voice.loop && voice.cursor >= voice.clip.samples.size) voice.finished = true
        if (voice.loop && voice.clip.samples.isNotEmpty()) {
            voice.cursor %= voice.clip.samples.size
        }
    }

    private fun sampleVoice(
        voice: MixerVoice,
        rate: Float,
    ): Float? {
        val samples = voice.clip.samples
        if (samples.isEmpty()) {
            voice.finished = true
            return null
        }
        if (voice.cursor >= samples.size) {
            if (voice.loop) {
                voice.cursor %= samples.size
            } else {
                voice.finished = true
                return null
            }
        }
        val index = voice.cursor.toInt()
        val frac = (voice.cursor - index).toFloat()
        val a = samples[index]
        val b =
            if (index + 1 < samples.size) {
                samples[index + 1]
            } else if (voice.loop) {
                samples[0]
            } else {
                a
            }
        voice.cursor += rate
        return a + (b - a) * frac
    }
}

// ------------------------------------------------------------------- HRTF

public data class HrtfGains(
    public val leftGain: Float,
    public val rightGain: Float,
    public val leftDelaySamples: Float,
    public val rightDelaySamples: Float,
    public val azimuthDegrees: Float,
    public val elevationDegrees: Float,
)

/**
 * Analytic HRTF approximation: Woodworth ITD (head radius 8.75 cm),
 * frequency-independent ILD plus a one-pole head-shadow lowpass per ear
 * whose cutoff drops for the shadowed ear, and a pinna-ish elevation tilt.
 * Not a measured HRTF set — a cheap, plausible spatialiser.
 */
public class AnalyticHrtf(
    public val sampleRate: Int = 44100,
    public val headRadiusMeters: Float = 0.0875f,
    public val speedOfSound: Float = 343f,
) {
    private var leftState: Float = 0f
    private var rightState: Float = 0f
    private val leftDelay = FractionalDelay(64)
    private val rightDelay = FractionalDelay(64)

    public fun gainsFor(
        source: Vec3,
        listener: ListenerPose,
    ): HrtfGains {
        val delta = source - listener.position
        val distance = max(delta.length(), 0.001f)
        val direction = delta / distance
        val right = listener.right()
        val forward = listener.forward.normalizedOrZero()
        val up = listener.up.normalizedOrZero()
        val x = direction.dot(right)
        val y = direction.dot(up)
        val z = direction.dot(forward)
        val azimuth = atan2(x.toDouble(), z.toDouble())
        val elevation = atan2(y.toDouble(), sqrt((x * x + z * z).toDouble()))
        // Woodworth: ITD = (r/c) * (theta + sin theta) for the far ear.
        val itdSeconds = (headRadiusMeters / speedOfSound) * (abs(azimuth) + sin(abs(azimuth))).toFloat()
        val itdSamples = itdSeconds * sampleRate
        val leftDelaySamples = if (azimuth > 0) itdSamples else 0f
        val rightDelaySamples = if (azimuth < 0) itdSamples else 0f
        val shadow = (abs(sin(azimuth))).toFloat()
        val elevationTilt = 1f + 0.15f * sin(elevation).toFloat()
        val nearGain = (1f / (1f + distance * 0.1f)) * elevationTilt
        val farGain = nearGain * (1f - 0.55f * shadow)
        val leftGain = if (azimuth > 0) farGain else nearGain
        val rightGain = if (azimuth < 0) farGain else nearGain
        return HrtfGains(
            leftGain,
            rightGain,
            leftDelaySamples,
            rightDelaySamples,
            Math.toDegrees(azimuth).toFloat(),
            Math.toDegrees(elevation).toFloat(),
        )
    }

    /** Renders a mono clip to interleaved stereo through the HRTF. */
    public fun render(
        clip: AudioClip,
        source: Vec3,
        listener: ListenerPose,
    ): FloatArray {
        val gains = gainsFor(source, listener)
        val out = FloatArray(clip.samples.size * 2)
        val leftCoeff = shadowCoeff(gains.leftGain, gains.rightGain)
        val rightCoeff = shadowCoeff(gains.rightGain, gains.leftGain)
        for (i in clip.samples.indices) {
            val sample = clip.samples[i]
            leftDelay.write(sample)
            rightDelay.write(sample)
            val leftIn = leftDelay.read(gains.leftDelaySamples)
            val rightIn = rightDelay.read(gains.rightDelaySamples)
            leftState += leftCoeff * (leftIn - leftState)
            rightState += rightCoeff * (rightIn - rightState)
            out[i * 2] = leftState * gains.leftGain
            out[i * 2 + 1] = rightState * gains.rightGain
        }
        return out
    }

    private fun shadowCoeff(
        earGain: Float,
        otherGain: Float,
    ): Float {
        val ratio = if (otherGain > 1e-6f) (earGain / otherGain).coerceIn(0f, 1f) else 1f
        return 0.25f + 0.75f * ratio
    }

    public fun reset() {
        leftState = 0f
        rightState = 0f
        leftDelay.clear()
        rightDelay.clear()
    }
}

/** Ring delay line with linear-interpolated fractional reads. */
public class FractionalDelay(
    public val capacity: Int,
) {
    init {
        require(capacity >= 2) { "capacity must be >= 2" }
    }

    private val buffer: FloatArray = FloatArray(capacity)
    private var writeIndex: Int = 0

    public fun write(sample: Float) {
        buffer[writeIndex] = sample
        writeIndex = (writeIndex + 1) % capacity
    }

    public fun read(delaySamples: Float): Float {
        val delay = delaySamples.coerceIn(0f, (capacity - 2).toFloat())
        val whole = delay.toInt()
        val frac = delay - whole
        val a = buffer[(writeIndex - 1 - whole + capacity * 2) % capacity]
        val b = buffer[(writeIndex - 2 - whole + capacity * 2) % capacity]
        return a + (b - a) * frac
    }

    public fun clear() {
        buffer.fill(0f)
        writeIndex = 0
    }
}

// ------------------------------------------------- FFT convolution reverb

/** Iterative radix-2 FFT over split real/imaginary arrays. */
public object Fft2 {
    public fun nextPowerOfTwo(n: Int): Int {
        var p = 1
        while (p < n) p = p shl 1
        return p
    }

    public fun transform(
        real: DoubleArray,
        imag: DoubleArray,
        inverse: Boolean,
    ) {
        val n = real.size
        require(n == imag.size && n > 0 && (n and (n - 1)) == 0) { "FFT size must be a power of two" }
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                val tr = real[i]
                real[i] = real[j]
                real[j] = tr
                val ti = imag[i]
                imag[i] = imag[j]
                imag[j] = ti
            }
        }
        var length = 2
        while (length <= n) {
            val angle = (if (inverse) 2.0 else -2.0) * PI / length
            val wReal = cos(angle)
            val wImag = sin(angle)
            var i = 0
            while (i < n) {
                var curReal = 1.0
                var curImag = 0.0
                for (k in 0 until length / 2) {
                    val even = i + k
                    val odd = i + k + length / 2
                    val oddReal = real[odd] * curReal - imag[odd] * curImag
                    val oddImag = real[odd] * curImag + imag[odd] * curReal
                    real[odd] = real[even] - oddReal
                    imag[odd] = imag[even] - oddImag
                    real[even] += oddReal
                    imag[even] += oddImag
                    val nextReal = curReal * wReal - curImag * wImag
                    curImag = curReal * wImag + curImag * wReal
                    curReal = nextReal
                }
                i += length
            }
            length = length shl 1
        }
        if (inverse) {
            for (i in 0 until n) {
                real[i] /= n
                imag[i] /= n
            }
        }
    }

    /** Linear convolution via one FFT pair; exact to float precision. */
    public fun convolve(
        signal: FloatArray,
        impulse: FloatArray,
    ): FloatArray {
        if (signal.isEmpty() || impulse.isEmpty()) return FloatArray(0)
        val size = nextPowerOfTwo(signal.size + impulse.size - 1)
        val sReal = DoubleArray(size)
        val sImag = DoubleArray(size)
        val iReal = DoubleArray(size)
        val iImag = DoubleArray(size)
        for (i in signal.indices) sReal[i] = signal[i].toDouble()
        for (i in impulse.indices) iReal[i] = impulse[i].toDouble()
        transform(sReal, sImag, inverse = false)
        transform(iReal, iImag, inverse = false)
        for (i in 0 until size) {
            val r = sReal[i] * iReal[i] - sImag[i] * iImag[i]
            val im = sReal[i] * iImag[i] + sImag[i] * iReal[i]
            sReal[i] = r
            sImag[i] = im
        }
        transform(sReal, sImag, inverse = true)
        return FloatArray(signal.size + impulse.size - 1) { sReal[it].toFloat() }
    }
}

/**
 * Uniformly-partitioned overlap-add convolution reverb: the impulse
 * response is split into [partitionSize] blocks, each FFT'd once; input
 * blocks accumulate into a frequency-domain delay line. Latency is one
 * partition; [process] accepts arbitrary block sizes.
 */
public class PartitionedConvolver(
    impulseResponse: FloatArray,
    public val partitionSize: Int = 512,
    public var wetMix: Float = 0.35f,
    public var dryMix: Float = 1f,
) {
    init {
        require(impulseResponse.isNotEmpty()) { "impulse response must not be empty" }
        require(partitionSize >= 16 && (partitionSize and (partitionSize - 1)) == 0) {
            "partitionSize must be a power of two >= 16"
        }
    }

    private val fftSize: Int = partitionSize * 2
    private val partitions: Int = (impulseResponse.size + partitionSize - 1) / partitionSize
    private val irSpectraReal: Array<DoubleArray> = Array(partitions) { DoubleArray(fftSize) }
    private val irSpectraImag: Array<DoubleArray> = Array(partitions) { DoubleArray(fftSize) }
    private val inputHistoryReal: ArrayDeque<DoubleArray> = ArrayDeque()
    private val inputHistoryImag: ArrayDeque<DoubleArray> = ArrayDeque()
    private val inputBuffer: FloatArray = FloatArray(partitionSize)
    private var inputFill: Int = 0
    private val outputQueue: ArrayDeque<Float> = ArrayDeque()
    private var overlapTail: FloatArray = FloatArray(partitionSize)

    init {
        for (p in 0 until partitions) {
            val real = irSpectraReal[p]
            val start = p * partitionSize
            val count = min(partitionSize, impulseResponse.size - start)
            for (i in 0 until count) real[i] = impulseResponse[start + i].toDouble()
            Fft2.transform(real, irSpectraImag[p], inverse = false)
        }
    }

    public val latencySamples: Int get() = partitionSize

    public fun process(input: FloatArray): FloatArray {
        val out = FloatArray(input.size)
        var written = 0
        for (sample in input) {
            // Pop before feeding so wet latency is exactly one partition.
            out[written++] =
                if (outputQueue.isNotEmpty()) {
                    val wet = outputQueue.removeFirst()
                    sample * dryMix + wet * wetMix
                } else {
                    sample * dryMix
                }
            inputBuffer[inputFill++] = sample
            if (inputFill == partitionSize) {
                runPartition()
                inputFill = 0
            }
        }
        return out
    }

    private fun runPartition() {
        val real = DoubleArray(fftSize)
        val imag = DoubleArray(fftSize)
        for (i in 0 until partitionSize) real[i] = inputBuffer[i].toDouble()
        Fft2.transform(real, imag, inverse = false)
        inputHistoryReal.addFirst(real)
        inputHistoryImag.addFirst(imag)
        while (inputHistoryReal.size > partitions) {
            inputHistoryReal.removeLast()
            inputHistoryImag.removeLast()
        }
        val accReal = DoubleArray(fftSize)
        val accImag = DoubleArray(fftSize)
        for (p in inputHistoryReal.indices) {
            val inReal = inputHistoryReal[p]
            val inImag = inputHistoryImag[p]
            val irReal = irSpectraReal[p]
            val irImag = irSpectraImag[p]
            for (i in 0 until fftSize) {
                accReal[i] += inReal[i] * irReal[i] - inImag[i] * irImag[i]
                accImag[i] += inReal[i] * irImag[i] + inImag[i] * irReal[i]
            }
        }
        Fft2.transform(accReal, accImag, inverse = true)
        for (i in 0 until partitionSize) {
            outputQueue.addLast(accReal[i].toFloat() + overlapTail[i])
            overlapTail[i] = accReal[partitionSize + i].toFloat()
        }
    }

    public fun reset() {
        inputHistoryReal.clear()
        inputHistoryImag.clear()
        inputBuffer.fill(0f)
        inputFill = 0
        outputQueue.clear()
        overlapTail = FloatArray(partitionSize)
    }

    public companion object {
        /** Exponentially decaying noise IR, deterministic for [seed]. */
        public fun syntheticImpulse(
            seconds: Double,
            sampleRate: Int = 44100,
            decaySeconds: Double = 1.2,
            seed: Long = 42L,
        ): FloatArray {
            val count = max(1, (seconds * sampleRate).toInt())
            var state = seed or 1L

            fun nextNoise(): Float {
                state = state xor (state shl 13)
                state = state xor (state ushr 7)
                state = state xor (state shl 17)
                return ((state ushr 40).toFloat() / (1 shl 24).toFloat()) * 2f - 1f
            }
            return FloatArray(count) { i ->
                val t = i.toDouble() / sampleRate
                (nextNoise() * exp(-t / decaySeconds)).toFloat()
            }
        }
    }
}

// ------------------------------------------------------------ FM / granular

public data class FmOperator(
    public val ratio: Double = 1.0,
    public val level: Float = 1f,
    public val attackSeconds: Double = 0.005,
    public val decaySeconds: Double = 0.3,
    public val sustainLevel: Float = 0.4f,
    public val releaseSeconds: Double = 0.2,
    public val feedback: Float = 0f,
)

public enum class FmAlgorithm { STACK, PARALLEL, BRANCH, SINGLE }

/**
 * FM synthesis with up to 4 operators routed by [FmAlgorithm], per-operator
 * ADSR and self-feedback. Phase-continuous; renders offline blocks.
 */
public class FmSynth(
    public val sampleRate: Int = 44100,
    public val operators: List<FmOperator> = listOf(FmOperator(), FmOperator(ratio = 2.0, level = 0.6f)),
    public val algorithm: FmAlgorithm = FmAlgorithm.STACK,
) {
    init {
        require(operators.isNotEmpty() && operators.size <= 4) { "FM synth needs 1..4 operators" }
    }

    private class Voice(
        val note: Int,
        val velocity: Float,
        val phases: DoubleArray,
        val envelopes: List<AdsrEnvelope>,
        var previousOutput: Float = 0f,
        var releasing: Boolean = false,
    )

    private val voices: LinkedHashMap<Int, Voice> = LinkedHashMap()

    public val activeVoices: Int get() = voices.size

    public fun noteOn(
        midiNote: Int,
        velocity: Float = 0.8f,
    ) {
        require(midiNote in 0..127) { "midiNote out of range" }
        val envelopes =
            operators.map {
                AdsrEnvelope(it.attackSeconds, it.decaySeconds, it.sustainLevel, it.releaseSeconds, sampleRate)
                    .apply { noteOn() }
            }
        voices[midiNote] = Voice(midiNote, velocity.coerceIn(0f, 1f), DoubleArray(operators.size), envelopes)
    }

    public fun noteOff(midiNote: Int) {
        val voice = voices[midiNote] ?: return
        voice.releasing = true
        for (envelope in voice.envelopes) envelope.noteOff()
    }

    public fun allNotesOff() {
        for (note in voices.keys.toList()) noteOff(note)
    }

    public fun render(frames: Int): FloatArray {
        val out = FloatArray(frames)
        val finished = mutableListOf<Int>()
        for (voice in voices.values) {
            val baseFreq = MusicTheory.midiToFrequency(voice.note)
            for (frame in 0 until frames) {
                val opOutputs = FloatArray(operators.size)
                // Evaluate modulators first (highest index) for STACK/BRANCH.
                for (opIndex in operators.indices.reversed()) {
                    val op = operators[opIndex]
                    val envelope = voice.envelopes[opIndex].next()
                    var modulation = 0.0
                    when (algorithm) {
                        FmAlgorithm.STACK -> if (opIndex + 1 < operators.size) modulation = opOutputs[opIndex + 1].toDouble()
                        FmAlgorithm.BRANCH ->
                            if (opIndex >= 2 && operators.size > 2) {
                                modulation = opOutputs[min(opIndex + 1, operators.lastIndex)].toDouble()
                            }
                        FmAlgorithm.PARALLEL, FmAlgorithm.SINGLE -> modulation = 0.0
                    }
                    val feedbackPhase = if (op.feedback != 0f) voice.previousOutput * op.feedback else 0f
                    val phase = voice.phases[opIndex] + modulation + feedbackPhase
                    opOutputs[opIndex] = (sin(2.0 * PI * phase) * envelope * op.level).toFloat()
                    voice.phases[opIndex] += baseFreq * op.ratio / sampleRate
                    if (voice.phases[opIndex] >= 1.0) voice.phases[opIndex] %= 1.0
                }
                val carrier =
                    when (algorithm) {
                        FmAlgorithm.STACK, FmAlgorithm.SINGLE -> opOutputs[0]
                        FmAlgorithm.PARALLEL -> opOutputs.sum() / operators.size
                        FmAlgorithm.BRANCH -> (opOutputs[0] + if (operators.size > 1) opOutputs[1] else 0f) / 2f
                    }
                voice.previousOutput = carrier
                out[frame] += carrier * voice.velocity
            }
            if (voice.releasing && voice.envelopes.none { it.isActive }) finished.add(voice.note)
        }
        for (note in finished) voices.remove(note)
        for (i in out.indices) out[i] = out[i].coerceIn(-1f, 1f)
        return out
    }
}

/**
 * Granular synthesis over a source clip: Hann-windowed grains with
 * deterministic pseudo-random position/pitch jitter, density control and
 * freeze (fixed read position).
 */
public class GranularSynth(
    public val source: AudioClip,
    public val sampleRate: Int = 44100,
    seed: Long = 7L,
) {
    init {
        require(source.samples.isNotEmpty()) { "granular source must not be empty" }
    }

    public var grainSizeMs: Double = 60.0
    public var densityPerSecond: Double = 40.0
    public var position: Float = 0.5f
    public var positionJitter: Float = 0.05f
    public var pitch: Float = 1f
    public var pitchJitterSemitones: Float = 0f
    public var freeze: Boolean = false
    public var gain: Float = 0.8f

    private var rngState: Long = seed or 1L
    private var samplesUntilGrain: Double = 0.0

    private class Grain(
        val startSample: Double,
        val rate: Double,
        val lengthSamples: Int,
        var age: Int = 0,
    )

    private val grains: MutableList<Grain> = mutableListOf()

    public val activeGrains: Int get() = grains.size

    private fun nextRandom(): Double {
        rngState = rngState xor (rngState shl 13)
        rngState = rngState xor (rngState ushr 7)
        rngState = rngState xor (rngState shl 17)
        return (rngState ushr 40).toDouble() / (1L shl 24).toDouble()
    }

    public fun render(frames: Int): FloatArray {
        val out = FloatArray(frames)
        val grainLength = max(16, (grainSizeMs / 1000.0 * sampleRate).toInt())
        for (frame in 0 until frames) {
            samplesUntilGrain -= 1.0
            if (samplesUntilGrain <= 0.0) {
                spawnGrain(grainLength)
                samplesUntilGrain = sampleRate / max(densityPerSecond, 0.1)
            }
            var sum = 0f
            val iterator = grains.iterator()
            while (iterator.hasNext()) {
                val grain = iterator.next()
                val t = grain.age.toFloat() / grain.lengthSamples
                val window = (0.5f - 0.5f * cos(2.0 * PI * t)).toFloat()
                val readPos = grain.startSample + grain.age * grain.rate
                sum += sampleSource(readPos) * window
                grain.age++
                if (grain.age >= grain.lengthSamples) iterator.remove()
            }
            out[frame] = (sum * gain).coerceIn(-1f, 1f)
        }
        return out
    }

    private fun spawnGrain(grainLength: Int) {
        val centre = position.coerceIn(0f, 1f) * (source.samples.size - 1)
        val jitter = if (freeze) 0.0 else (nextRandom() * 2.0 - 1.0) * positionJitter * source.samples.size
        val start = (centre + jitter).coerceIn(0.0, (source.samples.size - 1).toDouble())
        val semitones = (nextRandom() * 2.0 - 1.0) * pitchJitterSemitones
        val rate = pitch * 2.0.pow(semitones / 12.0) * source.sampleRate.toDouble() / sampleRate
        grains.add(Grain(start, rate, grainLength))
    }

    private fun sampleSource(position: Double): Float {
        val size = source.samples.size
        val wrapped = ((position % size) + size) % size
        val index = wrapped.toInt()
        val frac = (wrapped - index).toFloat()
        val a = source.samples[index]
        val b = source.samples[(index + 1) % size]
        return a + (b - a) * frac
    }
}

// ---------------------------------------------------------- MIDI sequencer

public data class MidiNoteEvent(
    public val tick: Long,
    public val note: Int,
    public val velocity: Float,
    public val durationTicks: Long,
    public val channel: Int = 0,
) {
    init {
        require(tick >= 0 && note in 0..127 && durationTicks > 0) { "invalid MIDI note event" }
    }
}

public data class TempoChange(
    public val tick: Long,
    public val bpm: Double,
) {
    init {
        require(tick >= 0 && bpm > 0.0) { "invalid tempo change" }
    }
}

/**
 * MIDI sequencer with a tempo map: tick<->seconds conversion across tempo
 * changes, looping, quantisation, swing, transposition and rendering into
 * an [FmSynth] (or any note sink) sample-accurately by block.
 */
public class MidiSequencer(
    public val ticksPerQuarter: Int = 480,
    public val sampleRate: Int = 44100,
) {
    init {
        require(ticksPerQuarter > 0) { "ticksPerQuarter must be positive" }
    }

    private val notes: MutableList<MidiNoteEvent> = mutableListOf()
    private val tempos: MutableList<TempoChange> = mutableListOf(TempoChange(0, 120.0))

    public var loopStartTick: Long = 0L
    public var loopEndTick: Long = 0L
    public var swing: Float = 0f

    public fun addNote(note: MidiNoteEvent) {
        notes.add(note)
        notes.sortBy { it.tick }
    }

    public fun addNotes(newNotes: Iterable<MidiNoteEvent>) {
        for (note in newNotes) addNote(note)
    }

    public fun notes(): List<MidiNoteEvent> = notes.toList()

    public fun clearNotes() {
        notes.clear()
    }

    public fun setTempo(
        tick: Long,
        bpm: Double,
    ) {
        tempos.removeAll { it.tick == tick }
        tempos.add(TempoChange(tick, bpm))
        tempos.sortBy { it.tick }
    }

    public fun tempos(): List<TempoChange> = tempos.toList()

    public val lengthTicks: Long get() = notes.maxOfOrNull { it.tick + it.durationTicks } ?: 0L

    /** Seconds from tick 0 to [tick], integrating the tempo map. */
    public fun tickToSeconds(tick: Long): Double {
        var seconds = 0.0
        var previousTick = 0L
        var bpm = tempos.first().bpm
        for (change in tempos) {
            if (change.tick >= tick) break
            if (change.tick > previousTick) {
                seconds += (change.tick - previousTick).toDouble() / ticksPerQuarter * (60.0 / bpm)
                previousTick = change.tick
            }
            bpm = change.bpm
        }
        seconds += (tick - previousTick).toDouble() / ticksPerQuarter * (60.0 / bpm)
        return seconds
    }

    public fun secondsToTick(seconds: Double): Long {
        var remaining = seconds
        var previousTick = 0L
        var bpm = tempos.first().bpm
        for (change in tempos.drop(1)) {
            val segmentSeconds = (change.tick - previousTick).toDouble() / ticksPerQuarter * (60.0 / bpm)
            if (remaining < segmentSeconds) {
                return previousTick + (remaining / (60.0 / bpm) * ticksPerQuarter).toLong()
            }
            remaining -= segmentSeconds
            previousTick = change.tick
            bpm = change.bpm
        }
        return previousTick + (remaining / (60.0 / bpm) * ticksPerQuarter).toLong()
    }

    /** Snaps note starts to a grid; returns how many notes moved. */
    public fun quantize(gridTicks: Long): Int {
        require(gridTicks > 0) { "gridTicks must be positive" }
        var moved = 0
        val updated =
            notes.map { note ->
                val snapped = ((note.tick + gridTicks / 2) / gridTicks) * gridTicks
                if (snapped != note.tick) moved++
                note.copy(tick = snapped)
            }
        notes.clear()
        notes.addAll(updated.sortedBy { it.tick })
        return moved
    }

    public fun transpose(semitones: Int) {
        val updated = notes.map { it.copy(note = (it.note + semitones).coerceIn(0, 127)) }
        notes.clear()
        notes.addAll(updated)
    }

    private fun swungTick(note: MidiNoteEvent): Long {
        if (swing == 0f) return note.tick
        val eighth = ticksPerQuarter / 2L
        val isOffbeat = eighth > 0 && (note.tick / eighth) % 2L == 1L && note.tick % eighth == 0L
        return if (isOffbeat) note.tick + (eighth * swing.coerceIn(0f, 0.75f)).toLong() else note.tick
    }

    /**
     * Renders [seconds] of audio through [synth]. Note on/off are applied
     * at block boundaries of at most 256 samples (documented granularity).
     */
    public fun render(
        synth: FmSynth,
        seconds: Double,
    ): FloatArray {
        require(seconds > 0.0) { "seconds must be positive" }
        val totalFrames = (seconds * sampleRate).toInt()
        val out = FloatArray(totalFrames)

        data class Scheduled(
            val frame: Int,
            val note: Int,
            val velocity: Float,
            val on: Boolean,
        )
        val schedule = mutableListOf<Scheduled>()
        val loopLength = if (loopEndTick > loopStartTick) loopEndTick - loopStartTick else 0L
        var loopOffsetSeconds = 0.0
        var guard = 0
        while (guard++ < 64) {
            for (note in notes) {
                val startSeconds = tickToSeconds(swungTick(note)) + loopOffsetSeconds
                val endSeconds = tickToSeconds(swungTick(note) + note.durationTicks) + loopOffsetSeconds
                val startFrame = (startSeconds * sampleRate).toInt()
                val endFrame = (endSeconds * sampleRate).toInt()
                if (startFrame < totalFrames) {
                    schedule.add(Scheduled(startFrame, note.note, note.velocity, on = true))
                    if (endFrame < totalFrames) {
                        schedule.add(Scheduled(endFrame, note.note, 0f, on = false))
                    }
                }
            }
            if (loopLength <= 0L) break
            loopOffsetSeconds += tickToSeconds(loopEndTick) - tickToSeconds(loopStartTick)
            if (loopOffsetSeconds >= seconds) break
        }
        schedule.sortWith(compareBy({ it.frame }, { it.on }))
        var scheduleIndex = 0
        var frame = 0
        while (frame < totalFrames) {
            val block = min(256, totalFrames - frame)
            while (scheduleIndex < schedule.size && schedule[scheduleIndex].frame < frame + block) {
                val event = schedule[scheduleIndex++]
                if (event.on) synth.noteOn(event.note, event.velocity) else synth.noteOff(event.note)
            }
            val rendered = synth.render(block)
            rendered.copyInto(out, frame)
            frame += block
        }
        return out
    }
}

// ---------------------------------------------------------------- streaming

/**
 * Streaming audio source: a producer fills a ring buffer in chunks (disk,
 * network, decoder), the mixer pulls fixed blocks. Underruns produce
 * silence and are counted; a linear resampler adapts source rate.
 */
public class StreamingSource(
    public val sourceSampleRate: Int,
    public val outputSampleRate: Int = 44100,
    public val capacityFrames: Int = 16384,
) {
    init {
        require(sourceSampleRate > 0 && outputSampleRate > 0 && capacityFrames >= 64) {
            "invalid streaming parameters"
        }
    }

    private val ring: FloatArray = FloatArray(capacityFrames)
    private var readIndex: Int = 0
    private var writeIndex: Int = 0
    private var available: Int = 0
    private var resamplePhase: Double = 0.0
    private var lastSample: Float = 0f
    private var primed: Boolean = false

    public var underrunFrames: Long = 0L
        private set
    public var overrunFrames: Long = 0L
        private set
    public var endOfStream: Boolean = false
        private set

    public val bufferedFrames: Int get() = available
    public val bufferedSeconds: Double get() = available.toDouble() / sourceSampleRate
    public val isDrained: Boolean get() = endOfStream && available == 0

    /** Pushes decoded mono samples; returns how many were accepted. */
    public fun push(samples: FloatArray): Int {
        var accepted = 0
        for (sample in samples) {
            if (available >= capacityFrames) {
                overrunFrames += samples.size - accepted
                break
            }
            ring[writeIndex] = sample
            writeIndex = (writeIndex + 1) % capacityFrames
            available++
            accepted++
        }
        return accepted
    }

    public fun markEndOfStream() {
        endOfStream = true
    }

    /** Pulls [frames] output samples, resampling if rates differ. */
    public fun pull(frames: Int): FloatArray {
        require(frames >= 0) { "frames must be >= 0" }
        val out = FloatArray(frames)
        if (!primed && available > 0) {
            lastSample = popSample()
            primed = true
        }
        val step = sourceSampleRate.toDouble() / outputSampleRate
        for (i in 0 until frames) {
            resamplePhase += step
            while (resamplePhase >= 1.0) {
                resamplePhase -= 1.0
                lastSample = popSample()
            }
            val next = peekSample()
            out[i] = lastSample + (next - lastSample) * resamplePhase.toFloat()
        }
        return out
    }

    private fun popSample(): Float {
        if (available == 0) {
            underrunFrames++
            return 0f
        }
        val sample = ring[readIndex]
        readIndex = (readIndex + 1) % capacityFrames
        available--
        return sample
    }

    private fun peekSample(): Float = if (available == 0) lastSample else ring[readIndex]

    public fun reset() {
        readIndex = 0
        writeIndex = 0
        available = 0
        resamplePhase = 0.0
        lastSample = 0f
        primed = false
        underrunFrames = 0L
        overrunFrames = 0L
        endOfStream = false
    }
}

/** Chunked decoder facade: pulls from a provider until [StreamingSource] is fed. */
public class StreamPump(
    public val source: StreamingSource,
    private val provider: (Int) -> FloatArray?,
    public val chunkFrames: Int = 4096,
    public val lowWaterFrames: Int = 8192,
) {
    public var chunksPumped: Int = 0
        private set

    /** Pumps while below low-water; returns samples accepted this call. */
    public fun pump(): Int {
        var total = 0
        while (source.bufferedFrames < lowWaterFrames && !source.endOfStream) {
            val chunk = provider(chunkFrames)
            if (chunk == null || chunk.isEmpty()) {
                source.markEndOfStream()
                break
            }
            val accepted = source.push(chunk)
            total += accepted
            chunksPumped++
            if (accepted < chunk.size) break
        }
        return total
    }
}
