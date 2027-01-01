package dev.ma3d.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Physical-modeling synthesis: instruments simulated from their mechanics
 * rather than sampled, so a game can ship a guitar, a drum kit and a voice
 * in kilobytes of code. Everything is deterministic — excitation noise comes
 * from seeded generators — so a rendered cue is identical in editor, build
 * and replay.
 */
public object PhysicalModeling {
    private class SeededNoise(
        seed: Long,
    ) {
        private var state: Long = seed

        fun nextFloat(): Float {
            state += -7046029254386353131L
            var z = state
            z = (z xor (z ushr 30)) * -4658895280553007687L
            z = (z xor (z ushr 27)) * -7723592293110705685L
            z = z xor (z ushr 31)
            return ((z ushr 40).toFloat() / (1L shl 24).toFloat()) * 2f - 1f
        }
    }

    /**
     * Karplus-Strong plucked string. [brightness] controls the low-pass in
     * the feedback loop (0 dark, 1 bright), [damping] the overall decay.
     * Fractional delay via linear interpolation keeps tuning accurate at
     * high pitches where the period is a handful of samples.
     */
    public class PluckedString(
        public val sampleRate: Int = 48000,
    ) {
        private var delayLine: FloatArray = FloatArray(0)
        private var writeIndex: Int = 0
        private var periodSamples: Double = 0.0
        private var brightness: Double = 0.5
        private var damping: Double = 0.996

        public var active: Boolean = false
            private set

        /** Excites the string at [frequencyHz] with a noise burst shaped by [pickPosition]. */
        public fun pluck(
            frequencyHz: Double,
            velocity: Float = 1f,
            brightness: Double = 0.5,
            damping: Double = 0.996,
            pickPosition: Double = 0.15,
            seed: Long = 1234L,
        ) {
            require(frequencyHz > 20.0 && frequencyHz < sampleRate / 2.0) { "frequency out of range" }
            require(brightness in 0.0..1.0 && damping in 0.9..1.0) { "brightness/damping out of range" }
            periodSamples = sampleRate / frequencyHz
            val length = maxOf(2, periodSamples.toInt())
            delayLine = FloatArray(length)
            val noise = SeededNoise(seed)
            val pickIndex = (length * pickPosition.coerceIn(0.02, 0.5)).toInt()
            var previousNoise = 0f
            for (i in 0 until length) {
                // Comb filtering from the pick position: energy at harmonics
                // with a node at the pick point is suppressed. The excitation
                // is low-passed, as a fingertip or pick would shape it.
                val raw = noise.nextFloat()
                val smoothed = 0.5f * raw + 0.5f * previousNoise
                previousNoise = raw
                val mirror = delayLine.getOrElse(i - pickIndex) { 0f }
                delayLine[i] = (smoothed - 0.5f * mirror) * velocity
            }
            writeIndex = 0
            this.brightness = brightness
            this.damping = damping
            active = true
        }

        /** Renders [count] samples, adding into [output] at [offset]. */
        public fun render(
            output: FloatArray,
            offset: Int = 0,
            count: Int = output.size - offset,
        ) {
            if (!active) return
            val length = delayLine.size
            // Brightness 0 is the classic two-sample average (darkest);
            // brighter settings blend less and keep harmonics alive longer.
            val blend = 0.5 - 0.25 * brightness
            val fraction = (periodSamples - periodSamples.toInt()).toFloat()
            for (i in 0 until count) {
                val current = delayLine[writeIndex]
                val next = delayLine[(writeIndex + 1) % length]
                val filtered = ((1.0 - blend) * current + blend * next).toFloat()
                delayLine[writeIndex] = (filtered * damping).toFloat()
                output[offset + i] += current + (next - current) * fraction * 0.5f
                writeIndex = (writeIndex + 1) % length
            }
        }

        public fun stop() {
            active = false
            delayLine.fill(0f)
        }
    }

