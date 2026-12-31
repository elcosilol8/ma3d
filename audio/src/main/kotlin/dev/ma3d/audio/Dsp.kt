package dev.ma3d.audio

import dev.ma3d.math.Vec3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/** Waveforms for [Oscillator]. PolyBLEP anti-aliasing for saw/square. */
public enum class Waveform { SINE, SAW, SQUARE, TRIANGLE, NOISE, PULSE }

/**
 * Phase-accumulator oscillator. Saw/square/pulse use PolyBLEP correction so
 * harmonics above Nyquist do not alias audibly at audio rates.
 */
public class Oscillator(
    public var waveform: Waveform = Waveform.SINE,
    public var frequencyHz: Double = 440.0,
    public val sampleRate: Int = 44100,
    public var pulseWidth: Double = 0.5,
    seed: Long = 1L,
) {
    private var phase: Double = 0.0
    private var noiseState: Long = seed

    public fun reset(phase: Double = 0.0) {
        this.phase = phase - kotlin.math.floor(phase)
    }

    private fun polyBlep(
        t: Double,
        dt: Double,
    ): Double =
        when {
            t < dt -> {
                val x = t / dt
                x + x - x * x - 1.0
            }
            t > 1.0 - dt -> {
                val x = (t - 1.0) / dt
                x * x + x + x + 1.0
            }
            else -> 0.0
        }

    public fun next(): Float {
        val dt = frequencyHz / sampleRate
        val t = phase
        val value =
            when (waveform) {
                Waveform.SINE -> sin(2.0 * PI * t)
                Waveform.SAW -> 2.0 * t - 1.0 - polyBlep(t, dt)
                Waveform.SQUARE -> {
                    var v = if (t < 0.5) 1.0 else -1.0
                    v += polyBlep(t, dt)
                    v -= polyBlep((t + 0.5) % 1.0, dt)
                    v
                }
                Waveform.PULSE -> {
                    var v = if (t < pulseWidth) 1.0 else -1.0
                    v += polyBlep(t, dt)
                    v -= polyBlep((t - pulseWidth + 1.0) % 1.0, dt)
                    v
                }
                Waveform.TRIANGLE -> 2.0 * abs(2.0 * t - 1.0) - 1.0
                Waveform.NOISE -> {
                    noiseState = noiseState * 6364136223846793005L + 1442695040888963407L
                    ((noiseState ushr 40) and 0xFFFFFF).toDouble() / 0x800000 - 1.0
                }
            }
        phase += dt
        if (phase >= 1.0) phase -= kotlin.math.floor(phase)
        return value.toFloat()
    }

    public fun render(
        frames: Int,
        amplitude: Float = 1f,
    ): FloatArray = FloatArray(frames) { next() * amplitude }
}

/** ADSR envelope with exponential-ish segments; sample-accurate state machine. */
public class AdsrEnvelope(
    public val attackSeconds: Double,
    public val decaySeconds: Double,
    public val sustainLevel: Float,
    public val releaseSeconds: Double,
    public val sampleRate: Int = 44100,
) {
    public enum class Stage { IDLE, ATTACK, DECAY, SUSTAIN, RELEASE }

    init {
        require(attackSeconds >= 0 && decaySeconds >= 0 && releaseSeconds >= 0) { "times must be >= 0" }
        require(sustainLevel in 0f..1f) { "sustain must be in [0,1]" }
    }

    public var stage: Stage = Stage.IDLE
        private set
    public var level: Float = 0f
        private set
    private var releaseStartLevel: Float = 0f

    public val isActive: Boolean get() = stage != Stage.IDLE

    public fun noteOn() {
        stage = Stage.ATTACK
    }

    public fun noteOff() {
        if (stage != Stage.IDLE) {
            releaseStartLevel = level
            stage = Stage.RELEASE
        }
    }

    public fun next(): Float {
        when (stage) {
            Stage.IDLE -> level = 0f
            Stage.ATTACK -> {
                val step = if (attackSeconds == 0.0) 1f else (1.0 / (attackSeconds * sampleRate)).toFloat()
                level += step
                if (level >= 1f) {
                    level = 1f
                    stage = Stage.DECAY
                }
            }
            Stage.DECAY -> {
                val step =
                    if (decaySeconds == 0.0) {
                        1f
                    } else {
                        ((1f - sustainLevel) / (decaySeconds * sampleRate)).toFloat()
                    }
                level -= step
                if (level <= sustainLevel) {
                    level = sustainLevel
                    stage = Stage.SUSTAIN
                }
            }
            Stage.SUSTAIN -> level = sustainLevel
            Stage.RELEASE -> {
                val step =
                    if (releaseSeconds == 0.0) {
                        1f
                    } else {
                        (releaseStartLevel / (releaseSeconds * sampleRate)).toFloat()
                    }
                level -= step
                if (level <= 0f) {
                    level = 0f
                    stage = Stage.IDLE
                }
            }
        }
        return level
    }

    public fun render(frames: Int): FloatArray = FloatArray(frames) { next() }
}

/** RBJ biquad filter types. */
public enum class BiquadType { LOWPASS, HIGHPASS, BANDPASS, NOTCH, PEAKING, LOW_SHELF, HIGH_SHELF }

