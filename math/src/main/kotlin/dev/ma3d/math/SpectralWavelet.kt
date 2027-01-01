package dev.ma3d.math

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

// Spectral analysis beyond the power-of-two FFT in Signal.kt: arbitrary-size
// FFT (Bluestein chirp-z), Goertzel tone banks, Haar/Daubechies wavelet
// transforms with denoising, STFT with perfect-reconstruction overlap-add,
// Welch power spectral density and cepstral analysis.
//
// Audio and gameplay both consume this: tone detection for voice/UI, wavelet
// denoising for streamed heightfields and sensor-like inputs, STFT for
// spectrogram-driven effects, PSD for adaptive mixing decisions. All
// transforms are deterministic pure functions of their input.

/** Arbitrary-length FFT and single-frequency analysis. */
public object ArbitraryFft {
    /**
     * Forward FFT of any length. Power-of-two lengths delegate to [Fourier];
     * other lengths use Bluestein's chirp-z reduction to a power-of-two
     * convolution, O(n log n) instead of the O(n^2) DFT.
     */
    public fun fft(input: Array<Complex>): Array<Complex> {
        val n = input.size
        require(n > 0) { "fft input must not be empty" }
        if (Fourier.isPowerOfTwo(n)) return Fourier.fft(input)
        if (n == 1) return input.copyOf()
        val m = Fourier.nextPowerOfTwo(2 * n - 1)
        val a = Array(m) { Complex.ZERO }
        val b = Array(m) { Complex.ZERO }
        for (k in 0 until n) {
            val chirp = chirpFactor(k, n)
            a[k] = input[k] * chirp
            b[k] = chirp.conjugate()
            if (k > 0) b[m - k] = chirp.conjugate()
        }
        val fa = Fourier.fft(a)
        val fb = Fourier.fft(b)
        val convolution = Fourier.ifft(Array(m) { fa[it] * fb[it] })
        return Array(n) { k -> convolution[k] * chirpFactor(k, n) }
    }

    /** Inverse FFT of any length, scaled by 1/n. */
    public fun ifft(input: Array<Complex>): Array<Complex> {
        val n = input.size
        require(n > 0) { "ifft input must not be empty" }
        val conjugated = Array(n) { input[it].conjugate() }
        val transformed = fft(conjugated)
        return Array(n) { transformed[it].conjugate() / n.toDouble() }
    }

    public fun fftReal(samples: DoubleArray): Array<Complex> = fft(Array(samples.size) { Complex(samples[it], 0.0) })

    /** exp(-i*pi*k^2/n) with k^2 reduced mod 2n to keep the angle accurate. */
    private fun chirpFactor(
        k: Int,
        n: Int,
    ): Complex {
        val reduced = (k.toLong() * k) % (2L * n)
        val angle = -PI * reduced.toDouble() / n
        return Complex(cos(angle), sin(angle))
    }

    /**
     * Goertzel algorithm: magnitude (and phase) of one DFT bin in O(n) with
     * a single real recurrence — the right tool for detecting a handful of
     * known tones (DTMF-like UI sounds, voice activity pitch probes).
     */
    public fun goertzel(
        samples: DoubleArray,
        frequencyHz: Double,
        sampleRate: Double,
    ): Complex {
        require(samples.isNotEmpty()) { "goertzel input must not be empty" }
        require(sampleRate > 0.0 && frequencyHz >= 0.0) { "invalid frequency/sampleRate" }
        val omega = 2.0 * PI * frequencyHz / sampleRate
        val coeff = 2.0 * cos(omega)
        var s1 = 0.0
        var s2 = 0.0
        for (sample in samples) {
            val s = sample + coeff * s1 - s2
            s2 = s1
            s1 = s
        }
        // X = s1 - exp(-i*omega) * s2, phase-shifted to the DFT convention.
        val real = s1 - cos(omega) * s2
        val imag = sin(omega) * s2
        val n = samples.size
        val shift = omega * (n - 1)
        val rotated = Complex(real, imag) * Complex(cos(-shift), sin(-shift))
        return rotated
    }