    /**
     * Modal synthesis: a bank of damped resonators, one per vibration mode.
     * [modes] are (frequency ratio, decay seconds, gain) triples relative to
     * the fundamental, which is how bells, bars and drum membranes are
     * described in the literature.
     */
    public class ModalResonator(
        public val sampleRate: Int = 48000,
    ) {
        public data class Mode(
            public val frequencyRatio: Double,
            public val decaySeconds: Double,
            public val gain: Double,
        )

        private class Resonator(
            val coefficient: Double,
            val radius: Double,
            val gain: Double,
        ) {
            var y1: Double = 0.0
            var y2: Double = 0.0
        }

        private var resonators: List<Resonator> = emptyList()

        public var active: Boolean = false
            private set

        /** Strikes the body at [fundamentalHz] with the given mode set. */
        public fun strike(
            fundamentalHz: Double,
            modes: List<Mode>,
            velocity: Float = 1f,
        ) {
            require(fundamentalHz > 0.0) { "fundamental must be positive" }
            require(modes.isNotEmpty()) { "at least one mode required" }
            resonators =
                modes.mapNotNull { mode ->
                    val frequency = fundamentalHz * mode.frequencyRatio
                    if (frequency >= sampleRate / 2.0) return@mapNotNull null
                    val radius = exp(-6.907755 / (mode.decaySeconds * sampleRate))
                    val coefficient = 2.0 * radius * cos(2.0 * PI * frequency / sampleRate)
                    Resonator(coefficient, radius, mode.gain).also {
                        it.y1 = velocity * mode.gain
                    }
                }
            active = resonators.isNotEmpty()
        }

        public fun render(
            output: FloatArray,
            offset: Int = 0,
            count: Int = output.size - offset,
        ) {
            if (!active) return
            for (i in 0 until count) {
                var sum = 0.0
                for (resonator in resonators) {
                    val y = resonator.coefficient * resonator.y1 - resonator.radius * resonator.radius * resonator.y2
                    resonator.y2 = resonator.y1
                    resonator.y1 = y
                    sum += y
                }
                output[offset + i] += (sum / resonators.size).toFloat()
            }
        }

        public fun stop() {
            active = false
            resonators = emptyList()
        }

        public companion object {
            /** Inharmonic partials of a church bell. */
            public fun bellModes(): List<Mode> =
                listOf(
                    Mode(0.5, 4.0, 0.6),
                    Mode(1.0, 3.0, 1.0),
                    Mode(1.19, 2.0, 0.7),
                    Mode(1.5, 1.6, 0.5),
                    Mode(2.0, 1.2, 0.8),
                    Mode(2.74, 0.8, 0.4),
                    Mode(3.36, 0.5, 0.3),
                    Mode(4.07, 0.35, 0.2),
                )

            /** Modes of a circular drum membrane (Bessel-function ratios). */
            public fun drumModes(): List<Mode> =
                listOf(
                    Mode(1.0, 0.45, 1.0),
                    Mode(1.59, 0.32, 0.7),
                    Mode(2.14, 0.24, 0.5),
                    Mode(2.30, 0.20, 0.45),
                    Mode(2.65, 0.16, 0.35),
                    Mode(2.92, 0.12, 0.3),
                    Mode(3.50, 0.09, 0.2),
                )

            /** Modes of a marimba bar. */
            public fun marimbaModes(): List<Mode> =
                listOf(
                    Mode(1.0, 1.1, 1.0),
                    Mode(3.92, 0.35, 0.45),
                    Mode(9.24, 0.12, 0.18),
                )
        }
    }

