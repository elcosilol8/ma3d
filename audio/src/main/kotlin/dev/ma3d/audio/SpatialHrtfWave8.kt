package dev.ma3d.audio

import dev.ma3d.math.Fixed32
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

// Wave 8 depth: spatial audio rendering — a parametric HRTF model (ITD via
// fractional delay, ILD via head-shadow shelving, pinna notch for
// elevation), occlusion/obstruction low-pass, doppler, distance models,
// reverb-zone blending and a deterministic offline voice mixer. Rendering
// is float (it never feeds simulation), but voice allocation and parameter
// smoothing are tick-driven so mixes are reproducible in tests.

/** DetBiquad filter (RBJ cookbook) with per-channel state. */
public class DetBiquad(
    public val sampleRate: Int,
) {
    private var b0 = 1.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0
    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0

    init {
        require(sampleRate > 0) { "sampleRate must be > 0" }
    }

    public fun setLowPass(
        frequencyHz: Double,
        q: Double = 0.7071,
    ) {
        val w = 2.0 * Math.PI * frequencyHz.coerceIn(10.0, sampleRate / 2.0 - 10.0) / sampleRate
        val alpha = sin(w) / (2.0 * q)
        val cosW = cos(w)
        val a0 = 1.0 + alpha
        b0 = ((1.0 - cosW) / 2.0) / a0
        b1 = (1.0 - cosW) / a0
        b2 = b0
        a1 = (-2.0 * cosW) / a0
        a2 = (1.0 - alpha) / a0
    }

    public fun setHighPass(
        frequencyHz: Double,
        q: Double = 0.7071,
    ) {
        val w = 2.0 * Math.PI * frequencyHz.coerceIn(10.0, sampleRate / 2.0 - 10.0) / sampleRate
        val alpha = sin(w) / (2.0 * q)
        val cosW = cos(w)
        val a0 = 1.0 + alpha
        b0 = ((1.0 + cosW) / 2.0) / a0
        b1 = (-(1.0 + cosW)) / a0
        b2 = b0
        a1 = (-2.0 * cosW) / a0
        a2 = (1.0 - alpha) / a0
    }

    public fun setHighShelf(
        frequencyHz: Double,
        gainDb: Double,
    ) {
        val amplitude = 10.0.pow(gainDb / 40.0)
        val w = 2.0 * Math.PI * frequencyHz.coerceIn(10.0, sampleRate / 2.0 - 10.0) / sampleRate
        val cosW = cos(w)
        val alpha = sin(w) / 2.0 * sqrt(2.0)
        val sqrtA = sqrt(amplitude)
        val a0 = (amplitude + 1.0) - (amplitude - 1.0) * cosW + 2.0 * sqrtA * alpha
        b0 = amplitude * ((amplitude + 1.0) + (amplitude - 1.0) * cosW + 2.0 * sqrtA * alpha) / a0
        b1 = -2.0 * amplitude * ((amplitude - 1.0) + (amplitude + 1.0) * cosW) / a0
        b2 = amplitude * ((amplitude + 1.0) + (amplitude - 1.0) * cosW - 2.0 * sqrtA * alpha) / a0
        a1 = 2.0 * ((amplitude - 1.0) - (amplitude + 1.0) * cosW) / a0
        a2 = ((amplitude + 1.0) - (amplitude - 1.0) * cosW - 2.0 * sqrtA * alpha) / a0
    }

    /** Peaking/notch: negative gain carves the pinna notch. */
    public fun setPeaking(
        frequencyHz: Double,
        q: Double,
        gainDb: Double,
    ) {
        val amplitude = 10.0.pow(gainDb / 40.0)
        val w = 2.0 * Math.PI * frequencyHz.coerceIn(10.0, sampleRate / 2.0 - 10.0) / sampleRate
        val alpha = sin(w) / (2.0 * q)
        val cosW = cos(w)
        val a0 = 1.0 + alpha / amplitude
        b0 = (1.0 + alpha * amplitude) / a0
        b1 = (-2.0 * cosW) / a0
        b2 = (1.0 - alpha * amplitude) / a0
        a1 = (-2.0 * cosW) / a0
        a2 = (1.0 - alpha / amplitude) / a0
    }

    public fun setIdentity() {
        b0 = 1.0
        b1 = 0.0
        b2 = 0.0
        a1 = 0.0
        a2 = 0.0
    }

    public fun process(sample: Float): Float {
        val input = sample.toDouble()
        val output = b0 * input + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2 = x1
        x1 = input
        y2 = y1
        y1 = output
        return output.toFloat()
    }

    public fun processBlock(samples: FloatArray) {
        for (index in samples.indices) samples[index] = process(samples[index])
    }

    public fun reset() {
        x1 = 0.0
        x2 = 0.0
        y1 = 0.0
        y2 = 0.0
    }

    /** Magnitude response at [frequencyHz] (tests, editor graphs). */
    public fun magnitudeAt(frequencyHz: Double): Double {
        val w = 2.0 * Math.PI * frequencyHz / sampleRate
        val cosW = cos(w)
        val cos2W = cos(2.0 * w)
        val numerator =
            b0 * b0 + b1 * b1 + b2 * b2 +
                2.0 * (b0 * b1 + b1 * b2) * cosW + 2.0 * b0 * b2 * cos2W
        val denominator =
            1.0 + a1 * a1 + a2 * a2 +
                2.0 * (a1 + a1 * a2) * cosW + 2.0 * a2 * cos2W
        return sqrt(max(0.0, numerator) / max(1e-12, denominator))
    }
}