    public fun goertzelMagnitude(
        samples: DoubleArray,
        frequencyHz: Double,
        sampleRate: Double,
    ): Double = goertzel(samples, frequencyHz, sampleRate).magnitude()

    /** Magnitudes at each requested frequency, in request order. */
    public fun toneBank(
        samples: DoubleArray,
        frequenciesHz: DoubleArray,
        sampleRate: Double,
    ): DoubleArray = DoubleArray(frequenciesHz.size) { goertzelMagnitude(samples, frequenciesHz[it], sampleRate) }

    /**
     * Autocorrelation for lags 0..maxLag via FFT (Wiener-Khinchin), biased
     * normalisation (divided by n). Lag 0 is the signal power.
     */
    public fun autocorrelation(
        samples: DoubleArray,
        maxLag: Int,
    ): DoubleArray {
        require(samples.isNotEmpty()) { "autocorrelation input must not be empty" }
        require(maxLag in 0 until samples.size) { "maxLag out of range" }
        val n = samples.size
        val size = Fourier.nextPowerOfTwo(2 * n)
        val padded = Array(size) { if (it < n) Complex(samples[it], 0.0) else Complex.ZERO }
        val spectrum = Fourier.fft(padded)
        val power = Array(size) { Complex(spectrum[it].magnitudeSquared(), 0.0) }
        val corr = Fourier.ifft(power)
        return DoubleArray(maxLag + 1) { corr[it].re / n }
    }

    /**
     * Real cepstrum: inverse FFT of log magnitude spectrum. Peaks at
     * quefrency = pitch period for voiced/harmonic signals.
     */
    public fun realCepstrum(samples: DoubleArray): DoubleArray {
        require(samples.size >= 2) { "cepstrum needs at least 2 samples" }
        val spectrum = fftReal(samples)
        val logMagnitude =
            Array(spectrum.size) {
                Complex(kotlin.math.ln(max(spectrum[it].magnitude(), 1e-12)), 0.0)
            }
        return ifft(logMagnitude).map { it.re }.toDoubleArray()
    }

    /** Dominant pitch period in samples from the cepstrum, or -1 if none. */
    public fun cepstralPitchPeriod(
        samples: DoubleArray,
        minPeriod: Int,
        maxPeriod: Int,
    ): Int {
        require(minPeriod >= 1 && maxPeriod > minPeriod) { "invalid period range" }
        val cepstrum = realCepstrum(samples)
        val hi = min(maxPeriod, cepstrum.size - 1)
        if (hi <= minPeriod) return -1
        var best = minPeriod
        for (i in minPeriod + 1..hi) {
            if (cepstrum[i] > cepstrum[best]) best = i
        }
        return if (cepstrum[best] > 0.0) best else -1
    }
}

/** Wavelet family for the discrete wavelet transform. */
public enum class WaveletKind {
    HAAR,
    DAUBECHIES4,
}

/**
 * Orthonormal DWT with periodic extension. Length must be a power of two;
 * [levels] decomposition steps produce [approximation] plus one detail band
 * per level (finest last in [DwtResult.details] order of extraction:
 * details[0] is the finest scale).
 */
public class DwtResult internal constructor(
    public val kind: WaveletKind,
    public val approximation: DoubleArray,
    public val details: List<DoubleArray>,
    public val originalLength: Int,
) {
    public val levels: Int get() = details.size

    /** Total energy; equals input energy for an orthonormal transform. */
    public fun energy(): Double = approximation.sumOf { it * it } + details.sumOf { band -> band.sumOf { it * it } }
}

public object Wavelet {
    private fun lowPass(kind: WaveletKind): DoubleArray =
        when (kind) {
            WaveletKind.HAAR -> doubleArrayOf(1.0 / sqrt(2.0), 1.0 / sqrt(2.0))
            WaveletKind.DAUBECHIES4 -> {
                val s3 = sqrt(3.0)
                val denom = 4.0 * sqrt(2.0)
                doubleArrayOf((1.0 + s3) / denom, (3.0 + s3) / denom, (3.0 - s3) / denom, (1.0 - s3) / denom)
            }
        }