    /**
     * Formant voice synthesis: a glottal pulse train through three parallel
     * band-pass resonators tuned to vowel formants. Enough for creature
     * vocalisations, robot speech and UI blips with character.
     */
    public class FormantVoice(
        public val sampleRate: Int = 48000,
    ) {
        public data class Vowel(
            public val formantsHz: DoubleArray,
            public val bandwidthsHz: DoubleArray,
            public val gains: DoubleArray,
        ) {
            override fun equals(other: Any?): Boolean =
                other is Vowel &&
                    formantsHz.contentEquals(other.formantsHz) &&
                    bandwidthsHz.contentEquals(other.bandwidthsHz) &&
                    gains.contentEquals(other.gains)

            override fun hashCode(): Int {
                var result = formantsHz.contentHashCode()
                result = 31 * result + bandwidthsHz.contentHashCode()
                result = 31 * result + gains.contentHashCode()
                return result
            }
        }

        private class BandPass(
            frequencyHz: Double,
            bandwidthHz: Double,
            sampleRate: Int,
        ) {
            private val radius: Double = exp(-PI * bandwidthHz / sampleRate)
            private val coefficient: Double = 2.0 * radius * cos(2.0 * PI * frequencyHz / sampleRate)
            private var y1: Double = 0.0
            private var y2: Double = 0.0

            fun process(input: Double): Double {
                val y = input + coefficient * y1 - radius * radius * y2
                y2 = y1
                y1 = y
                return y * (1.0 - radius)
            }
        }

        private var filters: List<BandPass> = emptyList()
        private var gains: DoubleArray = DoubleArray(0)
        private var phase: Double = 0.0

        public var fundamentalHz: Double = 120.0
        public var breathiness: Double = 0.05
        public var active: Boolean = false
            private set

        public fun setVowel(vowel: Vowel) {
            filters =
                vowel.formantsHz.indices.map { i ->
                    BandPass(vowel.formantsHz[i], vowel.bandwidthsHz[i], sampleRate)
                }
            gains = vowel.gains.copyOf()
            active = true
        }

        /** Morphs between two vowels; [t] in [0, 1]. */
        public fun morphVowel(
            from: Vowel,
            to: Vowel,
            t: Double,
        ) {
            val clamped = t.coerceIn(0.0, 1.0)
            val count = min(from.formantsHz.size, to.formantsHz.size)
            setVowel(
                Vowel(
                    DoubleArray(count) { from.formantsHz[it] + (to.formantsHz[it] - from.formantsHz[it]) * clamped },
                    DoubleArray(count) { from.bandwidthsHz[it] + (to.bandwidthsHz[it] - from.bandwidthsHz[it]) * clamped },
                    DoubleArray(count) { from.gains[it] + (to.gains[it] - from.gains[it]) * clamped },
                ),
            )
        }

        public fun render(
            output: FloatArray,
            offset: Int = 0,
            count: Int = output.size - offset,
            seed: Long = 77L,
        ) {
            if (!active) return
            val noise = SeededNoise(seed)
            val phaseIncrement = fundamentalHz / sampleRate
            for (i in 0 until count) {
                phase += phaseIncrement
                if (phase >= 1.0) phase -= 1.0
                // Glottal-ish pulse: differentiated sawtooth softened by a
                // one-pole shape, plus breath noise.
                val pulse = if (phase < 0.5) sin(PI * phase * 2.0) else 0.0
                val excitation = pulse + breathiness * noise.nextFloat()
                var sum = 0.0
                for (index in filters.indices) {
                    sum += gains[index] * filters[index].process(excitation)
                }
                output[offset + i] += (sum * 0.5).toFloat()
            }
        }

        public fun stop() {
            active = false
        }

        public companion object {
            public val VOWEL_A: Vowel =
                Vowel(doubleArrayOf(730.0, 1090.0, 2440.0), doubleArrayOf(80.0, 90.0, 120.0), doubleArrayOf(1.0, 0.6, 0.3))
            public val VOWEL_E: Vowel =
                Vowel(doubleArrayOf(530.0, 1840.0, 2480.0), doubleArrayOf(70.0, 100.0, 120.0), doubleArrayOf(1.0, 0.5, 0.25))
            public val VOWEL_I: Vowel =
                Vowel(doubleArrayOf(270.0, 2290.0, 3010.0), doubleArrayOf(60.0, 110.0, 130.0), doubleArrayOf(1.0, 0.45, 0.2))
            public val VOWEL_O: Vowel =
                Vowel(doubleArrayOf(570.0, 840.0, 2410.0), doubleArrayOf(80.0, 90.0, 120.0), doubleArrayOf(1.0, 0.55, 0.25))
            public val VOWEL_U: Vowel =
                Vowel(doubleArrayOf(300.0, 870.0, 2240.0), doubleArrayOf(70.0, 90.0, 120.0), doubleArrayOf(1.0, 0.5, 0.2))
        }
    }

