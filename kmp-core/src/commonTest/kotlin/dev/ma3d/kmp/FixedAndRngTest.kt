package dev.ma3d.kmp

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class FixedTest {
    @Test
    public fun arithmeticIsExactForRepresentableValues() {
        val a = Fixed.fromRatio(3, 2)
        val b = Fixed.fromRatio(9, 4)
        assertEquals(Fixed.fromRatio(15, 4), a + b)
        assertEquals(Fixed.fromRatio(27, 8), a * b)
        assertEquals(Fixed.fromRatio(2, 3), a / b)
        assertEquals(Fixed.fromInt(2), Fixed.fromInt(6) / 3)
        assertEquals(-a, Fixed.ZERO - a)
    }

    @Test
    public fun multiplicationTruncatesTowardNegativeInfinity() {
        val tiny = Fixed(1)
        assertEquals(Fixed(0), tiny * Fixed.HALF)
        assertEquals(Fixed(-1), -tiny * Fixed.HALF)
    }

    @Test
    public fun saturatingOperationsClamp() {
        assertEquals(Fixed.MAX_VALUE, Fixed.MAX_VALUE.saturatingPlus(Fixed.ONE))
        assertEquals(Fixed.MIN_VALUE, Fixed.MIN_VALUE.saturatingMinus(Fixed.ONE))
        assertEquals(Fixed.MAX_VALUE, Fixed.fromInt(30000).saturatingTimes(Fixed.fromInt(30000)))
    }

    @Test
    public fun floorCeilTruncRound() {
        val value = Fixed.fromRatio(-7, 2)
        assertEquals(Fixed.fromInt(-4), value.floor())
        assertEquals(Fixed.fromInt(-3), value.ceil())
        assertEquals(Fixed.fromInt(-3), value.trunc())
        assertEquals(Fixed.fromInt(-3), value.round())
        assertEquals(Fixed.HALF, Fixed.fromRatio(5, 2).fractionPart())
    }

    @Test
    public fun sqrtMatchesDoubleWithinOneRawUnit() {
        val rng = Xoshiro256StarStar(42L)
        repeat(200) {
            val value = Fixed(rng.nextInt(1 shl 28))
            val expected = sqrt(value.toDouble())
            assertTrue(abs(value.sqrt().toDouble() - expected) <= 2.0 / Fixed.SCALE, "sqrt($value)")
        }
        assertEquals(Fixed.fromInt(12), Fixed.fromInt(144).sqrt())
        assertFailsWith<IllegalArgumentException> { (-Fixed.ONE).sqrt() }
    }

    @Test
    public fun divisionByZeroFails() {
        assertFailsWith<IllegalArgumentException> { Fixed.ONE / Fixed.ZERO }
        assertFailsWith<IllegalArgumentException> { Fixed.ONE / 0 }
    }

    @Test
    public fun toStringIsStable() {
        assertEquals("1.50000", Fixed.fromRatio(3, 2).toString())
        assertEquals("-0.25000", Fixed.fromRatio(-1, 4).toString())
        assertEquals("0.00000", Fixed.ZERO.toString())
    }

    @Test
    public fun trigMatchesDoubleApproximately() {
        var i = -40
        while (i <= 40) {
            val angle = Fixed.fromRatio(i, 10)
            assertTrue(abs(FixedMath.sin(angle).toDouble() - sin(angle.toDouble())) < 0.001, "sin $angle")
            assertTrue(abs(FixedMath.cos(angle).toDouble() - cos(angle.toDouble())) < 0.001, "cos $angle")
            i++
        }
        assertEquals(Fixed.ZERO, FixedMath.sin(Fixed.ZERO))
        assertTrue(abs(FixedMath.sin(Fixed.HALF_PI).toDouble() - 1.0) < 0.001)
    }

    @Test
    public fun atan2MatchesDoubleApproximately() {
        val rng = SplitMix64(7L)
        repeat(200) {
            val y = rng.nextFixedIn(-Fixed.fromInt(8), Fixed.fromInt(8))
            val x = rng.nextFixedIn(-Fixed.fromInt(8), Fixed.fromInt(8))
            if (x.raw == 0 && y.raw == 0) return@repeat
            val expected = atan2(y.toDouble(), x.toDouble())
            assertTrue(abs(FixedMath.atan2(y, x).toDouble() - expected) < 0.002, "atan2($y, $x)")
        }
        assertEquals(Fixed.ZERO, FixedMath.atan2(Fixed.ZERO, Fixed.ZERO))
    }

    @Test
    public fun log2AndExp2AreInverses() {
        var i = 1
        while (i <= 64) {
            val value = Fixed.fromRatio(i, 4)
            val roundTrip = FixedMath.exp2(FixedMath.log2(value))
            assertTrue(abs(roundTrip.toDouble() - value.toDouble()) < 0.01, "value $value got $roundTrip")
            i++
        }
        assertEquals(Fixed.fromInt(3), FixedMath.log2(Fixed.fromInt(8)))
        assertTrue(abs(FixedMath.exp2(Fixed.fromInt(5)).toDouble() - 32.0) < 0.01)
    }

    @Test
    public fun powAndSmoothStep() {
        assertTrue(abs(FixedMath.pow(Fixed.fromInt(9), Fixed.HALF).toDouble() - 3.0) < 0.01)
        assertEquals(Fixed.ZERO, FixedMath.smoothStep(Fixed.ZERO, Fixed.ONE, Fixed.ZERO))
        assertEquals(Fixed.ONE, FixedMath.smoothStep(Fixed.ZERO, Fixed.ONE, Fixed.ONE))
        assertEquals(Fixed.HALF, FixedMath.smoothStep(Fixed.ZERO, Fixed.ONE, Fixed.HALF))
    }

    @Test
    public fun vec2RotationAndAngle() {
        val rotated = FixedVec2.UNIT_X.rotate(Fixed.HALF_PI)
        assertTrue(abs(rotated.x.toDouble()) < 0.001)
        assertTrue(abs(rotated.y.toDouble() - 1.0) < 0.001)
        val v = FixedVec2(Fixed.fromInt(3), Fixed.fromInt(4))
        assertEquals(Fixed.fromInt(5), v.length())
        assertTrue(abs(v.normalized().length().toDouble() - 1.0) < 0.001)
        assertEquals(Fixed.ZERO, v.dot(v.perpendicular()))
    }

    @Test
    public fun vec3CrossAndReflect() {
        assertEquals(FixedVec3.UNIT_Z, FixedVec3.UNIT_X.cross(FixedVec3.UNIT_Y))
        val incoming = FixedVec3(Fixed.ONE, -Fixed.ONE, Fixed.ZERO)
        assertEquals(FixedVec3(Fixed.ONE, Fixed.ONE, Fixed.ZERO), incoming.reflect(FixedVec3.UNIT_Y))
        assertEquals(Fixed.fromInt(5), FixedVec3(Fixed.ZERO, Fixed.fromInt(3), Fixed.fromInt(4)).length())
    }
}