/** Direct-form-I biquad with RBJ cookbook coefficients. */
public class Biquad(
    public var type: BiquadType,
    frequencyHz: Double,
    public var q: Double = 0.7071,
    public var gainDb: Double = 0.0,
    public val sampleRate: Int = 44100,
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

    public var frequencyHz: Double = frequencyHz
        set(value) {
            field = value
            updateCoefficients()
        }

    init {
        updateCoefficients()
    }

    public fun updateCoefficients() {
        val f = frequencyHz.coerceIn(10.0, sampleRate / 2.0 - 10.0)
        val omega = 2.0 * PI * f / sampleRate
        val alpha = sin(omega) / (2.0 * q)
        val cosOmega = cos(omega)
        val bigA = 10.0.pow(gainDb / 40.0)
        var nb0 = 1.0
        var nb1 = 0.0
        var nb2 = 0.0
        var na0 = 1.0
        var na1 = 0.0
        var na2 = 0.0
        when (type) {
            BiquadType.LOWPASS -> {
                nb0 = (1 - cosOmega) / 2
                nb1 = 1 - cosOmega
                nb2 = (1 - cosOmega) / 2
                na0 = 1 + alpha
                na1 = -2 * cosOmega
                na2 = 1 - alpha
            }
            BiquadType.HIGHPASS -> {
                nb0 = (1 + cosOmega) / 2
                nb1 = -(1 + cosOmega)
                nb2 = (1 + cosOmega) / 2
                na0 = 1 + alpha
                na1 = -2 * cosOmega
                na2 = 1 - alpha
            }
            BiquadType.BANDPASS -> {
                nb0 = alpha
                nb1 = 0.0
                nb2 = -alpha
                na0 = 1 + alpha
                na1 = -2 * cosOmega
                na2 = 1 - alpha
            }
            BiquadType.NOTCH -> {
                nb0 = 1.0
                nb1 = -2 * cosOmega
                nb2 = 1.0
                na0 = 1 + alpha
                na1 = -2 * cosOmega
                na2 = 1 - alpha
            }
            BiquadType.PEAKING -> {
                nb0 = 1 + alpha * bigA
                nb1 = -2 * cosOmega
                nb2 = 1 - alpha * bigA
                na0 = 1 + alpha / bigA
                na1 = -2 * cosOmega
                na2 = 1 - alpha / bigA
            }
            BiquadType.LOW_SHELF -> {
                val sqrtA = sqrt(bigA)
                nb0 = bigA * ((bigA + 1) - (bigA - 1) * cosOmega + 2 * sqrtA * alpha)
                nb1 = 2 * bigA * ((bigA - 1) - (bigA + 1) * cosOmega)
                nb2 = bigA * ((bigA + 1) - (bigA - 1) * cosOmega - 2 * sqrtA * alpha)
                na0 = (bigA + 1) + (bigA - 1) * cosOmega + 2 * sqrtA * alpha
                na1 = -2 * ((bigA - 1) + (bigA + 1) * cosOmega)
                na2 = (bigA + 1) + (bigA - 1) * cosOmega - 2 * sqrtA * alpha
            }
            BiquadType.HIGH_SHELF -> {
                val sqrtA = sqrt(bigA)
                nb0 = bigA * ((bigA + 1) + (bigA - 1) * cosOmega + 2 * sqrtA * alpha)
                nb1 = -2 * bigA * ((bigA - 1) + (bigA + 1) * cosOmega)
                nb2 = bigA * ((bigA + 1) + (bigA - 1) * cosOmega - 2 * sqrtA * alpha)
                na0 = (bigA + 1) - (bigA - 1) * cosOmega + 2 * sqrtA * alpha
                na1 = 2 * ((bigA - 1) - (bigA + 1) * cosOmega)
                na2 = (bigA + 1) - (bigA - 1) * cosOmega - 2 * sqrtA * alpha
            }
        }
        b0 = nb0 / na0
        b1 = nb1 / na0
        b2 = nb2 / na0
        a1 = na1 / na0
        a2 = na2 / na0
    }

    public fun process(input: Float): Float {
        val x = input.toDouble()
        val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2 = x1
        x1 = x
        y2 = y1
        y1 = y
        return y.toFloat()
    }

    public fun processBlock(buffer: FloatArray) {
        for (i in buffer.indices) buffer[i] = process(buffer[i])
    }

    public fun reset() {
        x1 = 0.0
        x2 = 0.0
        y1 = 0.0
        y2 = 0.0
    }

    /** Magnitude response at [frequencyHz] in decibels. */
    public fun magnitudeDbAt(frequencyHz: Double): Double {
        val omega = 2.0 * PI * frequencyHz / sampleRate
        val cosW = cos(omega)
        val cos2W = cos(2 * omega)
        val sinW = sin(omega)
        val sin2W = sin(2 * omega)
        val numRe = b0 + b1 * cosW + b2 * cos2W
        val numIm = -(b1 * sinW + b2 * sin2W)
        val denRe = 1 + a1 * cosW + a2 * cos2W
        val denIm = -(a1 * sinW + a2 * sin2W)
        val magnitude = sqrt((numRe * numRe + numIm * numIm) / (denRe * denRe + denIm * denIm))
        return 20.0 * kotlin.math.log10(max(magnitude, 1e-12))
    }
}