    private fun highPass(kind: WaveletKind): DoubleArray {
        val low = lowPass(kind)
        // Quadrature mirror: g[k] = (-1)^k * h[L-1-k].
        return DoubleArray(low.size) { k ->
            val sign = if (k % 2 == 0) 1.0 else -1.0
            sign * low[low.size - 1 - k]
        }
    }

    public fun dwt(
        samples: DoubleArray,
        kind: WaveletKind,
        levels: Int,
    ): DwtResult {
        require(Fourier.isPowerOfTwo(samples.size)) { "dwt length must be a power of two" }
        require(levels >= 1) { "levels must be >= 1" }
        var current = samples.copyOf()
        val details = mutableListOf<DoubleArray>()
        repeat(levels) {
            require(current.size >= 2) { "too many levels for input length" }
            val (approx, detail) = decomposeStep(current, kind)
            details.add(detail)
            current = approx
        }
        return DwtResult(kind, current, details, samples.size)
    }

    public fun idwt(result: DwtResult): DoubleArray {
        var current = result.approximation
        for (level in result.details.indices.reversed()) {
            current = reconstructStep(current, result.details[level], result.kind)
        }
        return current
    }

    private fun decomposeStep(
        samples: DoubleArray,
        kind: WaveletKind,
    ): Pair<DoubleArray, DoubleArray> {
        val low = lowPass(kind)
        val high = highPass(kind)
        val n = samples.size
        val half = n / 2
        val approx = DoubleArray(half)
        val detail = DoubleArray(half)
        for (i in 0 until half) {
            var a = 0.0
            var d = 0.0
            for (k in low.indices) {
                val sample = samples[(2 * i + k) % n]
                a += low[k] * sample
                d += high[k] * sample
            }
            approx[i] = a
            detail[i] = d
        }
        return approx to detail
    }

    private fun reconstructStep(
        approx: DoubleArray,
        detail: DoubleArray,
        kind: WaveletKind,
    ): DoubleArray {
        val low = lowPass(kind)
        val high = highPass(kind)
        val half = approx.size
        val n = half * 2
        val out = DoubleArray(n)
        for (i in 0 until half) {
            for (k in low.indices) {
                out[(2 * i + k) % n] += low[k] * approx[i] + high[k] * detail[i]
            }
        }
        return out
    }

    /**
     * Wavelet denoising: soft-threshold detail coefficients at the universal
     * threshold sigma*sqrt(2 ln n), sigma estimated from the finest band's
     * median absolute deviation. Deterministic; keeps edges that a moving
     * average would smear.
     */
    public fun denoise(
        samples: DoubleArray,
        kind: WaveletKind,
        levels: Int,
        soft: Boolean = true,
    ): DoubleArray {
        val result = dwt(samples, kind, levels)
        val finest = result.details.first()
        val sigma = medianAbsoluteDeviation(finest) / 0.6745
        if (sigma == 0.0) return samples.copyOf()
        val threshold = sigma * sqrt(2.0 * kotlin.math.ln(samples.size.toDouble()))
        val cleaned =
            result.details.map { band ->
                DoubleArray(band.size) { i ->
                    val v = band[i]
                    when {
                        soft && v > threshold -> v - threshold
                        soft && v < -threshold -> v + threshold
                        soft -> 0.0
                        abs(v) > threshold -> v
                        else -> 0.0
                    }
                }
            }
        return idwt(DwtResult(kind, result.approximation, cleaned, result.originalLength))
    }

    public fun medianAbsoluteDeviation(values: DoubleArray): Double {
        if (values.isEmpty()) return 0.0
        val median = median(values)
        return median(DoubleArray(values.size) { abs(values[it] - median) })
    }

    public fun median(values: DoubleArray): Double {
        require(values.isNotEmpty()) { "median of empty input" }
        val sorted = values.sortedArray()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }
}