    /**
     * Wavetable oscillator with morphing between tables and band-limited
     * mip levels per octave, so high notes do not alias. Tables are generated
     * from harmonic recipes; morphing interpolates sample-wise.
     */
    public class WavetableOscillator(
        public val sampleRate: Int = 48000,
        public val tableSize: Int = 2048,
    ) {
        private val tables: MutableList<Array<FloatArray>> = mutableListOf()
        private var phase: Double = 0.0

        public var morphPosition: Double = 0.0

        init {
            require(tableSize >= 64 && (tableSize and (tableSize - 1)) == 0) { "tableSize must be a power of two >= 64" }
        }

        /** Adds a table from harmonic amplitudes (index 0 = fundamental). */
        public fun addHarmonicTable(harmonics: DoubleArray) {
            val mipLevels = 8
            val levels =
                Array(mipLevels) { level ->
                    val maxHarmonic = min(harmonics.size, tableSize / 2 shr level)
                    val table = FloatArray(tableSize)
                    for (i in 0 until tableSize) {
                        var sum = 0.0
                        for (harmonic in 0 until maxHarmonic) {
                            sum += harmonics[harmonic] * sin(2.0 * PI * (harmonic + 1) * i / tableSize)
                        }
                        table[i] = sum.toFloat()
                    }
                    val peak = table.maxOf { abs(it) }
                    if (peak > 0f) for (i in table.indices) table[i] /= peak
                    table
                }
            tables.add(levels)
        }

        public val tableCount: Int get() = tables.size

        public fun render(
            output: FloatArray,
            frequencyHz: Double,
            offset: Int = 0,
            count: Int = output.size - offset,
            gain: Float = 1f,
        ) {
            require(tables.isNotEmpty()) { "add at least one table first" }
            val mipLevel = mipLevelFor(frequencyHz)
            val position = morphPosition.coerceIn(0.0, (tables.size - 1).toDouble())
            val lowerTable = position.toInt()
            val upperTable = min(lowerTable + 1, tables.size - 1)
            val blend = (position - lowerTable).toFloat()
            val lower = tables[lowerTable][mipLevel]
            val upper = tables[upperTable][mipLevel]
            val increment = frequencyHz * tableSize / sampleRate
            for (i in 0 until count) {
                val index = phase.toInt() and (tableSize - 1)
                val fraction = (phase - phase.toInt()).toFloat()
                val nextIndex = (index + 1) and (tableSize - 1)
                val lowerSample = lower[index] + (lower[nextIndex] - lower[index]) * fraction
                val upperSample = upper[index] + (upper[nextIndex] - upper[index]) * fraction
                output[offset + i] += (lowerSample + (upperSample - lowerSample) * blend) * gain
                phase += increment
                if (phase >= tableSize) phase -= tableSize * (phase / tableSize).toInt()
            }
        }

        private fun mipLevelFor(frequencyHz: Double): Int {
            var level = 0
            var limit = sampleRate / 2.0 / (tableSize / 2)
            while (level < 7 && frequencyHz > limit) {
                level++
                limit *= 2.0
            }
            return level
        }

        public fun resetPhase() {
            phase = 0.0
        }
    }