/** One-pole lowpass/highpass pair (cheap tone control, DC blocker). */
public class OnePole(
    public val sampleRate: Int = 44100,
) {
    private var state: Double = 0.0
    private var dcState: Double = 0.0
    private var dcPrevInput: Double = 0.0

    public fun lowpass(
        input: Float,
        cutoffHz: Double,
    ): Float {
        val alpha = 1.0 - exp(-2.0 * PI * cutoffHz / sampleRate)
        state += alpha * (input - state)
        return state.toFloat()
    }

    /** DC-blocking highpass (R = 0.995). */
    public fun dcBlock(input: Float): Float {
        val x = input.toDouble()
        val y = x - dcPrevInput + 0.995 * dcState
        dcPrevInput = x
        dcState = y
        return y.toFloat()
    }

    public fun reset() {
        state = 0.0
        dcState = 0.0
        dcPrevInput = 0.0
    }
}

/** Fractional delay line with linear interpolation (chorus/flanger/pitch base). */
public class DelayLine(
    public val maxDelaySamples: Int,
) {
    init {
        require(maxDelaySamples > 0) { "maxDelaySamples must be positive" }
    }

    private val buffer = FloatArray(maxDelaySamples)
    private var writeIndex: Int = 0

    public fun write(sample: Float) {
        buffer[writeIndex] = sample
        writeIndex = (writeIndex + 1) % maxDelaySamples
    }

    public fun read(delaySamples: Double): Float {
        val clamped = delaySamples.coerceIn(0.0, (maxDelaySamples - 1).toDouble())
        val whole = clamped.toInt()
        val fraction = (clamped - whole).toFloat()
        val indexA = ((writeIndex - whole) % maxDelaySamples + maxDelaySamples) % maxDelaySamples
        val indexB = ((indexA - 1) % maxDelaySamples + maxDelaySamples) % maxDelaySamples
        return buffer[indexA] * (1f - fraction) + buffer[indexB] * fraction
    }

    public fun clear() {
        buffer.fill(0f)
        writeIndex = 0
    }
}

/** Feedback delay (echo) with damping lowpass in the loop. */
public class FeedbackDelay(
    public val sampleRate: Int = 44100,
    public var delaySeconds: Double = 0.375,
    public var feedback: Float = 0.4f,
    public var mix: Float = 0.3f,
    public var damping: Float = 0.3f,
) {
    private val line = DelayLine(sampleRate * 2)
    private var dampingState: Float = 0f

    public fun process(input: Float): Float {
        val delayed = line.read(delaySeconds * sampleRate)
        dampingState += (delayed - dampingState) * (1f - damping.coerceIn(0f, 0.99f))
        line.write(input + dampingState * feedback)
        return input * (1f - mix) + delayed * mix
    }

    public fun processBlock(buffer: FloatArray) {
        for (i in buffer.indices) buffer[i] = process(buffer[i])
    }

    public fun reset() {
        line.clear()
        dampingState = 0f
    }
}

/** LFO-modulated short delay: chorus (longer, gentle) or flanger (short, feedback). */
public class Chorus(
    public val sampleRate: Int = 44100,
    public var rateHz: Double = 0.8,
    public var depthMs: Double = 4.0,
    public var baseDelayMs: Double = 12.0,
    public var mix: Float = 0.5f,
    public var feedback: Float = 0f,
) {
    private val line = DelayLine(sampleRate / 5)
    private var lfoPhase: Double = 0.0

    public fun process(input: Float): Float {
        val modulation = sin(2.0 * PI * lfoPhase) * depthMs
        val delaySamples = (baseDelayMs + modulation) / 1000.0 * sampleRate
        val delayed = line.read(delaySamples)
        line.write(input + delayed * feedback)
        lfoPhase += rateHz / sampleRate
        if (lfoPhase >= 1.0) lfoPhase -= 1.0
        return input * (1f - mix) + delayed * mix
    }

    public fun processBlock(buffer: FloatArray) {
        for (i in buffer.indices) buffer[i] = process(buffer[i])
    }
}