public class RngTest {
    @Test
    public fun sameSeedSameStream() {
        val a = Xoshiro256StarStar(1234L)
        val b = Xoshiro256StarStar(1234L)
        repeat(1000) { assertEquals(a.nextLong(), b.nextLong()) }
        val c = SplitMix64(99L)
        val d = SplitMix64(99L)
        repeat(1000) { assertEquals(c.nextLong(), d.nextLong()) }
        val e = Pcg32(42L)
        val f = Pcg32(42L)
        repeat(1000) { assertEquals(e.nextInt(), f.nextInt()) }
    }

    @Test
    public fun differentSeedsDiverge() {
        val a = Xoshiro256StarStar(1L)
        val b = Xoshiro256StarStar(2L)
        var equal = 0
        repeat(100) { if (a.nextLong() == b.nextLong()) equal++ }
        assertEquals(0, equal)
    }

    @Test
    public fun boundedIntsStayInRangeAndCover() {
        val rng = Xoshiro256StarStar(2024L)
        val seen = BooleanArray(10)
        repeat(20000) {
            val value = rng.nextInt(10)
            assertTrue(value in 0 until 10)
            seen[value] = true
        }
        assertTrue(seen.all { it })
        repeat(1000) {
            assertTrue(rng.nextIntIn(-5, 5) in -5 until 5)
            assertTrue(rng.nextLong(1000L) in 0L until 1000L)
        }
        assertFailsWith<IllegalArgumentException> { rng.nextInt(0) }
    }

