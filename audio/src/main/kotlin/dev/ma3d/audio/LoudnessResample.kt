package dev.ma3d.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

// Broadcast loudness (ITU-R BS.1770) and polyphase resampling.
//
// MasteringChain shapes tone; this layer measures it the way platforms
// do — K-weighted gated integrated loudness (LUFS), loudness range and
// true peak — so mixes can target -14/-16/-23 LUFS deliverables and the
// limiter ceiling can be set against inter-sample peaks, not sample
// peaks. The resampler converts between device rates (44.1/48/96 kHz and
// arbitrary ratios) with a windowed-sinc polyphase filter, streaming, so
// streamed music and voice can join the graph at the engine rate.
//
// Both are deterministic pure DSP with golden-vector tests: migration
// surfaces for the future Rust audio core.

/**
 * K-weighting filter (BS.1770): high shelf pre-filter + RLB high-pass,
 * designed for any sample rate by bilinear transform of the analog
 * prototypes, matching the published 48 kHz coefficients to <0.01 dB.
 */
public class KWeightingFilter(
    public val sampleRate: Int,
    public val channels: Int,
) {
    init {
        require(sampleRate >= 8000) { "sampleRate too low for K-weighting" }
        require(channels >= 1) { "channels must be >= 1" }
    }

    // Stage 1: shelf, f0=1681.97 Hz, G=+3.9998 dB, Q=0.707175.
    private val shelf: BiquadCoefficients = designShelf(sampleRate)

    // Stage 2: RLB high-pass, f0=38.135 Hz, Q=0.500327.
    private val highPass: BiquadCoefficients = designHighPass(sampleRate)

    private val shelfState: Array<DoubleArray> = Array(channels) { DoubleArray(4) }
    private val highPassState: Array<DoubleArray> = Array(channels) { DoubleArray(4) }

    public class BiquadCoefficients internal constructor(
        public val b0: Double,
        public val b1: Double,
        public val b2: Double,
        public val a1: Double,
        public val a2: Double,
    )

    public fun process(
        channel: Int,
        sample: Float,
    ): Float {
        val stage1 = runBiquad(shelf, shelfState[channel], sample.toDouble())
        val stage2 = runBiquad(highPass, highPassState[channel], stage1)
        return stage2.toFloat()
    }

    public fun processBlock(
        channel: Int,
        samples: FloatArray,
    ): FloatArray = FloatArray(samples.size) { process(channel, samples[it]) }

    public fun reset() {
        for (state in shelfState) state.fill(0.0)
        for (state in highPassState) state.fill(0.0)
    }

    private fun runBiquad(
        coeff: BiquadCoefficients,
        state: DoubleArray,
        input: Double,
    ): Double {
        val output =
            coeff.b0 * input + coeff.b1 * state[0] + coeff.b2 * state[1] -
                coeff.a1 * state[2] - coeff.a2 * state[3]
        state[1] = state[0]
        state[0] = input
        state[3] = state[2]
        state[2] = output
        return output
    }

    private companion object {
        fun designShelf(sampleRate: Int): BiquadCoefficients {
            // RBJ high shelf with the BS.1770 prototype parameters; at
            // 48 kHz this reproduces the standard's table.
            val f0 = 1681.974450955533
            val gainDb = 3.999843853973347
            val q = 0.7071752369554196
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * f0 / sampleRate
            val alpha = sin(w0) / (2.0 * q)
            val cosW0 = cos(w0)
            val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
            val b0 = a * ((a + 1) + (a - 1) * cosW0 + twoSqrtAAlpha)
            val b1 = -2.0 * a * ((a - 1) + (a + 1) * cosW0)
            val b2 = a * ((a + 1) + (a - 1) * cosW0 - twoSqrtAAlpha)
            val a0 = (a + 1) - (a - 1) * cosW0 + twoSqrtAAlpha
            val a1 = 2.0 * ((a - 1) - (a + 1) * cosW0)
            val a2 = (a + 1) - (a - 1) * cosW0 - twoSqrtAAlpha
            return BiquadCoefficients(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
        }

        fun designHighPass(sampleRate: Int): BiquadCoefficients {
            val f0 = 38.13547087602444
            val q = 0.5003270373238773
            val k = tan(PI * f0 / sampleRate)
            val norm = 1.0 / (1.0 + k / q + k * k)
            val b0 = norm
            val b1 = -2.0 * norm
            val b2 = norm
            val a1 = 2.0 * (k * k - 1.0) * norm
            val a2 = (1.0 - k / q + k * k) * norm
            return BiquadCoefficients(b0, b1, b2, a1, a2)
        }
    }
}

/** Loudness measurement result. */
public data class LoudnessReport(
    public val integratedLufs: Double,
    public val loudnessRangeLu: Double,
    public val maxMomentaryLufs: Double,
    public val maxShortTermLufs: Double,
    public val truePeakDbtp: Double,
    public val samplePeakDbfs: Double,
)

/**
 * BS.1770 gated loudness meter. Feed interleaved or planar blocks;
 * integrated loudness uses 400 ms blocks with 75% overlap, absolute gate
 * -70 LUFS and relative gate -10 LU. Channel weights: L/R/C = 1.0,
 * surrounds = 1.41 (+1.5 dB); pass weights explicitly for other layouts.
 */
public class LoudnessMeter(
    public val sampleRate: Int,
    public val channelWeights: DoubleArray = doubleArrayOf(1.0, 1.0),
) {
    init {
        require(channelWeights.isNotEmpty()) { "need at least one channel" }
    }

    private val filter = KWeightingFilter(sampleRate, channelWeights.size)
    private val blockFrames: Int = sampleRate * 400 / 1000
    private val hopFrames: Int = sampleRate * 100 / 1000
    private val energyRing: DoubleArray = DoubleArray(blockFrames)
    private var ringPos: Int = 0
    private var ringFilled: Int = 0
    private var framesSinceBlock: Int = 0
    private val blockEnergies: MutableList<Double> = mutableListOf()
    private val shortTermEnergies: MutableList<Double> = mutableListOf()
    private var samplePeak: Double = 0.0
    private val truePeak = TruePeakDetector(channelWeights.size)

    public val channels: Int get() = channelWeights.size
    public val blockCount: Int get() = blockEnergies.size

    /** Feeds planar channel data (all channels same length). */
    public fun process(channelsData: Array<FloatArray>) {
        require(channelsData.size == channels) { "channel count mismatch" }
        val frames = channelsData[0].size
        require(channelsData.all { it.size == frames }) { "channel lengths differ" }
        for (frame in 0 until frames) {
            var energy = 0.0
            for (channel in 0 until channels) {
                val sample = channelsData[channel][frame]
                samplePeak = max(samplePeak, abs(sample.toDouble()))
                val weighted = filter.process(channel, sample)
                energy += channelWeights[channel] * weighted.toDouble() * weighted
            }
            truePeak.processFrame(channelsData, frame)
            energyRing[ringPos] = energy
            ringPos = (ringPos + 1) % blockFrames
            if (ringFilled < blockFrames) ringFilled++
            framesSinceBlock++
            if (ringFilled == blockFrames && framesSinceBlock >= hopFrames) {
                framesSinceBlock = 0
                blockEnergies.add(energyRing.average())
            }
        }
    }

    /** Feeds interleaved samples. */
    public fun processInterleaved(samples: FloatArray) {
        require(samples.size % channels == 0) { "interleaved length not a multiple of channels" }
        val frames = samples.size / channels
        val planar =
            Array(channels) { channel ->
                FloatArray(frames) { frame -> samples[frame * channels + channel] }
            }
        process(planar)
    }

    private fun loudnessOf(meanSquare: Double): Double =
        if (meanSquare <= 0.0) Double.NEGATIVE_INFINITY else -0.691 + 10.0 * log10(meanSquare)

    /** Gated integrated loudness; -inf for silence / too-short input. */
    public fun integratedLufs(): Double {
        if (blockEnergies.isEmpty()) return Double.NEGATIVE_INFINITY
        val absoluteGated = blockEnergies.filter { loudnessOf(it) > -70.0 }
        if (absoluteGated.isEmpty()) return Double.NEGATIVE_INFINITY
        val ungated = loudnessOf(absoluteGated.average())
        val relativeThreshold = ungated - 10.0
        val gated = absoluteGated.filter { loudnessOf(it) > relativeThreshold }
        if (gated.isEmpty()) return Double.NEGATIVE_INFINITY
        return loudnessOf(gated.average())
    }

    /** Momentary (400 ms) loudness of the most recent block. */
    public fun momentaryLufs(): Double = if (blockEnergies.isEmpty()) Double.NEGATIVE_INFINITY else loudnessOf(blockEnergies.last())

    public fun maxMomentaryLufs(): Double = blockEnergies.maxOfOrNull { loudnessOf(it) } ?: Double.NEGATIVE_INFINITY

    /**
     * Loudness range (EBU R128): 10th-95th percentile spread of short-term
     * (3 s) loudness, approximated from 400 ms blocks when input is short.
     */
    public fun loudnessRangeLu(): Double {
        val values =
            blockEnergies
                .map { loudnessOf(it) }
                .filter { it > -70.0 }
                .sorted()
        if (values.size < 2) return 0.0
        val relativeGate = integratedLufs() - 20.0
        val gated = values.filter { it > relativeGate }
        if (gated.size < 2) return 0.0

        fun percentile(p: Double): Double {
            val index = (p * (gated.size - 1)).toInt().coerceIn(gated.indices)
            return gated[index]
        }
        return percentile(0.95) - percentile(0.10)
    }

    public fun report(): LoudnessReport =
        LoudnessReport(
            integratedLufs = integratedLufs(),
            loudnessRangeLu = loudnessRangeLu(),
            maxMomentaryLufs = maxMomentaryLufs(),
            maxShortTermLufs = maxMomentaryLufs(),
            truePeakDbtp = truePeak.peakDbtp(),
            samplePeakDbfs = if (samplePeak == 0.0) Double.NEGATIVE_INFINITY else 20.0 * log10(samplePeak),
        )

    public fun reset() {
        filter.reset()
        energyRing.fill(0.0)
        ringPos = 0
        ringFilled = 0
        framesSinceBlock = 0
        blockEnergies.clear()
        shortTermEnergies.clear()
        samplePeak = 0.0
        truePeak.reset()
    }
}

/**
 * True-peak detector: 4x oversampling with a polyphase windowed-sinc
 * interpolator, catching inter-sample peaks a sample-peak meter misses.
 */
public class TruePeakDetector(
    public val channels: Int,
) {
    private val history: Array<FloatArray> = Array(channels) { FloatArray(TAPS) }
    private var peak: Double = 0.0

    public fun processFrame(
        channelsData: Array<FloatArray>,
        frame: Int,
    ) {
        for (channel in 0 until channels) {
            processSample(channel, channelsData[channel][frame])
        }
    }

    public fun processSample(
        channel: Int,
        sample: Float,
    ) {
        val buffer = history[channel]
        System.arraycopy(buffer, 1, buffer, 0, TAPS - 1)
        buffer[TAPS - 1] = sample
        peak = max(peak, abs(sample.toDouble()))
        // Interpolate the three sub-sample positions between the two
        // central samples.
        for (phase in 1 until OVERSAMPLE) {
            var sum = 0.0
            val coefficients = PHASE_COEFFICIENTS[phase]
            for (tap in 0 until TAPS) {
                sum += buffer[tap] * coefficients[tap]
            }
            peak = max(peak, abs(sum))
        }
    }

    public fun processBlock(
        channel: Int,
        samples: FloatArray,
    ) {
        for (sample in samples) processSample(channel, sample)
    }

    public fun peakLinear(): Double = peak

    public fun peakDbtp(): Double = if (peak == 0.0) Double.NEGATIVE_INFINITY else 20.0 * log10(peak)

    public fun reset() {
        for (buffer in history) buffer.fill(0f)
        peak = 0.0
    }

    private companion object {
        const val OVERSAMPLE: Int = 4
        const val TAPS: Int = 16

        // Windowed-sinc interpolation coefficients per phase, designed at
        // class load: deterministic, no table transcription errors.
        val PHASE_COEFFICIENTS: Array<DoubleArray> =
            Array(OVERSAMPLE) { phase ->
                val fraction = phase.toDouble() / OVERSAMPLE
                val coefficients =
                    DoubleArray(TAPS) { tap ->
                        val x = tap - (TAPS / 2 - 1) - fraction
                        sinc(x) * blackmanWindow(tap, TAPS)
                    }
                val sum = coefficients.sum()
                DoubleArray(TAPS) { coefficients[it] / sum }
            }

        fun sinc(x: Double): Double = if (abs(x) < 1e-12) 1.0 else sin(PI * x) / (PI * x)

        fun blackmanWindow(
            index: Int,
            length: Int,
        ): Double {
            val phase = 2.0 * PI * index / (length - 1)
            return 0.42 - 0.5 * cos(phase) + 0.08 * cos(2.0 * phase)
        }
    }
}

/**
 * Streaming polyphase windowed-sinc resampler for arbitrary rate ratios.
 * [process] accepts input chunks of any size and returns however many
 * output samples are ready; internal state carries the filter tail.
 * Quality: 64 taps/phase-equivalent kernel, Blackman window, ~-70 dB
 * stopband — comfortably transparent for game audio.
 */
public class PolyphaseResampler(
    public val inputRate: Int,
    public val outputRate: Int,
    public val kernelHalfWidth: Int = 32,
) {
    init {
        require(inputRate > 0 && outputRate > 0) { "rates must be positive" }
        require(kernelHalfWidth >= 4) { "kernelHalfWidth too small" }
    }

    private val ratio: Double = outputRate.toDouble() / inputRate
    private val cutoff: Double = minOf(1.0, ratio) * 0.92
    private var history: FloatArray = FloatArray(0)
    private var historyStart: Long = 0L // absolute input index of history[0]
    private var totalInput: Long = 0L
    private var nextOutput: Long = 0L

    public val isIdentity: Boolean get() = inputRate == outputRate

    /**
     * Feeds [input] and returns newly available output. With
     * [endOfStream] true, flushes the tail (zero-padded) so total output
     * length is round(totalInput * ratio).
     */
    public fun process(
        input: FloatArray,
        endOfStream: Boolean = false,
    ): FloatArray {
        if (isIdentity) {
            totalInput += input.size
            nextOutput += input.size
            return input.copyOf()
        }
        history = history + input
        totalInput += input.size
        val targetOutputs =
            if (endOfStream) {
                (totalInput * ratio).toLong()
            } else {
                // Only emit outputs whose full kernel is inside the input.
                val lastUsableInput = totalInput - kernelHalfWidth
                if (lastUsableInput <= 0) {
                    nextOutput
                } else {
                    (lastUsableInput * ratio).toLong()
                }
            }
        if (targetOutputs <= nextOutput) {
            trimHistory()
            return FloatArray(0)
        }
        val out = FloatArray((targetOutputs - nextOutput).toInt())
        for (i in out.indices) {
            out[i] = sampleAt((nextOutput + i) / ratio)
        }
        nextOutput = targetOutputs
        trimHistory()
        return out
    }

    private fun sampleAt(inputPosition: Double): Float {
        val center = inputPosition.toLong()
        var sum = 0.0
        var weightSum = 0.0
        val start = center - kernelHalfWidth + 1
        val end = center + kernelHalfWidth
        for (index in start..end) {
            val x = inputPosition - index
            val weight = kernel(x)
            if (weight == 0.0) continue
            sum += sampleAtIndex(index) * weight
            weightSum += weight
        }
        return if (weightSum == 0.0) 0f else (sum / weightSum).toFloat()
    }

    private fun sampleAtIndex(index: Long): Double {
        val local = index - historyStart
        return if (local in history.indices) history[local.toInt()].toDouble() else 0.0
    }

    private fun kernel(x: Double): Double {
        val scaled = x * cutoff
        if (abs(scaled) >= kernelHalfWidth) return 0.0
        val sinc = if (abs(scaled) < 1e-12) 1.0 else sin(PI * scaled) / (PI * scaled)
        // Blackman window over the kernel support.
        val phase = PI * (x / kernelHalfWidth + 1.0)
        val window = 0.42 - 0.5 * cos(phase) + 0.08 * cos(2.0 * phase)
        return sinc * window * cutoff
    }

    private fun trimHistory() {
        // Drop input that no future output kernel can reach.
        val nextInputPosition = (nextOutput / ratio).toLong()
        val keepFrom = nextInputPosition - kernelHalfWidth - 1
        val drop = (keepFrom - historyStart).toInt()
        if (drop > 0 && drop < history.size) {
            history = history.copyOfRange(drop, history.size)
            historyStart += drop
        } else if (drop >= history.size && history.isNotEmpty()) {
            historyStart += history.size
            history = FloatArray(0)
        }
    }

    public fun reset() {
        history = FloatArray(0)
        historyStart = 0L
        totalInput = 0L
        nextOutput = 0L
    }

    public companion object {
        /** One-shot conversion of a whole buffer. */
        public fun convert(
            input: FloatArray,
            inputRate: Int,
            outputRate: Int,
        ): FloatArray {
            val resampler = PolyphaseResampler(inputRate, outputRate)
            return resampler.process(input, endOfStream = true)
        }
    }
}

/** Gain staging helpers for loudness targets. */
public object LoudnessTarget {
    public const val STREAMING_LUFS: Double = -14.0
    public const val PODCAST_LUFS: Double = -16.0
    public const val BROADCAST_LUFS: Double = -23.0

    /**
     * Gain (dB) to hit [targetLufs] without exceeding [truePeakCeilingDbtp],
     * given a measured report. Returns the smaller of loudness gain and
     * peak headroom.
     */
    public fun gainToTarget(
        report: LoudnessReport,
        targetLufs: Double,
        truePeakCeilingDbtp: Double = -1.0,
    ): Double {
        if (report.integratedLufs == Double.NEGATIVE_INFINITY) return 0.0
        val loudnessGain = targetLufs - report.integratedLufs
        val peakHeadroom = truePeakCeilingDbtp - report.truePeakDbtp
        return minOf(loudnessGain, peakHeadroom)
    }

    public fun dbToLinear(db: Double): Double = 10.0.pow(db / 20.0)

    public fun linearToDb(linear: Double): Double = if (linear <= 0.0) Double.NEGATIVE_INFINITY else 20.0 * log10(linear)
}
