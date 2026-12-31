package dev.ma3d.math

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MathTest {
    @Test fun `vec3 arithmetic and cross product`() {
        val a = Vec3(1f, 2f, 3f)
        val b = Vec3(4f, -1f, 0.5f)
        assertEquals(Vec3(5f, 1f, 3.5f), a + b)
        assertEquals(3.5f, a.dot(b))
        assertEquals(Vec3.UNIT_Z, Vec3.UNIT_X.cross(Vec3.UNIT_Y))
        assertEquals(5f, Vec3(3f, 4f, 0f).length())
        assertTrue(MathKit.approxEquals(Vec3.UNIT_X, Vec3(2f, 0f, 0f).normalized()))
    }

    @Test fun `zero normalization is rejected`() {
        assertFailsWith<IllegalArgumentException> { Vec3.ZERO.normalized() }
        assertFailsWith<IllegalArgumentException> { Vec2.ZERO.normalized() }
        assertFailsWith<IllegalArgumentException> { Quat(0f, 0f, 0f, 0f).normalized() }
    }

    @Test fun `quaternion rotates around Y`() {
        val q = Quat.axisAngle(Vec3.UNIT_Y, MathKit.PI / 2f)
        val rotated = q.rotate(Vec3.UNIT_X)
        assertTrue(MathKit.approxEquals(Vec3(0f, 0f, -1f), rotated, 1e-5f), "got $rotated")
        val back = q.inverse().rotate(rotated)
        assertTrue(MathKit.approxEquals(Vec3.UNIT_X, back, 1e-5f), "got $back")
    }

    @Test fun `slerp endpoints and midpoint`() {
        val a = Quat.IDENTITY
        val b = Quat.axisAngle(Vec3.UNIT_Y, MathKit.PI * 2f / 3f)
        assertTrue(MathKit.approxEquals(Vec3.UNIT_X, a.slerp(b, 0f).rotate(Vec3.UNIT_X), 1e-5f))
        val mid = a.slerp(b, 0.5f).rotate(Vec3.UNIT_X)
        assertTrue(MathKit.approxEquals(Vec3(0.5f, 0f, -0.8660254f), mid, 1e-4f), "got $mid")
    }

    @Test fun `matrix composition applies right operand first`() {
        val m = Mat4.translation(Vec3(10f, 0f, 0f)) * Mat4.scale(Vec3(2f, 2f, 2f))
        assertEquals(Vec3(12f, 0f, 0f), m.transformPoint(Vec3.UNIT_X))
        assertEquals(Vec3(2f, 0f, 0f), m.transformDirection(Vec3.UNIT_X))
        assertEquals(Mat4.IDENTITY, Mat4.IDENTITY * Mat4.IDENTITY)
    }

    @Test fun `transform compose matches matrix compose`() {
        val parent =
            Transform(
                position = Vec3(1f, 2f, 3f),
                rotation = Quat.axisAngle(Vec3.UNIT_Z, 0.3f),
                scale = Vec3(2f, 1f, 1f),
            )
        val child = Transform(position = Vec3(0f, 1f, 0f))
        val viaTransform = parent.compose(child).transformPoint(Vec3.ZERO)
        val viaMatrix = (parent.toMatrix() * child.toMatrix()).transformPoint(Vec3.ZERO)
        assertTrue(MathKit.approxEquals(viaMatrix, viaTransform, 1e-4f), "$viaTransform vs $viaMatrix")
    }

    @Test fun `perspective rejects bad planes`() {
        assertFailsWith<IllegalArgumentException> { Mat4.perspective(1f, 1f, 10f, 1f) }
        val p = Mat4.perspective(1f, 16f / 9f, 0.1f, 100f)
        assertTrue(p.transformPoint(Vec3(0f, 0f, -10f)).z in -1f..1f)
    }
}