/** One STFT frame: complex spectrum of a windowed segment. */
public class StftFrame internal constructor(
    public val index: Int,
    public val startSample: Int,
    public val spectrum: Array<Complex>,
) {
    public fun magnitudes(): DoubleArray = DoubleArray(spectrum.size) { spectrum[it].magnitude() }

    public fun powerDb(): DoubleArray =
        DoubleArray(spectrum.size) {
            10.0 * log10(max(spectrum[it].magnitudeSquared(), 1e-24))
        }
}

/**
 * Short-time Fourier transform with Hann window and overlap-add inverse.
 * With hop = frameSize/4 (or /2) and no spectral modification, [istft]
 * reconstructs the input to numerical precision (COLA property).
 */
public class Stft(
    public val frameSize: Int,
    public val hopSize: Int = frameSize / 4,
) {
    init {
        require(Fourier.isPowerOfTwo(frameSize) && frameSize >= 8) { "frameSize must be a power of two >= 8" }
        require(hopSize in 1..frameSize) { "hopSize out of range" }
    }

    private val window: DoubleArray =
        DoubleArray(frameSize) {
            0.5 - 0.5 * cos(2.0 * PI * it / frameSize)
        }

    public fun frameCount(sampleCount: Int): Int =
        if (sampleCount <= 0) {
            0
        } else {
            1 + max(0, (sampleCount - frameSize + hopSize - 1) / hopSize) +
                if (sampleCount < frameSize) 0 else 0
        }

    public fun analyze(samples: DoubleArray): List<StftFrame> {
        if (samples.isEmpty()) return emptyList()
        val frames = mutableListOf<StftFrame>()
        var start = 0
        var index = 0
        while (true) {
            val segment =
                Array(frameSize) { i ->
                    val pos = start + i
                    val value = if (pos < samples.size) samples[pos] else 0.0
                    Complex(value * window[i], 0.0)
                }
            frames.add(StftFrame(index, start, Fourier.fft(segment)))
            if (start + frameSize >= samples.size) break
            start += hopSize
            index++
        }
        return frames
    }

    /** Overlap-add reconstruction; output length is [outputLength]. */
    public fun synthesize(
        frames: List<StftFrame>,
        outputLength: Int,
    ): DoubleArray {
        val out = DoubleArray(outputLength)
        val norm = DoubleArray(outputLength)
        for (frame in frames) {
            val time = Fourier.ifft(frame.spectrum)
            for (i in 0 until frameSize) {
                val pos = frame.startSample + i
                if (pos in 0 until outputLength) {
                    out[pos] += time[i].re * window[i]
                    norm[pos] += window[i] * window[i]
                }
            }
        }
        for (i in out.indices) {
            if (norm[i] > 1e-12) out[i] /= norm[i]
        }
        return out
    }

    /**
     * Spectral gate: attenuate bins whose magnitude is below [thresholdDb]
     * relative to the frame peak. Simple, deterministic noise reduction for
     * voice chat and recorded Foley.
     */
    public fun spectralGate(
        samples: DoubleArray,
        thresholdDb: Double,
        floorGain: Double = 0.05,
    ): DoubleArray {
        require(floorGain in 0.0..1.0) { "floorGain must be in [0,1]" }
        val frames = analyze(samples)
        val gated =
            frames.map { frame ->
                val peak = frame.spectrum.maxOf { it.magnitude() }
                if (peak == 0.0) {
                    frame
                } else {
                    val threshold = peak * Math.pow(10.0, thresholdDb / 20.0)
                    val spectrum =
                        Array(frame.spectrum.size) { i ->
                            val magnitude = frame.spectrum[i].magnitude()
                            if (magnitude >= threshold) frame.spectrum[i] else frame.spectrum[i] * floorGain
                        }
                    StftFrame(frame.index, frame.startSample, spectrum)
                }
            }
        return synthesize(gated, samples.size)
    }
}