/** Fractional delay line (linear interpolation) for ITD. */
public class DetFractionalDelay(
    public val maxDelaySamples: Int,
) {
    private val buffer = FloatArray(maxDelaySamples + 2)
    private var writeIndex = 0

    public var delaySamples: Double = 0.0
        set(value) {
            field = value.coerceIn(0.0, maxDelaySamples.toDouble())
        }

    init {
        require(maxDelaySamples > 0) { "maxDelaySamples must be > 0" }
    }

    public fun process(sample: Float): Float {
        buffer[writeIndex] = sample
        val readPosition = writeIndex - delaySamples
        val floorIndex = kotlin.math.floor(readPosition).toInt()
        val fraction = (readPosition - floorIndex).toFloat()
        val a = buffer[wrap(floorIndex)]
        val b = buffer[wrap(floorIndex + 1)]
        writeIndex = wrap(writeIndex + 1)
        return a + (b - a) * fraction
    }

    public fun processBlock(samples: FloatArray) {
        for (index in samples.indices) samples[index] = process(samples[index])
    }

    public fun reset() {
        buffer.fill(0f)
        writeIndex = 0
    }

    private fun wrap(index: Int): Int {
        val size = buffer.size
        val result = index % size
        return if (result < 0) result + size else result
    }
}

public enum class DistanceModel { LINEAR, INVERSE, INVERSE_SQUARE, EXPONENTIAL }

public object DistanceAttenuation {
    public fun gain(
        model: DistanceModel,
        distance: Float,
        referenceDistance: Float,
        maxDistance: Float,
        rolloff: Float = 1f,
    ): Float {
        require(referenceDistance > 0f) { "referenceDistance must be > 0" }
        require(maxDistance > referenceDistance) { "maxDistance must exceed reference" }
        val clamped = distance.coerceIn(0f, maxDistance)
        if (clamped <= referenceDistance) return 1f
        return when (model) {
            DistanceModel.LINEAR ->
                (
                    1f - rolloff * (clamped - referenceDistance) /
                        (maxDistance - referenceDistance)
                ).coerceIn(0f, 1f)
            DistanceModel.INVERSE ->
                referenceDistance / (referenceDistance + rolloff * (clamped - referenceDistance))
            DistanceModel.INVERSE_SQUARE -> {
                val ratio = referenceDistance / clamped
                ratio * ratio
            }
            DistanceModel.EXPONENTIAL ->
                (clamped / referenceDistance).toDouble().pow(-rolloff.toDouble()).toFloat()
        }.coerceIn(0f, 1f)
    }

    /** Air absorption: highs die with distance (one-pole coefficient). */
    public fun airAbsorptionCutoffHz(distanceMeters: Float): Double =
        (20000.0 * exp(-distanceMeters.toDouble() / 120.0)).coerceIn(400.0, 20000.0)
}

/**
 * Parametric HRTF: Woodworth ITD for a spherical head, ILD as a
 * frequency-dependent shelf on the shadowed ear, and a pinna notch whose
 * frequency rises with elevation. Cheap enough per-voice, no dataset.
 */
