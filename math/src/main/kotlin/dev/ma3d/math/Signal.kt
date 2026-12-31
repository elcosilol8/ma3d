package dev.ma3d.math

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Complex number with the usual arithmetic and elementary functions. */
public data class Complex(
    public val re: Double,
    public val im: Double,
) {
    public operator fun plus(other: Complex): Complex = Complex(re + other.re, im + other.im)

    public operator fun minus(other: Complex): Complex = Complex(re - other.re, im - other.im)

    public operator fun times(other: Complex): Complex = Complex(re * other.re - im * other.im, re * other.im + im * other.re)

    public operator fun times(scale: Double): Complex = Complex(re * scale, im * scale)

    public operator fun div(scale: Double): Complex = Complex(re / scale, im / scale)

    public operator fun div(other: Complex): Complex {
        val denom = other.re * other.re + other.im * other.im
        require(denom != 0.0) { "complex division by zero" }
        return Complex(
            (re * other.re + im * other.im) / denom,
            (im * other.re - re * other.im) / denom,
        )
    }

    public operator fun unaryMinus(): Complex = Complex(-re, -im)

    public fun conjugate(): Complex = Complex(re, -im)

    public fun magnitude(): Double = sqrt(re * re + im * im)

    public fun magnitudeSquared(): Double = re * re + im * im

    public fun phase(): Double = atan2(im, re)

    public fun exp(): Complex {
        val scale = exp(re)
        return Complex(scale * cos(im), scale * sin(im))
    }

    public fun log(): Complex = Complex(ln(magnitude()), phase())

    public fun sqrt(): Complex {
        val r = magnitude()
        val real = sqrt((r + re) / 2.0)
        val imag = sqrt((r - re) / 2.0)
        return Complex(real, if (im < 0.0) -imag else imag)
    }

    public fun pow(exponent: Double): Complex = (log() * exponent).exp()

    public fun powInt(n: Int): Complex {
        if (n == 0) return ONE
        if (n < 0) return ONE / powInt(-n)
        var result = ONE
        var base = this
        var e = n
        while (e > 0) {
            if (e and 1 == 1) result *= base
            base *= base
            e = e shr 1
        }
        return result
    }

    public fun reciprocal(): Complex = ONE / this

    public companion object {
        public val ZERO: Complex = Complex(0.0, 0.0)
        public val ONE: Complex = Complex(1.0, 0.0)
        public val I: Complex = Complex(0.0, 1.0)

        public fun polar(
            magnitude: Double,
            phase: Double,
        ): Complex = Complex(magnitude * cos(phase), magnitude * sin(phase))

        public fun fromReal(value: Double): Complex = Complex(value, 0.0)
    }
}

/** Fourier transforms: iterative radix-2 FFT, direct DFT, DCT-II/III, windows. */
public object Fourier {
    public fun isPowerOfTwo(n: Int): Boolean = n > 0 && (n and (n - 1)) == 0

    public fun nextPowerOfTwo(n: Int): Int {
        require(n >= 1) { "n must be >= 1" }
        var result = 1
        while (result < n) result = result shl 1
        return result
    }

