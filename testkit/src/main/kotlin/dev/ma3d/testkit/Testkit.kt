package dev.ma3d.testkit

import dev.ma3d.math.Vec3
import dev.ma3d.render.FrameSubmission
import dev.ma3d.render.RenderBackend
import kotlin.math.abs

/** Clock contract for code under test: time only moves when the test says so. */
public interface TestClock {
    public val nowSeconds: Double

    public fun advance(seconds: Double)
}

/** Manual clock starting at [startSeconds]; never reads wall time. */
public class ManualClock(
    startSeconds: Double = 0.0,
) : TestClock {
    override var nowSeconds: Double = startSeconds
        private set

    public var advanceCount: Int = 0
        private set

    override fun advance(seconds: Double) {
        require(seconds >= 0.0) { "ManualClock cannot go backwards" }
        nowSeconds += seconds
        advanceCount++
    }

    public fun reset(toSeconds: Double = 0.0) {
        nowSeconds = toSeconds
        advanceCount = 0
    }
}

/**
 * Deterministic seeded RNG (SplitMix64). Same seed, same sequence, on every
 * platform: all arithmetic is on 64-bit integers with defined overflow.
 * Independent named streams are derived by hashing (seed, stream name), so
 * adding a draw in one system does not perturb another system's sequence.
 */
public class SeededRng(
    public val seed: Long,
) {
    private var state: Long = seed

    public fun nextLong(): Long {
        state += GOLDEN_GAMMA
        var z = state
        z = (z xor (z ushr 30)) * MIX_A
        z = (z xor (z ushr 27)) * MIX_B
        return z xor (z ushr 31)
    }

    /** Uniform int in [0, bound). */
    public fun nextInt(bound: Int): Int {
        require(bound > 0) { "bound must be positive" }
        val mask = (bound - 1).takeHighestOneBit()
        while (true) {
            val candidate = (nextLong() ushr 33).toInt() and (mask * 2 - 1).coerceAtLeast(1)
            if (candidate < bound) return candidate
        }
    }

    /** Uniform int in [min, max] inclusive. */
    public fun nextIntIn(
        min: Int,
        max: Int,
    ): Int {
        require(max >= min) { "max must be >= min" }
        return min + nextInt(max - min + 1)
    }

    /** Uniform double in [0, 1) with 53 bits of precision. */
    public fun nextDouble(): Double = (nextLong() ushr 11).toDouble() / (1L shl 53).toDouble()

    /** Uniform float in [0, 1). */
    public fun nextFloat(): Float = nextDouble().toFloat()

    public fun nextBoolean(): Boolean = (nextLong() and 1L) == 1L

    public fun nextVec3(
        min: Float = -1f,
        max: Float = 1f,
    ): Vec3 {
        require(max >= min) { "max must be >= min" }
        val span = max - min
        return Vec3(
            min + nextFloat() * span,
            min + nextFloat() * span,
            min + nextFloat() * span,
        )
    }

    /** Derives an independent stream; the parent sequence is not advanced. */
    public fun stream(name: String): SeededRng {
        var hash = seed xor STREAM_SALT
        for (byte in name.encodeToByteArray()) {
            hash = hash xor (byte.toInt() and 0xFF).toLong()
            hash *= FNV_PRIME
        }
        return SeededRng(hash)
    }

    /** A fresh RNG with the original seed, replaying the same sequence. */
    public fun fork(): SeededRng = SeededRng(seed)

    public companion object {
        private const val GOLDEN_GAMMA: Long = -7046029254386353131L
        private const val MIX_A: Long = -4658895280553007687L
        private const val MIX_B: Long = -7723592293110705685L
        private const val STREAM_SALT: Long = 0x4D413344L
        private const val FNV_PRIME: Long = 1099511628211L
    }
}

/**
 * Fake render backend for tests that only need submission counts and the last
 * frame, without retaining every frame like the recording headless renderer.
 */
public class FakeRenderBackend : RenderBackend {
    override val name: String = "fake"

    public var submitCount: Int = 0
        private set

    public var totalDraws: Int = 0
        private set

    public var lastFrameIndex: Long = -1L
        private set

    override fun submit(frame: FrameSubmission) {
        submitCount++
        totalDraws += frame.drawList.size
        lastFrameIndex = frame.frameIndex
    }

    public fun reset() {
        submitCount = 0
        totalDraws = 0
        lastFrameIndex = -1L
    }
}

/** Epsilon assertions for math-heavy tests. Throws AssertionError on mismatch. */
public object ApproxAssert {
    public fun assertClose(
        expected: Float,
        actual: Float,
        epsilon: Float = 1e-5f,
        label: String = "value",
    ) {
        if (abs(expected - actual) > epsilon) {
            throw AssertionError("$label: expected $expected, got $actual (epsilon $epsilon)")
        }
    }

    public fun assertClose(
        expected: Vec3,
        actual: Vec3,
        epsilon: Float = 1e-5f,
        label: String = "vec3",
    ) {
        assertClose(expected.x, actual.x, epsilon, "$label.x")
        assertClose(expected.y, actual.y, epsilon, "$label.y")
        assertClose(expected.z, actual.z, epsilon, "$label.z")
    }

    public fun assertClose(
        expected: Double,
        actual: Double,
        epsilon: Double = 1e-9,
        label: String = "value",
    ) {
        if (abs(expected - actual) > epsilon) {
            throw AssertionError("$label: expected $expected, got $actual (epsilon $epsilon)")
        }
    }
}