public class HrtfModel(
    public val sampleRate: Int = 48000,
    public val headRadiusMeters: Double = 0.0875,
    public val speedOfSound: Double = 343.0,
) {
    private val leftDelay = DetFractionalDelay(MAX_ITD_SAMPLES)
    private val rightDelay = DetFractionalDelay(MAX_ITD_SAMPLES)
    private val leftShelf = DetBiquad(sampleRate)
    private val rightShelf = DetBiquad(sampleRate)
    private val leftNotch = DetBiquad(sampleRate)
    private val rightNotch = DetBiquad(sampleRate)

    public var azimuthRadians: Double = 0.0
        private set
    public var elevationRadians: Double = 0.0
        private set

    /** Interaural time difference in seconds; positive = source on right. */
    public fun itdSeconds(azimuth: Double): Double {
        val wrapped = wrapAngle(azimuth)
        val magnitude = abs(wrapped)
        val path =
            if (magnitude <= Math.PI / 2.0) {
                magnitude + sin(magnitude)
            } else {
                (Math.PI - magnitude) + sin(Math.PI - magnitude)
            }
        val sign = if (wrapped >= 0.0) 1.0 else -1.0
        return sign * headRadiusMeters / speedOfSound * path
    }

    /** Head-shadow gain (dB) for the far ear at a given azimuth. */
    public fun ildDb(azimuth: Double): Double {
        val side = abs(sin(wrapAngle(azimuth)))
        return -18.0 * side.pow(1.5)
    }

    /** Pinna notch centre: ~6 kHz below, ~10 kHz above the listener. */
    public fun pinnaNotchHz(elevation: Double): Double {
        val normalized = (elevation.coerceIn(-Math.PI / 2, Math.PI / 2) + Math.PI / 2) / Math.PI
        return 6000.0 + normalized * 4000.0
    }

    /**
     * Sets direction from listener-space position (x right, y up, z back:
     * forward is -z, matching the engine convention).
     */
    public fun setDirection(listenerSpacePosition: Vec3) {
        val length = listenerSpacePosition.length()
        if (length < 0.0001f) {
            setAzimuthElevation(0.0, 0.0)
            return
        }
        val direction = listenerSpacePosition / length
        val azimuth = kotlin.math.atan2(direction.x.toDouble(), -direction.z.toDouble())
        val elevation = kotlin.math.asin(direction.y.toDouble().coerceIn(-1.0, 1.0))
        setAzimuthElevation(azimuth, elevation)
    }

    public fun setAzimuthElevation(
        azimuth: Double,
        elevation: Double,
    ) {
        azimuthRadians = wrapAngle(azimuth)
        elevationRadians = elevation.coerceIn(-Math.PI / 2, Math.PI / 2)
        val itd = itdSeconds(azimuthRadians)
        val delaySamples = abs(itd) * sampleRate
        // Delay the far ear; the near ear stays at zero.
        if (itd > 0) {
            leftDelay.delaySamples = delaySamples
            rightDelay.delaySamples = 0.0
        } else {
            rightDelay.delaySamples = delaySamples
            leftDelay.delaySamples = 0.0
        }
        val shadow = ildDb(azimuthRadians)
        if (azimuthRadians > 0) {
            leftShelf.setHighShelf(1500.0, shadow)
            rightShelf.setIdentity()
        } else {
            rightShelf.setHighShelf(1500.0, shadow)
            leftShelf.setIdentity()
        }
        val notch = pinnaNotchHz(elevationRadians)
        val notchDepth = -6.0 * (0.5 + 0.5 * cos(elevationRadians))
        leftNotch.setPeaking(notch, 4.0, notchDepth)
        rightNotch.setPeaking(notch, 4.0, notchDepth)
    }

    /** Renders mono [input] into interleaved stereo [output]. */
    public fun process(
        input: FloatArray,
        output: FloatArray,
        gain: Float = 1f,
    ) {
        require(output.size >= input.size * 2) { "output must hold interleaved stereo" }
        for (index in input.indices) {
            val sample = input[index] * gain
            var left = leftDelay.process(sample)
            var right = rightDelay.process(sample)
            left = leftShelf.process(left)
            right = rightShelf.process(right)
            left = leftNotch.process(left)
            right = rightNotch.process(right)
            output[index * 2] = left
            output[index * 2 + 1] = right
        }
    }

    public fun reset() {
        leftDelay.reset()
        rightDelay.reset()
        leftShelf.reset()
        rightShelf.reset()
        leftNotch.reset()
        rightNotch.reset()
    }

    private fun wrapAngle(angle: Double): Double {
        var wrapped = angle % (2.0 * Math.PI)
        if (wrapped > Math.PI) wrapped -= 2.0 * Math.PI
        if (wrapped < -Math.PI) wrapped += 2.0 * Math.PI
        return wrapped
    }

    public companion object {
        public const val MAX_ITD_SAMPLES: Int = 64
    }
}