    /** In-place-style FFT returning a new array. Size must be a power of two. */
    public fun fft(input: Array<Complex>): Array<Complex> {
        val n = input.size
        require(isPowerOfTwo(n)) { "FFT size must be a power of two, got $n" }
        val a = input.copyOf()
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                val tmp = a[i]
                a[i] = a[j]
                a[j] = tmp
            }
        }
        var length = 2
        while (length <= n) {
            val angle = -2.0 * PI / length
            val wLength = Complex(cos(angle), sin(angle))
            for (i in 0 until n step length) {
                var w = Complex.ONE
                for (k in 0 until length / 2) {
                    val u = a[i + k]
                    val v = a[i + k + length / 2] * w
                    a[i + k] = u + v
                    a[i + k + length / 2] = u - v
                    w *= wLength
                }
            }
            length = length shl 1
        }
        return a
    }

    public fun ifft(input: Array<Complex>): Array<Complex> {
        val n = input.size
        val conjugated = Array(n) { input[it].conjugate() }
        val transformed = fft(conjugated)
        return Array(n) { transformed[it].conjugate() / n.toDouble() }
    }

    public fun fftReal(samples: DoubleArray): Array<Complex> = fft(Array(samples.size) { Complex(samples[it], 0.0) })

    /** Direct O(n^2) DFT for arbitrary sizes (reference implementation). */
    public fun dft(input: Array<Complex>): Array<Complex> {
        val n = input.size
        return Array(n) { k ->
            var sum = Complex.ZERO
            for (t in 0 until n) {
                val angle = -2.0 * PI * k * t / n
                sum += input[t] * Complex(cos(angle), sin(angle))
            }
            sum
        }
    }

    /** Magnitude spectrum of a real signal, normalized by length. */
    public fun magnitudeSpectrum(samples: DoubleArray): DoubleArray {
        val spectrum = fftReal(samples)
        return DoubleArray(samples.size) { spectrum[it].magnitude() / samples.size }
    }

    public fun powerSpectrum(samples: DoubleArray): DoubleArray {
        val spectrum = fftReal(samples)
        return DoubleArray(samples.size) { spectrum[it].magnitudeSquared() / (samples.size * samples.size) }
    }

    /** Frequency in Hz of FFT bin [index] for a sample rate. */
    public fun binFrequency(
        index: Int,
        size: Int,
        sampleRate: Double,
    ): Double = if (index <= size / 2) index * sampleRate / size else (index - size) * sampleRate / size

    /** Dominant frequency (largest magnitude bin, DC excluded optionally). */
    public fun dominantFrequency(
        samples: DoubleArray,
        sampleRate: Double,
        excludeDc: Boolean = true,
    ): Double {
        val magnitudes = magnitudeSpectrum(samples)
        var bestIndex = if (excludeDc) 1 else 0
        for (i in bestIndex until samples.size / 2) {
            if (magnitudes[i] > magnitudes[bestIndex]) bestIndex = i
        }
        return binFrequency(bestIndex, samples.size, sampleRate)
    }

    /** DCT-II (unnormalized). */
    public fun dct2(input: DoubleArray): DoubleArray {
        val n = input.size
        return DoubleArray(n) { k ->
            var sum = 0.0
            for (t in 0 until n) {
                sum += input[t] * cos(PI / n * (t + 0.5) * k)
            }
            sum
        }
    }

    /** DCT-III, the inverse of [dct2] up to the 2/n scale applied here. */
    public fun dct3(input: DoubleArray): DoubleArray {
        val n = input.size
        return DoubleArray(n) { t ->
            var sum = input[0] / 2.0
            for (k in 1 until n) {
                sum += input[k] * cos(PI / n * (t + 0.5) * k)
            }
            sum * 2.0 / n
        }
    }

    /** Linear convolution via FFT with zero padding. */
    public fun convolve(
        a: DoubleArray,
        b: DoubleArray,
    ): DoubleArray {
        if (a.isEmpty() || b.isEmpty()) return DoubleArray(0)
        val size = nextPowerOfTwo(a.size + b.size - 1)
        val fa = fft(Array(size) { Complex(if (it < a.size) a[it] else 0.0, 0.0) })
        val fb = fft(Array(size) { Complex(if (it < b.size) b[it] else 0.0, 0.0) })
        val product = Array(size) { fa[it] * fb[it] }
        val result = ifft(product)
        return DoubleArray(a.size + b.size - 1) { result[it].re }
    }

    /** Direct convolution (reference, no size restriction). */
    public fun convolveDirect(
        a: DoubleArray,
        b: DoubleArray,
    ): DoubleArray {
        if (a.isEmpty() || b.isEmpty()) return DoubleArray(0)
        val result = DoubleArray(a.size + b.size - 1)
        for (i in a.indices) {
            for (j in b.indices) {
                result[i + j] += a[i] * b[j]
            }
        }
        return result
    }

    public fun crossCorrelate(
        a: DoubleArray,
        b: DoubleArray,
    ): DoubleArray {
        val reversed = DoubleArray(b.size) { b[b.size - 1 - it] }
        return convolve(a, reversed)
    }
}

