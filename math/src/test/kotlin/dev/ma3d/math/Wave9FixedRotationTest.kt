package dev.ma3d.math

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Wave9FixedRotationTest {
    private fun assertNear(
        expected: Double,
        actual: Fixed32,
        tolerance: Double = 0.01,
    ) {
        assertTrue(abs(actual.toDouble() - expected) < tolerance, "expected $expected got $actual")
    }

    @Test
    fun `rot2 composes and inverts`() {
        val a = DetRot2.fromAngle(Fixed32.ofDouble(0.7))
        val b = DetRot2.fromAngle(Fixed32.ofDouble(-0.2))
        val composed = a * b
        assertNear(0.5, composed.angle(), 0.02)
        val vector = FixedVec2.of(3.0, -1.0)
        val roundTrip = a.inverseRotate(a.rotate(vector))
        assertNear(vector.x.toDouble(), roundTrip.x, 0.02)
        assertNear(vector.y.toDouble(), roundTrip.y, 0.02)
        assertNear(1.0, composed.lengthSquared(), 0.01)
    }

    @Test
    fun `rot2 slerp takes shortest arc across wrap`() {
        val a = DetRot2.fromAngle(Fixed32.ofDouble(3.0))
        val b = DetRot2.fromAngle(Fixed32.ofDouble(-3.0))
        val middle = a.slerp(b, Fixed32.HALF)
        assertTrue(abs(middle.angle().toDouble()) > 3.0, "middle=${middle.angle()}")
        assertNear(0.283, a.angleTo(b).abs(), 0.05)
    }

    @Test
    fun `angles clamp around center near pi`() {
        val center = Fixed32.ofDouble(3.0)
        val clamped = DetAngles.clampAround(Fixed32.ofDouble(-3.0), center, Fixed32.ofDouble(0.1))
        assertTrue(DetAngles.isWithin(clamped, center, Fixed32.ofDouble(0.11)))
        val moved = DetAngles.moveTowards(Fixed32.ofDouble(3.1), Fixed32.ofDouble(-3.1), Fixed32.ofDouble(0.05))
        assertTrue(abs(moved.toDouble()) > 3.1)
    }

    @Test
    fun `quat rotates integrates and slerps`() {
        val yaw90 = FixedQuat.axisAngle(FixedVec3.of(0.0, 1.0, 0.0), FixedTrig.HALF_PI)
        val rotated = yaw90.rotate(FixedVec3.of(1.0, 0.0, 0.0))
        assertNear(0.0, rotated.x, 0.02)
        assertNear(-1.0, rotated.z, 0.02)
        val integrated =
            FixedQuat.IDENTITY.integrate(
                FixedVec3.of(0.0, 1.5708, 0.0),
                Fixed32.ONE,
            )
        assertNear(0.0, integrated.angleTo(yaw90), 0.05)
        val half = FixedQuat.IDENTITY.slerp(yaw90, Fixed32.HALF)
        assertNear(1.5708 / 2, half.angleTo(FixedQuat.IDENTITY), 0.05)
        val velocity = FixedQuat.IDENTITY.angularVelocityTo(yaw90, Fixed32.ONE)
        assertNear(1.5708, velocity.y, 0.05)
    }

    @Test
    fun `quat matrix round trip and swing twist`() {
        val quat =
            FixedQuat.fromEulerYawPitchRoll(
                Fixed32.ofDouble(0.4),
                Fixed32.ofDouble(-0.3),
                Fixed32.ofDouble(0.9),
            )
        val restored = FixedQuat.fromMat3(quat.toMat3())
        assertNear(0.0, quat.angleTo(restored), 0.05)
        assertTrue(quat.toMat3().orthonormalityError().toDouble() < 0.01)
        val (swing, twist) = quat.swingTwist(FixedVec3.of(0.0, 1.0, 0.0))
        val recomposed = (swing * twist).normalized()
        assertNear(0.0, quat.angleTo(recomposed), 0.05)
    }

    @Test
    fun `mat3 inverse and orthonormalize`() {
        val matrix =
            FixedMat3(
                Fixed32.ofInt(2),
                Fixed32.ZERO,
                Fixed32.ZERO,
                Fixed32.ZERO,
                Fixed32.ofInt(4),
                Fixed32.ZERO,
                Fixed32.ZERO,
                Fixed32.ZERO,
                Fixed32.ofInt(5),
            )
        val product = matrix * matrix.inverse()
        assertNear(1.0, product.m00)
        assertNear(1.0, product.m11)
        assertNear(0.0, product.m01)
        val skewed =
            FixedQuat.axisAngle(FixedVec3.of(1.0, 1.0, 0.0), Fixed32.ofDouble(0.5)).toMat3() *
                FixedMat3.diagonal(Fixed32.ofDouble(1.1), Fixed32.ONE, Fixed32.ONE)
        assertTrue(skewed.orthonormalized().orthonormalityError().toDouble() < 0.02)
    }

    @Test
    fun `transform3 compose inverse and bounds`() {
        val parent =
            DetTransform3(
                FixedVec3.of(1.0, 2.0, 3.0),
                FixedQuat.axisAngle(FixedVec3.of(0.0, 1.0, 0.0), FixedTrig.HALF_PI),
            )
        val child = DetTransform3(FixedVec3.of(1.0, 0.0, 0.0))
        val world = parent * child
        assertNear(1.0, world.position.x, 0.02)
        assertNear(2.0, world.position.z, 0.02)
        val local = world.inversePoint(world.applyPoint(FixedVec3.of(0.5, -0.5, 2.0)))
        assertNear(0.5, local.x, 0.02)
        assertNear(2.0, local.z, 0.02)
        val bounds =
            parent.boundsOf(
                FixedAabb3(FixedVec3.of(-1.0, -1.0, -1.0), FixedVec3.of(1.0, 1.0, 1.0)),
            )
        assertNear(0.0, bounds.min.x, 0.05)
        assertNear(2.0, bounds.max.x, 0.05)
    }

    @Test
    fun `inertia tensor factories parallel axis and gyro`() {
        val sphere = InertiaTensor3.sphere(Fixed32.ofInt(5), Fixed32.ONE)
        assertNear(2.0, sphere.xx)
        val shifted = sphere.parallelAxis(Fixed32.ofInt(5), FixedVec3.of(1.0, 0.0, 0.0))
        assertNear(2.0, shifted.xx)
        assertNear(7.0, shifted.yy)
        val box = InertiaTensor3.box(Fixed32.ofInt(6), FixedVec3.of(1.0, 2.0, 3.0))
        assertNear(26.0, box.xx)
        val asymmetric = InertiaTensor3(Fixed32.ONE, Fixed32.ofInt(2), Fixed32.ofInt(3))
        val gyro = asymmetric.gyroscopicTorque(FixedVec3.of(1.0, 1.0, 0.0))
        assertNear(1.0, gyro.z)
        val rotated =
            asymmetric.rotatedBy(
                FixedQuat.axisAngle(FixedVec3.of(0.0, 0.0, 1.0), FixedTrig.HALF_PI),
            )
        assertNear(2.0, rotated.xx, 0.05)
        assertNear(1.0, rotated.yy, 0.05)
    }

    @Test
    fun `closest segment segment and capsule distance`() {
        val result =
            DetClosest.segmentSegment3(
                FixedVec3.of(-1.0, 0.0, 0.0),
                FixedVec3.of(1.0, 0.0, 0.0),
                FixedVec3.of(0.0, 1.0, -1.0),
                FixedVec3.of(0.0, 1.0, 1.0),
            )
        assertNear(1.0, result.distance(), 0.02)
        val distance =
            DetClosest.capsuleDistance(
                FixedVec3.of(0.0, -1.0, 0.0),
                FixedVec3.of(0.0, 1.0, 0.0),
                Fixed32.HALF,
                FixedVec3.of(1.0, 0.0, 0.0),
            )
        assertNear(0.5, distance, 0.02)
    }

    @Test
    fun `spring converges without overshoot explosion`() {
        var value = Fixed32.ZERO
        var velocity = Fixed32.ZERO
        val stiffness = Fixed32.ofInt(40)
        val damping = DetSpring.criticalDamping(stiffness, Fixed32.ONE)
        repeat(240) {
            val (nextValue, nextVelocity) =
                DetSpring.step(value, velocity, Fixed32.ONE, stiffness, damping, Fixed32.ofRatio(1, 60))
            value = nextValue
            velocity = nextVelocity
        }
        assertNear(1.0, value, 0.02)
        assertEquals(true, value.toDouble() < 1.05)
    }
}