/**
 * Occlusion (blocked line of sight) and obstruction (partial cover) as a
 * smoothed low-pass + gain pair. Smoothing is per-block with a fixed
 * coefficient so parameter ramps do not zipper.
 */
public class OcclusionFilter(
    public val sampleRate: Int = 48000,
) {
    private val left = DetBiquad(sampleRate)
    private val right = DetBiquad(sampleRate)

    public var occlusion: Float = 0f
        private set
    public var targetOcclusion: Float = 0f
    public var smoothing: Float = 0.05f

    public val gain: Float get() = 1f - occlusion * 0.7f
    public val cutoffHz: Double get() = 18000.0 * exp(-occlusion.toDouble() * 3.5)

    /** Advances smoothing one block and retunes the filters. */
    public fun updateBlock() {
        occlusion += (targetOcclusion.coerceIn(0f, 1f) - occlusion) * smoothing
        if (abs(targetOcclusion - occlusion) < 0.001f) occlusion = targetOcclusion
        left.setLowPass(cutoffHz)
        right.setLowPass(cutoffHz)
    }

    public fun processStereo(interleaved: FloatArray) {
        updateBlock()
        var index = 0
        while (index + 1 < interleaved.size) {
            interleaved[index] = left.process(interleaved[index]) * gain
            interleaved[index + 1] = right.process(interleaved[index + 1]) * gain
            index += 2
        }
    }

    public fun reset() {
        left.reset()
        right.reset()
        occlusion = 0f
        targetOcclusion = 0f
    }
}

/** Doppler pitch factor from radial velocity, clamped to sane bounds. */
public object Doppler {
    public fun pitchFactor(
        sourceVelocity: Vec3,
        listenerVelocity: Vec3,
        sourcePosition: Vec3,
        listenerPosition: Vec3,
        speedOfSound: Float = 343f,
        maxFactor: Float = 2f,
    ): Float {
        val toListener = listenerPosition - sourcePosition
        val distance = toListener.length()
        if (distance < 0.0001f) return 1f
        val direction = toListener / distance
        val sourceRadial = sourceVelocity.dot(direction)
        val listenerRadial = listenerVelocity.dot(direction)
        val denominator = speedOfSound - sourceRadial
        if (abs(denominator) < 1f) return maxFactor
        val factor = (speedOfSound - listenerRadial) / denominator
        return factor.coerceIn(1f / maxFactor, maxFactor)
    }
}