public enum class WindowKind { RECTANGULAR, HANN, HAMMING, BLACKMAN, BARTLETT, KAISER }

/** Window functions for spectral analysis and FIR design. */
public object Windows {
    public fun coefficients(
        kind: WindowKind,
        size: Int,
        kaiserBeta: Double = 8.6,
    ): DoubleArray {
        require(size >= 1) { "window size must be >= 1" }
        if (size == 1) return doubleArrayOf(1.0)
        return DoubleArray(size) { n ->
            val fraction = n.toDouble() / (size - 1)
            when (kind) {
                WindowKind.RECTANGULAR -> 1.0
                WindowKind.HANN -> 0.5 * (1.0 - cos(2.0 * PI * fraction))
                WindowKind.HAMMING -> 0.54 - 0.46 * cos(2.0 * PI * fraction)
                WindowKind.BLACKMAN ->
                    0.42 - 0.5 * cos(2.0 * PI * fraction) + 0.08 * cos(4.0 * PI * fraction)
                WindowKind.BARTLETT -> 1.0 - abs(2.0 * fraction - 1.0)
                WindowKind.KAISER -> {
                    val r = 2.0 * fraction - 1.0
                    besselI0(kaiserBeta * sqrt(maxOf(0.0, 1.0 - r * r))) / besselI0(kaiserBeta)
                }
            }
        }
    }

    public fun apply(
        kind: WindowKind,
        samples: DoubleArray,
    ): DoubleArray {
        val window = coefficients(kind, samples.size)
        return DoubleArray(samples.size) { samples[it] * window[it] }
    }

    /** Modified Bessel function of the first kind, order 0 (series). */
    public fun besselI0(x: Double): Double {
        var sum = 1.0
        var term = 1.0
        val quarter = x * x / 4.0
        for (k in 1..50) {
            term *= quarter / (k.toDouble() * k)
            sum += term
            if (term < 1e-15 * sum) break
        }
        return sum
    }
}

/** Stateful one-pole / biquad filters and FIR filtering. */
public class OnePoleLowPass(
    public val coefficient: Double,
) {
    private var state: Double = 0.0

    init {
        require(coefficient in 0.0..1.0) { "coefficient must be in [0, 1]" }
    }

    public fun process(input: Double): Double {
        state += coefficient * (input - state)
        return state
    }

    public fun reset(value: Double = 0.0) {
        state = value
    }

    public companion object {
        public fun fromCutoff(
            cutoffHz: Double,
            sampleRate: Double,
        ): OnePoleLowPass {
            require(cutoffHz > 0.0 && sampleRate > 0.0) { "cutoff and sample rate must be positive" }
            val rc = 1.0 / (2.0 * PI * cutoffHz)
            val dt = 1.0 / sampleRate
            return OnePoleLowPass(dt / (rc + dt))
        }
    }
}

public enum class BiquadKind { LOW_PASS, HIGH_PASS, BAND_PASS, NOTCH, PEAKING, LOW_SHELF, HIGH_SHELF }