/** Schroeder/Freeverb-style reverb: parallel comb filters into series allpasses. */
public class SchroederReverb(
    public val sampleRate: Int = 44100,
    public var roomSize: Float = 0.84f,
    public var damping: Float = 0.2f,
    public var wetMix: Float = 0.33f,
) {
    private class Comb(
        val delaySamples: Int,
        val feedback: Float,
        val damping: Float,
    ) {
        private val buffer = FloatArray(delaySamples)
        private var index = 0
        private var filterState = 0f

        fun process(input: Float): Float {
            val output = buffer[index]
            filterState = output * (1f - damping) + filterState * damping
            buffer[index] = input + filterState * feedback
            index = (index + 1) % delaySamples
            return output
        }
    }

    private class Allpass(
        val delaySamples: Int,
        val feedback: Float = 0.5f,
    ) {
        private val buffer = FloatArray(delaySamples)
        private var index = 0

        fun process(input: Float): Float {
            val buffered = buffer[index]
            val output = -input + buffered
            buffer[index] = input + buffered * feedback
            index = (index + 1) % delaySamples
            return output
        }
    }

    private val combs: List<Comb>
    private val allpasses: List<Allpass>

    init {
        val scale = sampleRate / 44100.0
        val combTunings = intArrayOf(1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617)
        combs = combTunings.map { Comb(max(1, (it * scale).toInt()), roomSize, damping) }
        val allpassTunings = intArrayOf(556, 441, 341, 225)
        allpasses = allpassTunings.map { Allpass(max(1, (it * scale).toInt())) }
    }

    public fun process(input: Float): Float {
        var wet = 0f
        for (comb in combs) wet += comb.process(input)
        wet /= combs.size
        for (allpass in allpasses) wet = allpass.process(wet)
        return input * (1f - wetMix) + wet * wetMix
    }

    public fun processBlock(buffer: FloatArray) {
        for (i in buffer.indices) buffer[i] = process(buffer[i])
    }

    public companion object {
        /** Renders an impulse response of the reverb (for convolution/analysis). */
        public fun impulseResponse(
            seconds: Double,
            sampleRate: Int = 44100,
        ): FloatArray {
            val reverb = SchroederReverb(sampleRate, wetMix = 1f)
            val frames = (seconds * sampleRate).toInt()
            return FloatArray(frames) { i -> reverb.process(if (i == 0) 1f else 0f) }
        }
    }
}

/** Direct convolution reverb with a finite impulse response (small IRs). */
public class ConvolutionReverb(
    public val impulseResponse: FloatArray,
    public var wetMix: Float = 0.4f,
) {
    init {
        require(impulseResponse.isNotEmpty()) { "impulse response must not be empty" }
    }

    private val history = FloatArray(impulseResponse.size)
    private var writeIndex: Int = 0

    public fun process(input: Float): Float {
        history[writeIndex] = input
        var wet = 0f
        for (tap in impulseResponse.indices) {
            val index = ((writeIndex - tap) % history.size + history.size) % history.size
            wet += history[index] * impulseResponse[tap]
        }
        writeIndex = (writeIndex + 1) % history.size
        return input * (1f - wetMix) + wet * wetMix
    }

    public fun processBlock(buffer: FloatArray) {
        for (i in buffer.indices) buffer[i] = process(buffer[i])
    }

    public companion object {
        /** Synthetic exponential-decay noise IR (deterministic seed). */
        public fun syntheticIr(
            seconds: Double,
            sampleRate: Int = 44100,
            decaySeconds: Double = 0.8,
            seed: Long = 9L,
        ): FloatArray {
            var state = seed
            val frames = (seconds * sampleRate).toInt()
            return FloatArray(frames) { i ->
                state = state * 6364136223846793005L + 1442695040888963407L
                val noise = ((state ushr 40) and 0xFFFFFF).toFloat() / 0x800000 - 1f
                val envelope = exp(-i.toDouble() / (decaySeconds * sampleRate)).toFloat()
                noise * envelope * 0.5f
            }
        }
    }
}

/** Feed-forward compressor with attack/release envelope and makeup gain. */
public class Compressor(
    public val sampleRate: Int = 44100,
    public var thresholdDb: Double = -18.0,
    public var ratio: Double = 4.0,
    public var attackSeconds: Double = 0.005,
    public var releaseSeconds: Double = 0.12,
    public var makeupDb: Double = 0.0,
    public var kneeDb: Double = 6.0,
) {
    private var envelopeDb: Double = -120.0

    public var gainReductionDb: Double = 0.0
        private set

    public fun process(input: Float): Float {
        val levelDb = 20.0 * kotlin.math.log10(max(abs(input.toDouble()), 1e-9))
        val coefficient =
            if (levelDb > envelopeDb) {
                exp(-1.0 / (attackSeconds * sampleRate))
            } else {
                exp(-1.0 / (releaseSeconds * sampleRate))
            }
        envelopeDb = coefficient * envelopeDb + (1 - coefficient) * levelDb
        val over = envelopeDb - thresholdDb
        gainReductionDb =
            when {
                over <= -kneeDb / 2 -> 0.0
                over >= kneeDb / 2 -> over * (1.0 - 1.0 / ratio)
                else -> {
                    val x = over + kneeDb / 2
                    (1.0 - 1.0 / ratio) * x * x / (2.0 * kneeDb)
                }
            }
        val gain = 10.0.pow((makeupDb - gainReductionDb) / 20.0)
        return (input * gain).toFloat()
    }

    public fun processBlock(buffer: FloatArray) {
        for (i in buffer.indices) buffer[i] = process(buffer[i])
    }
}

/** Lookahead limiter: hard ceiling with smoothed gain (no overshoot). */
public class Limiter(
    public val sampleRate: Int = 44100,
    public var ceiling: Float = 0.98f,
    public var releaseSeconds: Double = 0.05,
) {
    private var gain: Double = 1.0

    public fun process(input: Float): Float {
        val peak = abs(input.toDouble())
        val targetGain = if (peak > ceiling) ceiling / peak else 1.0
        gain =
            if (targetGain < gain) {
                targetGain
            } else {
                val coefficient = exp(-1.0 / (releaseSeconds * sampleRate))
                coefficient * gain + (1 - coefficient) * targetGain
            }
        return (input * gain).toFloat().coerceIn(-ceiling, ceiling)
    }

    public fun processBlock(buffer: FloatArray) {
        for (i in buffer.indices) buffer[i] = process(buffer[i])
    }
}