/** Power spectral density and spectral shape descriptors. */
public object SpectralAnalysis {
    /**
     * Welch PSD estimate: averaged periodograms of Hann-windowed segments
     * with 50% overlap. Returns one-sided PSD (length segmentSize/2+1) in
     * power per Hz when [sampleRate] is given.
     */
    public fun welchPsd(
        samples: DoubleArray,
        segmentSize: Int,
        sampleRate: Double,
    ): DoubleArray {
        require(Fourier.isPowerOfTwo(segmentSize) && segmentSize >= 8) { "segmentSize must be a power of two >= 8" }
        require(samples.size >= segmentSize) { "not enough samples for one segment" }
        require(sampleRate > 0.0) { "sampleRate must be positive" }
        val window = DoubleArray(segmentSize) { 0.5 - 0.5 * cos(2.0 * PI * it / segmentSize) }
        val windowPower = window.sumOf { it * it }
        val hop = segmentSize / 2
        val bins = segmentSize / 2 + 1
        val accumulator = DoubleArray(bins)
        var segments = 0
        var start = 0
        while (start + segmentSize <= samples.size) {
            val segment = Array(segmentSize) { Complex(samples[start + it] * window[it], 0.0) }
            val spectrum = Fourier.fft(segment)
            for (bin in 0 until bins) {
                val scale = if (bin == 0 || bin == segmentSize / 2) 1.0 else 2.0
                accumulator[bin] += scale * spectrum[bin].magnitudeSquared() / (sampleRate * windowPower)
            }
            segments++
            start += hop
        }
        return DoubleArray(bins) { accumulator[it] / segments }
    }

    /** Frequency of PSD bin [bin]. */
    public fun binFrequency(
        bin: Int,
        segmentSize: Int,
        sampleRate: Double,
    ): Double = bin * sampleRate / segmentSize

    /** Spectral centroid (brightness) in Hz from a magnitude spectrum. */
    public fun centroid(
        magnitudes: DoubleArray,
        sampleRate: Double,
        fftSize: Int,
    ): Double {
        var weighted = 0.0
        var total = 0.0
        for (bin in magnitudes.indices) {
            weighted += binFrequency(bin, fftSize, sampleRate) * magnitudes[bin]
            total += magnitudes[bin]
        }
        return if (total == 0.0) 0.0 else weighted / total
    }

    /** Spectral flatness in [0,1]: 1 = white noise, near 0 = pure tone. */
    public fun flatness(magnitudes: DoubleArray): Double {
        require(magnitudes.isNotEmpty()) { "flatness of empty spectrum" }
        var logSum = 0.0
        var sum = 0.0
        for (m in magnitudes) {
            val v = max(m, 1e-24)
            logSum += kotlin.math.ln(v)
            sum += v
        }
        val geometric = kotlin.math.exp(logSum / magnitudes.size)
        val arithmetic = sum / magnitudes.size
        return if (arithmetic == 0.0) 0.0 else geometric / arithmetic
    }

    /** Frequency below which [fraction] of spectral energy lies. */
    public fun rolloff(
        magnitudes: DoubleArray,
        sampleRate: Double,
        fftSize: Int,
        fraction: Double = 0.85,
    ): Double {
        require(fraction in 0.0..1.0) { "fraction must be in [0,1]" }
        val total = magnitudes.sumOf { it * it }
        if (total == 0.0) return 0.0
        var cumulative = 0.0
        for (bin in magnitudes.indices) {
            cumulative += magnitudes[bin] * magnitudes[bin]
            if (cumulative >= fraction * total) return binFrequency(bin, fftSize, sampleRate)
        }
        return sampleRate / 2.0
    }

    /** Band energy fraction between two frequencies, from a magnitude spectrum. */
    public fun bandEnergyFraction(
        magnitudes: DoubleArray,
        sampleRate: Double,
        fftSize: Int,
        lowHz: Double,
        highHz: Double,
    ): Double {
        val total = magnitudes.sumOf { it * it }
        if (total == 0.0) return 0.0
        var band = 0.0
        for (bin in magnitudes.indices) {
            val freq = binFrequency(bin, fftSize, sampleRate)
            if (freq in lowHz..highHz) band += magnitudes[bin] * magnitudes[bin]
        }
        return band / total
    }
}