/** Schroeder reverb: parallel combs into series allpasses, stereo. */
public class DetSchroederReverb(
    public val sampleRate: Int = 48000,
) {
    private class Comb(
        size: Int,
        private val feedback: Float,
        private val damp: Float,
    ) {
        private val buffer = FloatArray(size)
        private var index = 0
        private var lowPassState = 0f

        fun process(input: Float): Float {
            val output = buffer[index]
            lowPassState = output * (1f - damp) + lowPassState * damp
            buffer[index] = input + lowPassState * feedback
            index = (index + 1) % buffer.size
            return output
        }

        fun reset() {
            buffer.fill(0f)
            lowPassState = 0f
        }
    }

    private class AllPass(
        size: Int,
        private val feedback: Float = 0.5f,
    ) {
        private val buffer = FloatArray(size)
        private var index = 0

        fun process(input: Float): Float {
            val buffered = buffer[index]
            val output = buffered - input
            buffer[index] = input + buffered * feedback
            index = (index + 1) % buffer.size
            return output
        }

        fun reset() {
            buffer.fill(0f)
        }
    }

    public var roomSize: Float = 0.7f
        set(value) {
            field = value.coerceIn(0f, 1f)
            rebuild()
        }
    public var damping: Float = 0.4f
        set(value) {
            field = value.coerceIn(0f, 1f)
            rebuild()
        }
    public var wetGain: Float = 0.33f

    private var combsLeft: List<Comb> = emptyList()
    private var combsRight: List<Comb> = emptyList()
    private var allPassLeft: List<AllPass> = emptyList()
    private var allPassRight: List<AllPass> = emptyList()

    init {
        rebuild()
    }

    private fun scaled(base: Int): Int = max(1, (base * sampleRate / 44100.0 * (0.5 + roomSize)).toInt())

    private fun rebuild() {
        val feedback = 0.7f + roomSize * 0.28f
        val damp = damping * 0.6f
        combsLeft = COMB_TUNINGS.map { Comb(scaled(it), feedback, damp) }
        combsRight = COMB_TUNINGS.map { Comb(scaled(it + STEREO_SPREAD), feedback, damp) }
        allPassLeft = ALLPASS_TUNINGS.map { AllPass(scaled(it)) }
        allPassRight = ALLPASS_TUNINGS.map { AllPass(scaled(it + STEREO_SPREAD)) }
    }

    /** Adds wet signal into interleaved stereo [output] from mono [input]. */
    public fun process(
        input: FloatArray,
        output: FloatArray,
    ) {
        require(output.size >= input.size * 2) { "output must hold interleaved stereo" }
        for (index in input.indices) {
            val sample = input[index]
            var left = 0f
            var right = 0f
            for (comb in combsLeft) left += comb.process(sample)
            for (comb in combsRight) right += comb.process(sample)
            left /= combsLeft.size
            right /= combsRight.size
            for (allPass in allPassLeft) left = allPass.process(left)
            for (allPass in allPassRight) right = allPass.process(right)
            output[index * 2] += left * wetGain
            output[index * 2 + 1] += right * wetGain
        }
    }

    public fun reset() {
        combsLeft.forEach { it.reset() }
        combsRight.forEach { it.reset() }
        allPassLeft.forEach { it.reset() }
        allPassRight.forEach { it.reset() }
    }

    /** Estimated RT60 from room size (editor display / zone authoring). */
    public fun estimatedRt60Seconds(): Double = 0.3 + roomSize * 3.5

    private companion object {
        val COMB_TUNINGS: List<Int> = listOf(1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617)
        val ALLPASS_TUNINGS: List<Int> = listOf(556, 441, 341, 225)
        const val STEREO_SPREAD: Int = 23
    }
}

/** Reverb zone: blend weight by listener distance to the zone volume. */
public data class ReverbZone(
    public val center: Vec3,
    public val radius: Float,
    public val fadeDistance: Float,
    public val roomSize: Float,
    public val wetGain: Float,
    public val priority: Int = 0,
) {
    init {
        require(radius > 0f && fadeDistance > 0f) { "zone radius/fade must be > 0" }
    }

    public fun weightAt(listenerPosition: Vec3): Float {
        val distance = listenerPosition.distanceTo(center)
        if (distance <= radius) return 1f
        if (distance >= radius + fadeDistance) return 0f
        return 1f - (distance - radius) / fadeDistance
    }
}

public object ReverbZoneBlender {
    /** Highest-priority zone with weight wins; parameters lerp by weight. */
    public fun blend(
        zones: List<ReverbZone>,
        listenerPosition: Vec3,
        outdoorRoomSize: Float = 0.1f,
        outdoorWet: Float = 0.05f,
    ): Pair<Float, Float> {
        val active =
            zones
                .map { it to it.weightAt(listenerPosition) }
                .filter { it.second > 0f }
                .maxWithOrNull(compareBy({ it.first.priority }, { it.second }))
                ?: return outdoorRoomSize to outdoorWet
        val (zone, weight) = active
        val room = outdoorRoomSize + (zone.roomSize - outdoorRoomSize) * weight
        val wet = outdoorWet + (zone.wetGain - outdoorWet) * weight
        return room to wet
    }
}

/**
 * Voice manager: fixed pool, priority + distance stealing, per-voice HRTF
 * + occlusion. Allocation order is deterministic (lowest free slot, steal
 * lowest priority then oldest), so offline renders and tests are stable.
 */