/** Waveshaper distortion (tanh drive) and bit crusher. */
public object Distortion {
    public fun tanhDrive(
        input: Float,
        drive: Float,
    ): Float {
        require(drive >= 0f) { "drive must be >= 0" }
        val gain = 1f + drive * 9f
        return (tanh((input * gain).toDouble()) / tanh(gain.toDouble().coerceAtLeast(1.0))).toFloat()
    }

    public fun bitCrush(
        input: Float,
        bits: Int,
    ): Float {
        require(bits in 1..16) { "bits must be in 1..16" }
        val levels = (1 shl bits).toFloat()
        return kotlin.math.round(input * levels) / levels
    }

    public fun processBlock(
        buffer: FloatArray,
        drive: Float,
    ) {
        for (i in buffer.indices) buffer[i] = tanhDrive(buffer[i], drive)
    }
}

/** Iterative radix-2 FFT (complex, in-place) plus magnitude spectrum helper. */
public object Fft {
    public fun transform(
        real: DoubleArray,
        imaginary: DoubleArray,
        inverse: Boolean = false,
    ) {
        val n = real.size
        require(n > 0 && (n and (n - 1)) == 0) { "FFT size must be a power of two" }
        require(imaginary.size == n) { "real/imaginary size mismatch" }
        // Bit-reversal permutation.
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                var tmp = real[i]
                real[i] = real[j]
                real[j] = tmp
                tmp = imaginary[i]
                imaginary[i] = imaginary[j]
                imaginary[j] = tmp
            }
        }
        var length = 2
        val sign = if (inverse) 1.0 else -1.0
        while (length <= n) {
            val angle = sign * 2.0 * PI / length
            val wReal = cos(angle)
            val wImag = sin(angle)
            for (i in 0 until n step length) {
                var curReal = 1.0
                var curImag = 0.0
                for (k in 0 until length / 2) {
                    val evenIndex = i + k
                    val oddIndex = i + k + length / 2
                    val oddReal = real[oddIndex] * curReal - imaginary[oddIndex] * curImag
                    val oddImag = real[oddIndex] * curImag + imaginary[oddIndex] * curReal
                    real[oddIndex] = real[evenIndex] - oddReal
                    imaginary[oddIndex] = imaginary[evenIndex] - oddImag
                    real[evenIndex] += oddReal
                    imaginary[evenIndex] += oddImag
                    val nextReal = curReal * wReal - curImag * wImag
                    curImag = curReal * wImag + curImag * wReal
                    curReal = nextReal
                }
            }
            length = length shl 1
        }
        if (inverse) {
            for (i in 0 until n) {
                real[i] /= n
                imaginary[i] /= n
            }
        }
    }

    /** Hann-windowed magnitude spectrum (n/2 bins) of a mono signal. */
    public fun magnitudeSpectrum(samples: FloatArray): DoubleArray {
        val n = samples.size
        require(n > 0 && (n and (n - 1)) == 0) { "size must be a power of two" }
        val real =
            DoubleArray(n) { i ->
                val window = 0.5 - 0.5 * cos(2.0 * PI * i / (n - 1).coerceAtLeast(1))
                samples[i] * window
            }
        val imaginary = DoubleArray(n)
        transform(real, imaginary)
        return DoubleArray(n / 2) { i -> sqrt(real[i] * real[i] + imaginary[i] * imaginary[i]) / n }
    }

    /** Dominant frequency estimate via peak bin + parabolic interpolation. */
    public fun dominantFrequency(
        samples: FloatArray,
        sampleRate: Int,
    ): Double {
        val spectrum = magnitudeSpectrum(samples)
        var peak = 1
        for (i in 2 until spectrum.size) {
            if (spectrum[i] > spectrum[peak]) peak = i
        }
        val alpha = spectrum[peak - 1]
        val beta = spectrum[peak]
        val gamma = if (peak + 1 < spectrum.size) spectrum[peak + 1] else beta
        val denominator = alpha - 2 * beta + gamma
        val shift = if (denominator == 0.0) 0.0 else 0.5 * (alpha - gamma) / denominator
        return (peak + shift) * sampleRate / samples.size
    }
}

/** MIDI note helpers and scale/chord theory for the sequencer. */
public object MusicTheory {
    public fun midiToFrequency(midiNote: Int): Double = 440.0 * 2.0.pow((midiNote - 69) / 12.0)

    public fun frequencyToMidi(frequencyHz: Double): Double = 69.0 + 12.0 * (ln(frequencyHz / 440.0) / ln(2.0))

    public val MAJOR_SCALE: IntArray = intArrayOf(0, 2, 4, 5, 7, 9, 11)
    public val MINOR_SCALE: IntArray = intArrayOf(0, 2, 3, 5, 7, 8, 10)
    public val PENTATONIC_SCALE: IntArray = intArrayOf(0, 2, 4, 7, 9)
    public val DORIAN_SCALE: IntArray = intArrayOf(0, 2, 3, 5, 7, 9, 10)