/** RBJ audio EQ cookbook biquad. */
public class Biquad(
    public val b0: Double,
    public val b1: Double,
    public val b2: Double,
    public val a1: Double,
    public val a2: Double,
) {
    private var x1: Double = 0.0
    private var x2: Double = 0.0
    private var y1: Double = 0.0
    private var y2: Double = 0.0

    public fun process(input: Double): Double {
        val output = b0 * input + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2 = x1
        x1 = input
        y2 = y1
        y1 = output
        return output
    }

    public fun processBlock(samples: DoubleArray): DoubleArray = DoubleArray(samples.size) { process(samples[it]) }

    public fun reset() {
        x1 = 0.0
        x2 = 0.0
        y1 = 0.0
        y2 = 0.0
    }

    /** Magnitude response at a frequency, in linear gain. */
    public fun magnitudeAt(
        frequencyHz: Double,
        sampleRate: Double,
    ): Double {
        val omega = 2.0 * PI * frequencyHz / sampleRate
        val cosW = cos(omega)
        val cos2W = cos(2.0 * omega)
        val sinW = sin(omega)
        val sin2W = sin(2.0 * omega)
        val numRe = b0 + b1 * cosW + b2 * cos2W
        val numIm = -(b1 * sinW + b2 * sin2W)
        val denRe = 1.0 + a1 * cosW + a2 * cos2W
        val denIm = -(a1 * sinW + a2 * sin2W)
        return sqrt(numRe * numRe + numIm * numIm) / sqrt(denRe * denRe + denIm * denIm)
    }

    public companion object {
        public fun design(
            kind: BiquadKind,
            frequencyHz: Double,
            sampleRate: Double,
            q: Double = 0.7071067811865476,
            gainDb: Double = 0.0,
        ): Biquad {
            require(frequencyHz > 0.0 && frequencyHz < sampleRate / 2.0) {
                "frequency must be in (0, Nyquist)"
            }
            require(q > 0.0) { "Q must be positive" }
            val omega = 2.0 * PI * frequencyHz / sampleRate
            val cosW = cos(omega)
            val alpha = sin(omega) / (2.0 * q)
            val bigA = 10.0.pow(gainDb / 40.0)
            var b0 = 0.0
            var b1 = 0.0
            var b2 = 0.0
            var a0 = 1.0
            var a1 = 0.0
            var a2 = 0.0
            when (kind) {
                BiquadKind.LOW_PASS -> {
                    b0 = (1.0 - cosW) / 2.0
                    b1 = 1.0 - cosW
                    b2 = (1.0 - cosW) / 2.0
                    a0 = 1.0 + alpha
                    a1 = -2.0 * cosW
                    a2 = 1.0 - alpha
                }
                BiquadKind.HIGH_PASS -> {
                    b0 = (1.0 + cosW) / 2.0
                    b1 = -(1.0 + cosW)
                    b2 = (1.0 + cosW) / 2.0
                    a0 = 1.0 + alpha
                    a1 = -2.0 * cosW
                    a2 = 1.0 - alpha
                }
                BiquadKind.BAND_PASS -> {
                    b0 = alpha
                    b1 = 0.0
                    b2 = -alpha
                    a0 = 1.0 + alpha
                    a1 = -2.0 * cosW
                    a2 = 1.0 - alpha
                }
                BiquadKind.NOTCH -> {
                    b0 = 1.0
                    b1 = -2.0 * cosW
                    b2 = 1.0
                    a0 = 1.0 + alpha
                    a1 = -2.0 * cosW
                    a2 = 1.0 - alpha
                }
                BiquadKind.PEAKING -> {
                    b0 = 1.0 + alpha * bigA
                    b1 = -2.0 * cosW
                    b2 = 1.0 - alpha * bigA
                    a0 = 1.0 + alpha / bigA
                    a1 = -2.0 * cosW
                    a2 = 1.0 - alpha / bigA
                }
                BiquadKind.LOW_SHELF -> {
                    val sqrtA = sqrt(bigA)
                    b0 = bigA * ((bigA + 1.0) - (bigA - 1.0) * cosW + 2.0 * sqrtA * alpha)
                    b1 = 2.0 * bigA * ((bigA - 1.0) - (bigA + 1.0) * cosW)
                    b2 = bigA * ((bigA + 1.0) - (bigA - 1.0) * cosW - 2.0 * sqrtA * alpha)
                    a0 = (bigA + 1.0) + (bigA - 1.0) * cosW + 2.0 * sqrtA * alpha
                    a1 = -2.0 * ((bigA - 1.0) + (bigA + 1.0) * cosW)
                    a2 = (bigA + 1.0) + (bigA - 1.0) * cosW - 2.0 * sqrtA * alpha
                }
                BiquadKind.HIGH_SHELF -> {
                    val sqrtA = sqrt(bigA)
                    b0 = bigA * ((bigA + 1.0) + (bigA - 1.0) * cosW + 2.0 * sqrtA * alpha)
                    b1 = -2.0 * bigA * ((bigA - 1.0) + (bigA + 1.0) * cosW)
                    b2 = bigA * ((bigA + 1.0) + (bigA - 1.0) * cosW - 2.0 * sqrtA * alpha)
                    a0 = (bigA + 1.0) - (bigA - 1.0) * cosW + 2.0 * sqrtA * alpha
                    a1 = 2.0 * ((bigA - 1.0) - (bigA + 1.0) * cosW)
                    a2 = (bigA + 1.0) - (bigA - 1.0) * cosW - 2.0 * sqrtA * alpha
                }
            }
            return Biquad(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
        }
    }
}

/** FIR design (windowed sinc) and application, plus simple smoothing filters. */
public object FirFilter {
    public fun lowPass(
        cutoffHz: Double,
        sampleRate: Double,
        taps: Int,
        window: WindowKind = WindowKind.HANN,
    ): DoubleArray {
        require(taps >= 3 && taps % 2 == 1) { "taps must be odd and >= 3" }
        require(cutoffHz > 0.0 && cutoffHz < sampleRate / 2.0) { "cutoff must be in (0, Nyquist)" }
        val fc = cutoffHz / sampleRate
        val mid = (taps - 1) / 2
        val windowCoeffs = Windows.coefficients(window, taps)
        val result =
            DoubleArray(taps) { n ->
                val m = n - mid
                val sinc = if (m == 0) 2.0 * fc else sin(2.0 * PI * fc * m) / (PI * m)
                sinc * windowCoeffs[n]
            }
        val sum = result.sum()
        for (i in result.indices) result[i] /= sum
        return result
    }

    public fun highPass(
        cutoffHz: Double,
        sampleRate: Double,
        taps: Int,
    ): DoubleArray {
        val low = lowPass(cutoffHz, sampleRate, taps)
        val mid = (taps - 1) / 2
        return DoubleArray(taps) { if (it == mid) 1.0 - low[it] else -low[it] }
    }

    public fun apply(
        coefficients: DoubleArray,
        samples: DoubleArray,
    ): DoubleArray {
        val result = DoubleArray(samples.size)
        for (n in samples.indices) {
            var sum = 0.0
            for (k in coefficients.indices) {
                val index = n - k
                if (index >= 0) sum += coefficients[k] * samples[index]
            }
            result[n] = sum
        }
        return result
    }

    public fun movingAverage(
        samples: DoubleArray,
        windowSize: Int,
    ): DoubleArray {
        require(windowSize >= 1) { "windowSize must be >= 1" }
        val result = DoubleArray(samples.size)
        var sum = 0.0
        for (i in samples.indices) {
            sum += samples[i]
            if (i >= windowSize) sum -= samples[i - windowSize]
            val count = minOf(i + 1, windowSize)
            result[i] = sum / count
        }
        return result
    }

    public fun medianFilter(
        samples: DoubleArray,
        windowSize: Int,
    ): DoubleArray {
        require(windowSize >= 1 && windowSize % 2 == 1) { "windowSize must be odd" }
        val half = windowSize / 2
        return DoubleArray(samples.size) { i ->
            val window =
                DoubleArray(windowSize) { k ->
                    samples[(i + k - half).coerceIn(0, samples.size - 1)]
                }
            window.sort()
            window[half]
        }
    }

    /** Savitzky-Golay smoothing coefficients (quadratic, window 5 or 7). */
    public fun savitzkyGolay(
        samples: DoubleArray,
        windowSize: Int = 5,
    ): DoubleArray {
        val coefficients =
            when (windowSize) {
                5 -> doubleArrayOf(-3.0, 12.0, 17.0, 12.0, -3.0).map { it / 35.0 }.toDoubleArray()
                7 -> doubleArrayOf(-2.0, 3.0, 6.0, 7.0, 6.0, 3.0, -2.0).map { it / 21.0 }.toDoubleArray()
                else -> throw IllegalArgumentException("savitzkyGolay supports window 5 or 7")
            }
        val half = windowSize / 2
        return DoubleArray(samples.size) { i ->
            var sum = 0.0
            for (k in coefficients.indices) {
                sum += coefficients[k] * samples[(i + k - half).coerceIn(0, samples.size - 1)]
            }
            sum
        }
    }
}