    /**
     * Phase-vocoder time stretching and pitch shifting via STFT with phase
     * propagation. [timeStretch] renders [input] at a new duration without
     * changing pitch; [pitchShift] resamples the stretched result.
     */
    public class PhaseVocoder(
        public val frameSize: Int = 2048,
        public val hopSize: Int = 512,
    ) {
        init {
            require(frameSize >= 256 && (frameSize and (frameSize - 1)) == 0) { "frameSize must be a power of two >= 256" }
            require(hopSize in 1..frameSize / 2) { "hopSize out of range" }
        }

        private val window: DoubleArray =
            DoubleArray(frameSize) { 0.5 - 0.5 * cos(2.0 * PI * it / frameSize) }

        /** Stretches [input] by [factor] (>1 longer, <1 shorter), pitch preserved. */
        public fun timeStretch(
            input: FloatArray,
            factor: Double,
        ): FloatArray {
            require(factor > 0.0) { "factor must be positive" }
            if (input.size < frameSize) return input.copyOf()
            val frames = analyse(input)
            val outputFrames = maxOf(1, (frames.size * factor).toInt())
            val stretched = Array(outputFrames) { Array(frameSize / 2 + 1) { Complex(0.0, 0.0) } }
            val phaseAdvance = DoubleArray(frameSize / 2 + 1)
            for (bin in 0..frameSize / 2) {
                phaseAdvance[bin] = 2.0 * PI * hopSize * bin / frameSize
            }
            val accumulatedPhase = DoubleArray(frameSize / 2 + 1)
            for (bin in 0..frameSize / 2) accumulatedPhase[bin] = frames[0][bin].phase()
            for (frameIndex in 0 until outputFrames) {
                val sourcePosition = frameIndex / factor
                val lowerFrame = min(sourcePosition.toInt(), frames.size - 1)
                val upperFrame = min(lowerFrame + 1, frames.size - 1)
                val blend = sourcePosition - lowerFrame
                for (bin in 0..frameSize / 2) {
                    val lowerMagnitude = frames[lowerFrame][bin].magnitude()
                    val upperMagnitude = frames[upperFrame][bin].magnitude()
                    val magnitude = lowerMagnitude + (upperMagnitude - lowerMagnitude) * blend
                    if (frameIndex > 0) {
                        val phaseDifference =
                            wrapPhase(
                                frames[upperFrame][bin].phase() - frames[lowerFrame][bin].phase() - phaseAdvance[bin],
                            )
                        accumulatedPhase[bin] += phaseAdvance[bin] + phaseDifference
                    }
                    stretched[frameIndex][bin] =
                        Complex(magnitude * cos(accumulatedPhase[bin]), magnitude * sin(accumulatedPhase[bin]))
                }
            }
            return synthesise(stretched, (input.size * factor).toInt())
        }

        /** Shifts pitch by [semitones] keeping duration (stretch + resample). */
        public fun pitchShift(
            input: FloatArray,
            semitones: Double,
        ): FloatArray {
            val ratio = Math.pow(2.0, semitones / 12.0)
            val stretched = timeStretch(input, ratio)
            val out = FloatArray(input.size)
            for (i in out.indices) {
                val position = i * ratio
                val index = position.toInt()
                if (index >= stretched.size - 1) break
                val fraction = (position - index).toFloat()
                out[i] = stretched[index] + (stretched[index + 1] - stretched[index]) * fraction
            }
            return out
        }

        private class Complex(
            val real: Double,
            val imaginary: Double,
        ) {
            fun magnitude(): Double = sqrt(real * real + imaginary * imaginary)

            fun phase(): Double = kotlin.math.atan2(imaginary, real)
        }

        private fun analyse(input: FloatArray): Array<Array<Complex>> {
            val frameCount = maxOf(1, (input.size - frameSize) / hopSize + 1)
            return Array(frameCount) { frameIndex ->
                val real = DoubleArray(frameSize)
                val imaginary = DoubleArray(frameSize)
                val start = frameIndex * hopSize
                for (i in 0 until frameSize) {
                    val sample = if (start + i < input.size) input[start + i].toDouble() else 0.0
                    real[i] = sample * window[i]
                }
                fft(real, imaginary, inverse = false)
                Array(frameSize / 2 + 1) { bin -> Complex(real[bin], imaginary[bin]) }
            }
        }

        private fun synthesise(
            frames: Array<Array<Complex>>,
            expectedLength: Int,
        ): FloatArray {
            val outputLength = (frames.size - 1) * hopSize + frameSize
            val output = DoubleArray(outputLength)
            val windowSum = DoubleArray(outputLength)
            for ((frameIndex, frame) in frames.withIndex()) {
                val real = DoubleArray(frameSize)
                val imaginary = DoubleArray(frameSize)
                for (bin in 0..frameSize / 2) {
                    real[bin] = frame[bin].real
                    imaginary[bin] = frame[bin].imaginary
                    if (bin in 1 until frameSize / 2) {
                        real[frameSize - bin] = frame[bin].real
                        imaginary[frameSize - bin] = -frame[bin].imaginary
                    }
                }
                fft(real, imaginary, inverse = true)
                val start = frameIndex * hopSize
                for (i in 0 until frameSize) {
                    output[start + i] += real[i] * window[i]
                    windowSum[start + i] += window[i] * window[i]
                }
            }
            val result = FloatArray(expectedLength)
            for (i in 0 until min(expectedLength, outputLength)) {
                result[i] = if (windowSum[i] > 1e-9) (output[i] / windowSum[i]).toFloat() else 0f
            }
            return result
        }

        private fun wrapPhase(phase: Double): Double {
            var wrapped = phase
            while (wrapped > PI) wrapped -= 2.0 * PI
            while (wrapped <= -PI) wrapped += 2.0 * PI
            return wrapped
        }

        private fun fft(
            real: DoubleArray,
            imaginary: DoubleArray,
            inverse: Boolean,
        ) {
            val n = real.size
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while (j and bit != 0) {
                    j = j xor bit
                    bit = bit shr 1
                }
                j = j or bit
                if (i < j) {
                    val tempReal = real[i]
                    real[i] = real[j]
                    real[j] = tempReal
                    val tempImaginary = imaginary[i]
                    imaginary[i] = imaginary[j]
                    imaginary[j] = tempImaginary
                }
            }
            var length = 2
            while (length <= n) {
                val angle = (if (inverse) 2.0 else -2.0) * PI / length
                val wReal = cos(angle)
                val wImaginary = sin(angle)
                var i = 0
                while (i < n) {
                    var currentReal = 1.0
                    var currentImaginary = 0.0
                    for (k in 0 until length / 2) {
                        val evenIndex = i + k
                        val oddIndex = i + k + length / 2
                        val oddReal = real[oddIndex] * currentReal - imaginary[oddIndex] * currentImaginary
                        val oddImaginary = real[oddIndex] * currentImaginary + imaginary[oddIndex] * currentReal
                        real[oddIndex] = real[evenIndex] - oddReal
                        imaginary[oddIndex] = imaginary[evenIndex] - oddImaginary
                        real[evenIndex] += oddReal
                        imaginary[evenIndex] += oddImaginary
                        val nextReal = currentReal * wReal - currentImaginary * wImaginary
                        currentImaginary = currentReal * wImaginary + currentImaginary * wReal
                        currentReal = nextReal
                    }
                    i += length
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
    }

    /** Linkwitz-Riley 4th-order crossover pair (two cascaded Butterworth biquads). */
    public class LinkwitzRileyCrossover(
        sampleRate: Int = 48000,
        cutoffHz: Double = 1000.0,
    ) {
        private val lowPass1 = Biquad(BiquadType.LOWPASS, cutoffHz, sampleRate = sampleRate)
        private val lowPass2 = Biquad(BiquadType.LOWPASS, cutoffHz, sampleRate = sampleRate)
        private val highPass1 = Biquad(BiquadType.HIGHPASS, cutoffHz, sampleRate = sampleRate)
        private val highPass2 = Biquad(BiquadType.HIGHPASS, cutoffHz, sampleRate = sampleRate)

        /** Splits one sample into (low, high); low + high reconstructs the input in phase. */
        public fun process(input: Float): Pair<Float, Float> {
            val low = lowPass2.process(lowPass1.process(input))
            val high = highPass2.process(highPass1.process(input))
            return low to high
        }

        public fun reset() {
            lowPass1.reset()
            lowPass2.reset()
            highPass1.reset()
            highPass2.reset()
        }
    }
}