public class SpatialVoicePool(
    public val maxVoices: Int = 32,
    public val sampleRate: Int = 48000,
) {
    public class Voice internal constructor(
        public val slot: Int,
        sampleRate: Int,
    ) {
        public var active: Boolean = false
            internal set
        public var priority: Int = 0
            internal set
        public var startedAtTick: Long = 0L
            internal set
        public var gain: Float = 1f
        public var position: Vec3 = Vec3.ZERO
        public val hrtf: HrtfModel = HrtfModel(sampleRate)
        public val occlusion: OcclusionFilter = OcclusionFilter(sampleRate)
    }

    private val voices = List(maxVoices) { Voice(it, sampleRate) }

    public val activeCount: Int get() = voices.count { it.active }

    init {
        require(maxVoices > 0) { "maxVoices must be > 0" }
    }

    /**
     * Acquires a voice or steals the lowest-priority (then oldest) one if
     * [priority] is at least as high. Returns null when the pool is full of
     * strictly higher-priority voices.
     */
    public fun acquire(
        priority: Int,
        tick: Long,
    ): Voice? {
        val free = voices.firstOrNull { !it.active }
        if (free != null) return activate(free, priority, tick)
        val victim =
            voices.minWithOrNull(
                compareBy<Voice>({ it.priority }, { it.startedAtTick }, { it.slot }),
            ) ?: return null
        if (priority < victim.priority) return null
        victim.hrtf.reset()
        victim.occlusion.reset()
        return activate(victim, priority, tick)
    }

    private fun activate(
        voice: Voice,
        priority: Int,
        tick: Long,
    ): Voice {
        voice.active = true
        voice.priority = priority
        voice.startedAtTick = tick
        voice.gain = 1f
        return voice
    }

    public fun release(voice: Voice) {
        voice.active = false
        voice.hrtf.reset()
        voice.occlusion.reset()
    }

    public fun releaseAll() {
        voices.forEach { if (it.active) release(it) }
    }

    public fun activeVoices(): List<Voice> = voices.filter { it.active }

    /**
     * Renders one block: each active voice consumes its mono input from
     * [inputs] by slot, spatialised relative to [listenerPosition] with
     * distance attenuation and occlusion, summed into [output] with soft
     * clipping. Missing inputs render silence.
     */
    public fun renderBlock(
        inputs: Map<Int, FloatArray>,
        output: FloatArray,
        listenerPosition: Vec3,
        referenceDistance: Float = 1f,
        maxDistance: Float = 100f,
    ) {
        output.fill(0f)
        val scratch = FloatArray(output.size)
        for (voice in voices) {
            if (!voice.active) continue
            val input = inputs[voice.slot] ?: continue
            val relative = voice.position - listenerPosition
            val distance = relative.length()
            val attenuation =
                DistanceAttenuation.gain(
                    DistanceModel.INVERSE,
                    distance,
                    referenceDistance,
                    maxDistance,
                )
            voice.hrtf.setDirection(relative)
            scratch.fill(0f)
            voice.hrtf.process(input, scratch, voice.gain * attenuation)
            voice.occlusion.processStereo(scratch)
            for (index in output.indices) output[index] += scratch[index]
        }
        for (index in output.indices) {
            output[index] = tanh(output[index].toDouble()).toFloat()
        }
    }
}

/** Loudness helpers: peak/RMS measurement and gain staging in dB. */
public object Loudness {
    public fun peakDb(samples: FloatArray): Double {
        var peak = 0f
        for (sample in samples) peak = max(peak, abs(sample))
        return if (peak <= 0f) Double.NEGATIVE_INFINITY else 20.0 * kotlin.math.log10(peak.toDouble())
    }

    public fun rmsDb(samples: FloatArray): Double {
        if (samples.isEmpty()) return Double.NEGATIVE_INFINITY
        var sum = 0.0
        for (sample in samples) sum += sample.toDouble() * sample.toDouble()
        val rms = sqrt(sum / samples.size)
        return if (rms <= 0.0) Double.NEGATIVE_INFINITY else 20.0 * kotlin.math.log10(rms)
    }

    public fun dbToGain(db: Double): Float = 10.0.pow(db / 20.0).toFloat()

    public fun gainToDb(gain: Float): Double = if (gain <= 0f) Double.NEGATIVE_INFINITY else 20.0 * kotlin.math.log10(gain.toDouble())

    /** Normalizes a copy of [samples] to [targetPeakDb]. */
    public fun normalized(
        samples: FloatArray,
        targetPeakDb: Double = -1.0,
    ): FloatArray {
        val peak = peakDb(samples)
        if (peak == Double.NEGATIVE_INFINITY) return samples.copyOf()
        val gain = dbToGain(targetPeakDb - peak)
        return FloatArray(samples.size) { samples[it] * gain }
    }

    /** Deterministic test tone generator (sine sweep / noise-free). */
    public fun sineTone(
        frequencyHz: Double,
        sampleRate: Int,
        frames: Int,
        amplitude: Float = 0.5f,
    ): FloatArray =
        FloatArray(frames) { index ->
            (sin(2.0 * Math.PI * frequencyHz * index / sampleRate) * amplitude).toFloat()
        }

    public fun fixedGainToFloat(gain: Fixed32): Float = gain.toFloat()
}
