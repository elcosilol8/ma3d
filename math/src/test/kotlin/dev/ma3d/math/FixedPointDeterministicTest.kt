package dev.ma3d.math

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FixedPointDeterministicTest {
    @Test fun `fixed arithmetic is exact for representable values`() {
        val a = Fixed32.ofDouble(1.5)
        val b = Fixed32.ofDouble(2.25)
        assertEquals(Fixed32.ofDouble(3.75), a + b)
        assertEquals(Fixed32.ofDouble(3.375), a * b)
        assertEquals(Fixed32.ofDouble(0.75), b - a)
        assertEquals(Fixed32.ofInt(3), Fixed32.ofInt(9) / Fixed32.ofInt(3))
        assertEquals(-2, Fixed32.ofDouble(-1.5).floorToInt())
        assertEquals(-1, Fixed32.ofDouble(-1.5).toIntTrunc())
        assertEquals(Fixed32.HALF, Fixed32.ofDouble(-1.5).fraction())
    }

    @Test fun `fixed sqrt and ratio`() {
        assertEquals(Fixed32.ofInt(3), Fixed32.ofInt(9).sqrt())
        assertTrue(abs(Fixed32.ofInt(2).sqrt().toDouble() - kotlin.math.sqrt(2.0)) < 0.001)
        assertEquals(Fixed32.HALF, Fixed32.ofRatio(1, 2))
        assertFailsWith<IllegalArgumentException> { Fixed32.ofInt(-1).sqrt() }
        assertFailsWith<IllegalArgumentException> { Fixed32.ONE / Fixed32.ZERO }
    }

    @Test fun `fixed trig matches libm within tolerance and wraps`() {
        for (degrees in -720..720 step 15) {
            val radians = degrees * kotlin.math.PI / 180.0
            val fixed = Fixed32.ofDouble(radians)
            assertTrue(
                abs(FixedTrig.sin(fixed).toDouble() - kotlin.math.sin(radians)) < 0.01,
                "sin($degrees)",
            )
            assertTrue(
                abs(FixedTrig.cos(fixed).toDouble() - kotlin.math.cos(radians)) < 0.01,
                "cos($degrees)",
            )
        }
        val wrapped = FixedTrig.wrapAngle(Fixed32.ofDouble(3.0 * kotlin.math.PI))
        assertTrue(abs(wrapped.toDouble() + kotlin.math.PI) < 0.01 || abs(wrapped.toDouble() - kotlin.math.PI) < 0.01)
    }

    @Test fun `fixed atan2 quadrants`() {
        val cases =
            listOf(
                Triple(1.0, 1.0, kotlin.math.PI / 4),
                Triple(1.0, -1.0, 3 * kotlin.math.PI / 4),
                Triple(-1.0, -1.0, -3 * kotlin.math.PI / 4),
                Triple(-1.0, 1.0, -kotlin.math.PI / 4),
                Triple(1.0, 0.0, kotlin.math.PI / 2),
                Triple(0.0, -1.0, kotlin.math.PI),
            )
        for ((y, x, expected) in cases) {
            val actual = FixedTrig.atan2(Fixed32.ofDouble(y), Fixed32.ofDouble(x)).toDouble()
            assertTrue(abs(actual - expected) < 0.01, "atan2($y,$x)=$actual expected $expected")
        }
        assertEquals(Fixed32.ZERO, FixedTrig.atan2(Fixed32.ZERO, Fixed32.ZERO))
    }

    @Test fun `fixed vectors simulate deterministically`() {
        var position = FixedVec3.ZERO
        val velocity = FixedVec3.of(1.0, 0.5, -0.25)
        val dt = Fixed32.ofRatio(1, 60)
        repeat(60) { position += velocity * dt }
        assertTrue(abs(position.x.toDouble() - 1.0) < 0.01)
        assertTrue(abs(position.y.toDouble() - 0.5) < 0.01)
        val rotated = FixedVec2.of(1.0, 0.0).rotated(FixedTrig.HALF_PI)
        assertTrue(abs(rotated.x.toDouble()) < 0.01)
        assertTrue(abs(rotated.y.toDouble() - 1.0) < 0.01)
        assertEquals(FixedVec3.ZERO, FixedVec3.ZERO.normalizedOrZero())
        assertTrue(abs(FixedVec3.of(3.0, 4.0, 0.0).length().toDouble() - 5.0) < 0.01)
    }

    @Test fun `quantizer round trip within max error and delta coding`() {
        val quantizer = Quantizer.positionAxis(512.0, 16)
        var value = -512.0
        while (value <= 512.0) {
            val restored = quantizer.decode(quantizer.encode(value))
            assertTrue(abs(restored - value) <= quantizer.maxError + 1e-9, "value $value")
            value += 37.31
        }
        assertEquals(0L, quantizer.encode(-10000.0))
        assertEquals(quantizer.levels, quantizer.encode(10000.0))
        val delta = quantizer.encodeDelta(10.5, 10.0)
        assertTrue(abs(quantizer.decodeDelta(delta, 10.0) - 10.5) <= quantizer.maxError + 1e-9)
        assertTrue(Quantizer.angle(12).maxError < 0.001)
    }

    @Test fun `smallest three round trips rotations`() {
        val quats =
            listOf(
                Quat.IDENTITY,
                Quat.axisAngle(Vec3.UNIT_Y, 1.0f),
                Quat.axisAngle(Vec3(1f, 2f, 3f).normalized(), 2.5f),
                Quat.axisAngle(Vec3.UNIT_X, -0.3f),
                Quat(0.5f, 0.5f, 0.5f, 0.5f),
                Quat(-0.5f, -0.5f, -0.5f, -0.5f),
            )
        for (quat in quats) {
            assertTrue(SmallestThree.roundTripErrorDegrees(quat) < 0.5, "quat $quat")
            val packed = SmallestThree.pack(quat)
            val restored = SmallestThree.Packed.fromLong(packed.toLong(), packed.bitsPerComponent)
            assertEquals(packed, restored)
        }
    }

    @Test fun `varint codec round trips and sizes`() {
        val values = listOf(0L, 1L, -1L, 63L, 64L, -64L, 300L, -300L, 1_000_000L, Long.MAX_VALUE / 2)
        for (value in values) {
            val encoded = VarintCodec.encodeSigned(value)
            assertEquals(encoded.size, VarintCodec.encodedSizeSigned(value))
            val (decoded, next) = VarintCodec.decodeSigned(encoded)
            assertEquals(value, decoded)
            assertEquals(encoded.size, next)
        }
        assertEquals(1, VarintCodec.encodeSigned(-1L).size)
        assertFailsWith<IllegalArgumentException> { VarintCodec.decodeUnsigned(byteArrayOf(0x80.toByte())) }
    }

    @Test fun `hermite endpoints and derivative`() {
        val p0 = Vec3.ZERO
        val p1 = Vec3(10f, 0f, 0f)
        val v = Vec3(10f, 0f, 0f)
        assertEquals(p0, HermiteInterpolation.interpolate(p0, v, p1, v, 0f))
        assertEquals(p1, HermiteInterpolation.interpolate(p0, v, p1, v, 1f))
        val mid = HermiteInterpolation.interpolate(p0, v, p1, v, 0.5f)
        assertTrue(abs(mid.x - 5f) < 1e-4f)
        assertEquals(2.5, HermiteInterpolation.interpolateScalar(0.0, 10.0, 10.0, 10.0, 0.25), 1e-9)
    }

    @Test fun `half life smoothing is frame rate independent`() {
        var coarse = 0.0
        repeat(10) { coarse = HalfLifeSmoothing.smooth(coarse, 1.0, 0.1, 0.5) }
        var fine = 0.0
        repeat(100) { fine = HalfLifeSmoothing.smooth(fine, 1.0, 0.01, 0.5) }
        assertTrue(abs(coarse - fine) < 1e-9)
        assertTrue(abs(coarse - 0.75) < 1e-9)
        var position = 0.0
        var velocity = 0.0
        repeat(600) {
            val (nextPosition, nextVelocity) =
                HalfLifeSmoothing.criticallyDamped(position, velocity, 1.0, 1.0 / 60.0, 4.0)
            position = nextPosition
            velocity = nextVelocity
            assertTrue(position <= 1.0 + 1e-9, "overshoot at $position")
        }
        assertTrue(abs(position - 1.0) < 0.01)
    }
}