    /** Note for scale [degree] (wraps octaves) above [rootMidi]. */
    public fun scaleNote(
        rootMidi: Int,
        scale: IntArray,
        degree: Int,
    ): Int {
        val octave = Math.floorDiv(degree, scale.size)
        val index = Math.floorMod(degree, scale.size)
        return rootMidi + octave * 12 + scale[index]
    }

    /** Triad (root, third, fifth) as scale degrees -> MIDI notes. */
    public fun triad(
        rootMidi: Int,
        scale: IntArray,
        degree: Int,
    ): List<Int> =
        listOf(
            scaleNote(rootMidi, scale, degree),
            scaleNote(rootMidi, scale, degree + 2),
            scaleNote(rootMidi, scale, degree + 4),
        )

    public fun noteName(midiNote: Int): String {
        val names = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
        val octave = Math.floorDiv(midiNote, 12) - 1
        return names[Math.floorMod(midiNote, 12)] + octave
    }
}

/** One sequencer step: note (null = rest), velocity, gate fraction. */
public data class SequenceStep(
    public val midiNote: Int?,
    public val velocity: Float = 0.8f,
    public val gate: Float = 0.9f,
)

/**
 * Step sequencer rendering a monophonic synth voice (oscillator + ADSR +
 * lowpass) offline to a clip. Swing delays odd steps.
 */
public class StepSequencer(
    public val sampleRate: Int = 44100,
    public var bpm: Double = 120.0,
    public var stepsPerBeat: Int = 4,
    public var swing: Double = 0.0,
    public var waveform: Waveform = Waveform.SAW,
    public var cutoffHz: Double = 4000.0,
) {
    public fun stepDurationSeconds(): Double = 60.0 / bpm / stepsPerBeat

    public fun render(
        steps: List<SequenceStep>,
        repeats: Int = 1,
    ): AudioClip {
        require(steps.isNotEmpty() && repeats >= 1) { "need steps and repeats >= 1" }
        val stepSamples = (stepDurationSeconds() * sampleRate).toInt()
        val totalSteps = steps.size * repeats
        val out = FloatArray(stepSamples * totalSteps + sampleRate / 4)
        val oscillator = Oscillator(waveform, 440.0, sampleRate)
        val envelope = AdsrEnvelope(0.005, 0.08, 0.6f, 0.12, sampleRate)
        val filter = Biquad(BiquadType.LOWPASS, cutoffHz, 0.9, 0.0, sampleRate)
        var currentNote: Int? = null
        var gateOffAt = -1
        val swingSamples = (swing.coerceIn(0.0, 0.75) * stepSamples).toInt()
        val noteOnAt = mutableMapOf<Int, SequenceStep>()
        val noteOffAt = mutableSetOf<Int>()
        for (stepIndex in 0 until totalSteps) {
            val step = steps[stepIndex % steps.size]
            val start = stepIndex * stepSamples + if (stepIndex % 2 == 1) swingSamples else 0
            if (step.midiNote != null) {
                noteOnAt[start] = step
                noteOffAt.add(start + (stepSamples * step.gate).toInt())
            }
        }
        var velocity = 0.8f
        for (i in out.indices) {
            val step = noteOnAt[i]
            if (step != null && step.midiNote != null) {
                oscillator.frequencyHz = MusicTheory.midiToFrequency(step.midiNote)
                velocity = step.velocity
                currentNote = step.midiNote
                envelope.noteOn()
                gateOffAt = -1
            }
            if (i in noteOffAt && currentNote != null) {
                envelope.noteOff()
                gateOffAt = i
            }
            val raw = if (currentNote == null && !envelope.isActive) 0f else oscillator.next()
            out[i] = filter.process(raw * envelope.next() * velocity) * 0.7f
        }
        return AudioClip(sampleRate, out)
    }

    public companion object {
        /** Euclidean rhythm: [pulses] distributed over [steps] as evenly as possible. */
        public fun euclidean(
            pulses: Int,
            steps: Int,
        ): List<Boolean> {
            require(steps > 0 && pulses in 0..steps) { "bad euclidean parameters" }
            if (pulses == 0) return List(steps) { false }
            return List(steps) { i -> (i * pulses) % steps < pulses }
        }
    }
}

/**
 * Simple HRTF model: interaural time difference (Woodworth formula) as a
 * fractional delay per ear plus head-shadow lowpass/level difference.
 * Renders a mono clip to interleaved stereo for a static source position.
 */
public object HrtfSpatializer {
    public const val HEAD_RADIUS_METERS: Double = 0.0875
    public const val SPEED_OF_SOUND: Double = 343.0

    /** ITD in seconds for azimuth [azimuthRadians] (0 = front, + = left). */
    public fun interauralTimeDifference(azimuthRadians: Double): Double {
        val theta = azimuthRadians.coerceIn(-PI / 2, PI / 2)
        return HEAD_RADIUS_METERS / SPEED_OF_SOUND * (theta + sin(theta))
    }