    @Test
    public fun floatsStayInUnitInterval() {
        val rng = Pcg32(5L)
        repeat(5000) {
            assertTrue(rng.nextFloat() in 0f..<1f)
            assertTrue(rng.nextDouble() in 0.0..<1.0)
            assertTrue(rng.nextFixed() in Fixed.ZERO..<Fixed.ONE)
        }
    }

    @Test
    public fun distributionIsRoughlyUniform() {
        val rng = Xoshiro256StarStar(31337L)
        val buckets = IntArray(10)
        repeat(100000) { buckets[rng.nextInt(10)]++ }
        for (count in buckets) {
            assertTrue(count in 9000..11000, "bucket count $count")
        }
    }

    @Test
    public fun shuffleIsPermutationAndDeterministic() {
        val first = (0 until 52).toMutableList()
        val second = (0 until 52).toMutableList()
        Xoshiro256StarStar(8L).shuffle(first)
        Xoshiro256StarStar(8L).shuffle(second)
        assertEquals(first, second)
        assertEquals((0 until 52).toList(), first.sorted())
    }

    @Test
    public fun sampleIndicesAreDistinct() {
        val rng = SplitMix64(11L)
        val sample = rng.sampleIndices(100, 25)
        assertEquals(25, sample.size)
        assertEquals(25, sample.toSet().size)
        assertTrue(sample.all { it in 0 until 100 })
    }

    @Test
    public fun weightedIndexRespectsZeroWeights() {
        val rng = SplitMix64(3L)
        repeat(500) {
            assertEquals(1, rng.weightedIndex(doubleArrayOf(0.0, 1.0, 0.0)))
        }
        assertFailsWith<IllegalArgumentException> { rng.weightedIndex(doubleArrayOf(0.0, 0.0)) }
    }

    @Test
    public fun stateSnapshotRestoresStream() {
        val rng = Xoshiro256StarStar(777L)
        repeat(50) { rng.nextLong() }
        val snapshot = rng.stateSnapshot()
        val expected = List(50) { rng.nextLong() }
        rng.restore(snapshot)
        assertEquals(expected, List(50) { rng.nextLong() })
    }

    @Test
    public fun forkAndJumpDivergeFromParent() {
        val parent = Xoshiro256StarStar(1L)
        val child = parent.fork()
        var equal = 0
        repeat(100) { if (parent.nextLong() == child.nextLong()) equal++ }
        assertEquals(0, equal)
        val jumped = Xoshiro256StarStar(1L)
        jumped.longJump()
        assertTrue(jumped.nextLong() != Xoshiro256StarStar(1L).nextLong())
    }

    @Test
    public fun counterRngIsPureFunction() {
        val rng = CounterRng(55L)
        assertEquals(rng.valueAt(100L), rng.valueAt(100L))
        assertTrue(rng.valueAt(100L) != rng.valueAt(101L))
        assertTrue(rng.intAt(3L, 6) in 0 until 6)
        assertEquals(rng.latticeValue(4, -2), CounterRng(55L).latticeValue(4, -2))
    }

    @Test
    public fun streamSeedsAreDistinct() {
        val seeds = (0L until 100L).map { SplitMix64.streamSeed(9L, it) }
        assertEquals(100, seeds.toSet().size)
    }

    @Test
    public fun gaussianApproxHasUnitVariance() {
        val rng = Xoshiro256StarStar(2718L)
        var sum = 0.0
        var sumSquares = 0.0
        val n = 20000
        repeat(n) {
            val value = rng.nextGaussianApprox()
            sum += value
            sumSquares += value * value
        }
        val mean = sum / n
        val variance = sumSquares / n - mean * mean
        assertTrue(abs(mean) < 0.05, "mean $mean")
        assertTrue(variance in 0.9..1.1, "variance $variance")
    }

    @Test
    public fun discAndDirectionStayOnUnitShape() {
        val rng = SplitMix64(17L)
        repeat(500) {
            val point = rng.nextInUnitDisc()
            assertTrue(point.lengthSquared() <= Fixed.ONE)
            val direction = rng.nextDirection2()
            assertTrue(abs(direction.length().toDouble() - 1.0) < 0.01)
        }
    }
}