    /** Azimuth/elevation/distance of [source] relative to a listener frame. */
    public fun sphericalCoordinates(
        source: Vec3,
        listener: Vec3,
        listenerForward: Vec3,
        listenerRight: Vec3,
        listenerUp: Vec3,
    ): Triple<Double, Double, Double> {
        val delta = source - listener
        val distance = delta.length().toDouble()
        if (distance == 0.0) return Triple(0.0, 0.0, 0.0)
        val dir = delta / distance.toFloat()
        val azimuth =
            kotlin.math.atan2(
                -dir.dot(listenerRight).toDouble(),
                dir.dot(listenerForward).toDouble(),
            )
        val elevation = kotlin.math.asin(dir.dot(listenerUp).toDouble().coerceIn(-1.0, 1.0))
        return Triple(azimuth, elevation, distance)
    }

    /** Renders [clip] to interleaved stereo at the given azimuth/elevation/distance. */
    public fun renderStereo(
        clip: AudioClip,
        azimuthRadians: Double,
        elevationRadians: Double = 0.0,
        distanceMeters: Double = 2.0,
    ): FloatArray {
        val itd = interauralTimeDifference(azimuthRadians)
        val sampleRate = clip.sampleRate
        val leftDelay = if (itd > 0) 0.0 else -itd * sampleRate
        val rightDelay = if (itd > 0) itd * sampleRate else 0.0
        // Head shadow: far ear is quieter and darker.
        val shadow = abs(sin(azimuthRadians)).toFloat()
        val leftGain = if (azimuthRadians > 0) 1f else 1f - 0.45f * shadow
        val rightGain = if (azimuthRadians > 0) 1f - 0.45f * shadow else 1f
        val distanceGain = (1.0 / (1.0 + distanceMeters)).toFloat()
        val elevationGain = (0.85 + 0.15 * cos(elevationRadians)).toFloat()
        val maxDelay = max(leftDelay, rightDelay).toInt() + 2
        val out = FloatArray((clip.samples.size + maxDelay) * 2)
        val leftFilter = OnePole(sampleRate)
        val rightFilter = OnePole(sampleRate)
        val leftCutoff = if (azimuthRadians > 0) 16000.0 else 16000.0 - 11000.0 * shadow
        val rightCutoff = if (azimuthRadians > 0) 16000.0 - 11000.0 * shadow else 16000.0

        fun sampleAt(index: Double): Float {
            val whole = index.toInt()
            val fraction = (index - whole).toFloat()
            val a = clip.samples.getOrElse(whole) { 0f }
            val b = clip.samples.getOrElse(whole + 1) { 0f }
            return a * (1f - fraction) + b * fraction
        }
        for (frame in 0 until clip.samples.size + maxDelay) {
            val left = leftFilter.lowpass(sampleAt(frame - leftDelay), leftCutoff)
            val right = rightFilter.lowpass(sampleAt(frame - rightDelay), rightCutoff)
            out[frame * 2] = left * leftGain * distanceGain * elevationGain
            out[frame * 2 + 1] = right * rightGain * distanceGain * elevationGain
        }
        return out
    }

    /** Doppler pitch factor for a source moving toward/away from the listener. */
    public fun dopplerFactor(sourceVelocityTowardListener: Double): Double =
        SPEED_OF_SOUND / max(SPEED_OF_SOUND - sourceVelocityTowardListener, 1.0)
}

/** Polyphonic synth voice pool: oscillator+ADSR+filter per voice, oldest-steal. */
public class Synth(
    public val sampleRate: Int = 44100,
    public val maxVoices: Int = 16,
    public var waveform: Waveform = Waveform.SAW,
    public var cutoffHz: Double = 6000.0,
) {
    private class Voice(
        val sampleRate: Int,
    ) {
        val oscillator = Oscillator(Waveform.SAW, 440.0, sampleRate)
        val envelope = AdsrEnvelope(0.005, 0.1, 0.7f, 0.25, sampleRate)
        var note: Int = -1
        var velocity: Float = 0f
        var startedAt: Long = 0L
    }

    private val voices: List<Voice> = List(maxVoices) { Voice(sampleRate) }
    private val filter = Biquad(BiquadType.LOWPASS, cutoffHz, 0.8, 0.0, sampleRate)
    private var clock: Long = 0L

    public val activeVoiceCount: Int get() = voices.count { it.envelope.isActive }

    public fun noteOn(
        midiNote: Int,
        velocity: Float = 0.8f,
    ) {
        val voice =
            voices.firstOrNull { !it.envelope.isActive }
                ?: voices.minByOrNull { it.startedAt }
                ?: return
        voice.oscillator.waveform = waveform
        voice.oscillator.frequencyHz = MusicTheory.midiToFrequency(midiNote)
        voice.oscillator.reset()
        voice.note = midiNote
        voice.velocity = velocity
        voice.startedAt = clock
        voice.envelope.noteOn()
    }

    public fun noteOff(midiNote: Int) {
        for (voice in voices) {
            if (voice.note == midiNote && voice.envelope.isActive) voice.envelope.noteOff()
        }
    }

    public fun allNotesOff() {
        for (voice in voices) voice.envelope.noteOff()
    }

    public fun render(frames: Int): FloatArray {
        filter.frequencyHz = cutoffHz
        val out = FloatArray(frames)
        for (i in 0 until frames) {
            var sum = 0f
            for (voice in voices) {
                if (voice.envelope.isActive) {
                    sum += voice.oscillator.next() * voice.envelope.next() * voice.velocity
                }
            }
            out[i] = filter.process(sum / maxVoices.toFloat().sqrt()) * 0.9f
            clock++
        }
        return out
    }
}

private fun Float.sqrt(): Float = sqrt(this.toDouble()).toFloat()

/** WAV decoding (16-bit PCM mono/stereo) — inverse of [WavWriter] plus stereo. */
public object WavReader {
    public data class DecodedWav(
        public val sampleRate: Int,
        public val channels: Int,
        public val interleaved: FloatArray,
    ) {
        public fun channel(index: Int): FloatArray {
            require(index in 0 until channels) { "channel out of range" }
            val frames = interleaved.size / channels
            return FloatArray(frames) { interleaved[it * channels + index] }
        }

        public fun toMonoClip(): AudioClip {
            val frames = interleaved.size / channels
            val mono =
                FloatArray(frames) { frame ->
                    var sum = 0f
                    for (ch in 0 until channels) sum += interleaved[frame * channels + ch]
                    sum / channels
                }
            return AudioClip(sampleRate, mono)
        }
    }

    public fun decode(bytes: ByteArray): DecodedWav {
        require(bytes.size >= 44) { "wav too small" }

        fun stringAt(
            offset: Int,
            length: Int,
        ): String = String(bytes, offset, length, Charsets.US_ASCII)

        fun intAt(offset: Int): Int =
            (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or ((bytes[offset + 3].toInt() and 0xFF) shl 24)

        fun shortAt(offset: Int): Int = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
        require(stringAt(0, 4) == "RIFF" && stringAt(8, 4) == "WAVE") { "not a WAV file" }
        var offset = 12
        var channels = 1
        var sampleRate = 44100
        var bitsPerSample = 16
        var dataOffset = -1
        var dataSize = 0
        while (offset + 8 <= bytes.size) {
            val chunkId = stringAt(offset, 4)
            val chunkSize = intAt(offset + 4)
            when (chunkId) {
                "fmt " -> {
                    channels = shortAt(offset + 10)
                    sampleRate = intAt(offset + 12)
                    bitsPerSample = shortAt(offset + 22)
                }
                "data" -> {
                    dataOffset = offset + 8
                    dataSize = min(chunkSize, bytes.size - dataOffset)
                }
            }
            offset += 8 + chunkSize + (chunkSize % 2)
        }
        require(dataOffset >= 0) { "no data chunk" }
        require(bitsPerSample == 16) { "only 16-bit PCM supported, got $bitsPerSample" }
        val sampleCount = dataSize / 2
        val samples =
            FloatArray(sampleCount) { i ->
                val value = shortAt(dataOffset + i * 2).toShort()
                value / 32767f
            }
        return DecodedWav(sampleRate, channels, samples)
    }
}

/** Audio analysis: RMS, peak, zero crossings, spectral centroid, loudness approx. */
public object AudioAnalysis {
    public fun rms(samples: FloatArray): Float {
        if (samples.isEmpty()) return 0f
        var sum = 0.0
        for (s in samples) sum += s.toDouble() * s
        return sqrt(sum / samples.size).toFloat()
    }

    public fun peakDbfs(samples: FloatArray): Double {
        val peak = samples.maxOfOrNull { abs(it) } ?: 0f
        return 20.0 * kotlin.math.log10(max(peak.toDouble(), 1e-9))
    }

    public fun zeroCrossingRate(samples: FloatArray): Float {
        if (samples.size < 2) return 0f
        var crossings = 0
        for (i in 1 until samples.size) {
            if ((samples[i - 1] < 0f) != (samples[i] < 0f)) crossings++
        }
        return crossings.toFloat() / (samples.size - 1)
    }

    public fun spectralCentroid(
        samples: FloatArray,
        sampleRate: Int,
    ): Double {
        val spectrum = Fft.magnitudeSpectrum(samples)
        var weighted = 0.0
        var total = 0.0
        for (i in spectrum.indices) {
            val frequency = i.toDouble() * sampleRate / samples.size
            weighted += frequency * spectrum[i]
            total += spectrum[i]
        }
        return if (total == 0.0) 0.0 else weighted / total
    }

    /** Crest factor (peak/RMS) in dB. */
    public fun crestFactorDb(samples: FloatArray): Double {
        val peak = samples.maxOfOrNull { abs(it) } ?: 0f
        val rmsValue = rms(samples)
        if (rmsValue == 0f) return 0.0
        return 20.0 * kotlin.math.log10(peak.toDouble() / rmsValue)
    }

    public fun normalize(
        samples: FloatArray,
        targetPeak: Float = 0.99f,
    ): FloatArray {
        val peak = samples.maxOfOrNull { abs(it) } ?: 0f
        if (peak == 0f) return samples.copyOf()
        val gain = targetPeak / peak
        return FloatArray(samples.size) { samples[it] * gain }
    }

    public fun fadeInOut(
        samples: FloatArray,
        fadeSamples: Int,
    ): FloatArray {
        require(fadeSamples >= 0) { "fadeSamples must be >= 0" }
        val out = samples.copyOf()
        val fade = min(fadeSamples, samples.size / 2)
        for (i in 0 until fade) {
            val gain = i.toFloat() / fade
            out[i] *= gain
            out[out.size - 1 - i] *= gain
        }
        return out
    }
}
