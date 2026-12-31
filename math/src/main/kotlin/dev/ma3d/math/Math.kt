package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Immutable 2D vector. All operations are pure and deterministic for a given input. */
public data class Vec2(
    public val x: Float,
    public val y: Float,
) {
    public operator fun plus(other: Vec2): Vec2 = Vec2(x + other.x, y + other.y)

    public operator fun minus(other: Vec2): Vec2 = Vec2(x - other.x, y - other.y)

    public operator fun times(scale: Float): Vec2 = Vec2(x * scale, y * scale)

    public operator fun div(scale: Float): Vec2 {
        require(scale != 0f) { "Vec2 division by zero" }
        return Vec2(x / scale, y / scale)
    }

    public operator fun unaryMinus(): Vec2 = Vec2(-x, -y)

    public fun dot(other: Vec2): Float = x * other.x + y * other.y

    public fun lengthSquared(): Float = dot(this)

    public fun length(): Float = sqrt(lengthSquared())

    public fun normalized(): Vec2 {
        val len = length()
        require(len > 0f) { "Cannot normalize a zero Vec2" }
        return this / len
    }

    public fun distanceTo(other: Vec2): Float = (this - other).length()

    public fun lerp(
        other: Vec2,
        t: Float,
    ): Vec2 = this + (other - this) * t

    public fun isFinite(): Boolean = x.isFinite() && y.isFinite()

    public companion object {
        public val ZERO: Vec2 = Vec2(0f, 0f)
        public val ONE: Vec2 = Vec2(1f, 1f)
        public val UNIT_X: Vec2 = Vec2(1f, 0f)
        public val UNIT_Y: Vec2 = Vec2(0f, 1f)
    }
}

/** Immutable 3D vector in a right-handed coordinate system (Y up). */
public data class Vec3(
    public val x: Float,
    public val y: Float,
    public val z: Float,
) {
    public operator fun plus(other: Vec3): Vec3 = Vec3(x + other.x, y + other.y, z + other.z)

    public operator fun minus(other: Vec3): Vec3 = Vec3(x - other.x, y - other.y, z - other.z)

    public operator fun times(scale: Float): Vec3 = Vec3(x * scale, y * scale, z * scale)

    public operator fun div(scale: Float): Vec3 {
        require(scale != 0f) { "Vec3 division by zero" }
        return Vec3(x / scale, y / scale, z / scale)
    }

    public operator fun unaryMinus(): Vec3 = Vec3(-x, -y, -z)

    public fun dot(other: Vec3): Float = x * other.x + y * other.y + z * other.z

    public fun cross(other: Vec3): Vec3 =
        Vec3(
            y * other.z - z * other.y,
            z * other.x - x * other.z,
            x * other.y - y * other.x,
        )

    public fun lengthSquared(): Float = dot(this)

    public fun length(): Float = sqrt(lengthSquared())

    public fun normalized(): Vec3 {
        val len = length()
        require(len > 0f) { "Cannot normalize a zero Vec3" }
        return this / len
    }

    public fun distanceTo(other: Vec3): Float = (this - other).length()

    public fun lerp(
        other: Vec3,
        t: Float,
    ): Vec3 = this + (other - this) * t

    public fun componentMin(other: Vec3): Vec3 = Vec3(minOf(x, other.x), minOf(y, other.y), minOf(z, other.z))

    public fun componentMax(other: Vec3): Vec3 = Vec3(maxOf(x, other.x), maxOf(y, other.y), maxOf(z, other.z))

    public fun isFinite(): Boolean = x.isFinite() && y.isFinite() && z.isFinite()

    public companion object {
        public val ZERO: Vec3 = Vec3(0f, 0f, 0f)
        public val ONE: Vec3 = Vec3(1f, 1f, 1f)
        public val UNIT_X: Vec3 = Vec3(1f, 0f, 0f)
        public val UNIT_Y: Vec3 = Vec3(0f, 1f, 0f)
        public val UNIT_Z: Vec3 = Vec3(0f, 0f, 1f)
        public val UP: Vec3 = UNIT_Y
        public val FORWARD: Vec3 = Vec3(0f, 0f, -1f)
    }
}

/** Unit quaternion (x, y, z, w). Multiplication applies the right operand first. */
public data class Quat(
    public val x: Float,
    public val y: Float,
    public val z: Float,
    public val w: Float,
) {
    public operator fun times(other: Quat): Quat =
        Quat(
            w * other.x + x * other.w + y * other.z - z * other.y,
            w * other.y - x * other.z + y * other.w + z * other.x,
            w * other.z + x * other.y - y * other.x + z * other.w,
            w * other.w - x * other.x - y * other.y - z * other.z,
        )

    public fun conjugate(): Quat = Quat(-x, -y, -z, w)

    public fun length(): Float = sqrt(x * x + y * y + z * z + w * w)

    public fun normalized(): Quat {
        val len = length()
        require(len > 0f) { "Cannot normalize a zero quaternion" }
        return Quat(x / len, y / len, z / len, w / len)
    }

    public fun inverse(): Quat {
        val lenSq = x * x + y * y + z * z + w * w
        require(lenSq > 0f) { "Cannot invert a zero quaternion" }
        val c = conjugate()
        return Quat(c.x / lenSq, c.y / lenSq, c.z / lenSq, c.w / lenSq)
    }

    public fun dot(other: Quat): Float = x * other.x + y * other.y + z * other.z + w * other.w

    /** Rotates [v] by this quaternion. The quaternion is normalized first. */
    public fun rotate(v: Vec3): Vec3 {
        val q = normalized()
        val u = Vec3(q.x, q.y, q.z)
        val uv = u.cross(v)
        val uuv = u.cross(uv)
        return v + (uv * q.w + uuv) * 2f
    }

    /** Shortest-path spherical interpolation; [t] is clamped to [0, 1]. */
    public fun slerp(
        other: Quat,
        t: Float,
    ): Quat {
        val clamped = t.coerceIn(0f, 1f)
        var target = other.normalized()
        val source = normalized()
        var dot = source.dot(target)
        if (dot < 0f) {
            target = Quat(-target.x, -target.y, -target.z, -target.w)
            dot = -dot
        }
        if (dot > 0.9995f) {
            return Quat(
                source.x + (target.x - source.x) * clamped,
                source.y + (target.y - source.y) * clamped,
                source.z + (target.z - source.z) * clamped,
                source.w + (target.w - source.w) * clamped,
            ).normalized()
        }
        val theta = acos(dot.coerceIn(-1f, 1f))
        val sinTheta = sin(theta)
        val a = sin((1f - clamped) * theta) / sinTheta
        val b = sin(clamped * theta) / sinTheta
        return Quat(
            source.x * a + target.x * b,
            source.y * a + target.y * b,
            source.z * a + target.z * b,
            source.w * a + target.w * b,
        ).normalized()
    }

    public fun isFinite(): Boolean = x.isFinite() && y.isFinite() && z.isFinite() && w.isFinite()

    public companion object {
        public val IDENTITY: Quat = Quat(0f, 0f, 0f, 1f)

        public fun axisAngle(
            axis: Vec3,
            radians: Float,
        ): Quat {
            val n = axis.normalized()
            val half = radians * 0.5f
            val s = sin(half)
            return Quat(n.x * s, n.y * s, n.z * s, cos(half)).normalized()
        }
    }
}

/**
 * Row-major 4x4 matrix: element (row, col) lives at index row * 4 + col.
 * Points are column vectors, so (A * B) applies B first, then A.
 */
public class Mat4 private constructor(
    private val elements: FloatArray,
) {
    public operator fun get(
        row: Int,
        col: Int,
    ): Float {
        require(row in 0..3 && col in 0..3) { "Mat4 index out of range: ($row, $col)" }
        return elements[row * 4 + col]
    }

    public fun toFloatArray(): FloatArray = elements.copyOf()

    public operator fun times(other: Mat4): Mat4 {
        val out = FloatArray(16)
        for (row in 0..3) {
            for (col in 0..3) {
                var sum = 0f
                for (k in 0..3) {
                    sum += this[row, k] * other[k, col]
                }
                out[row * 4 + col] = sum
            }
        }
        return Mat4(out)
    }

    /** Transforms a point (implicit w = 1, with perspective divide when w != 0 and w != 1). */
    public fun transformPoint(p: Vec3): Vec3 {
        val x = this[0, 0] * p.x + this[0, 1] * p.y + this[0, 2] * p.z + this[0, 3]
        val y = this[1, 0] * p.x + this[1, 1] * p.y + this[1, 2] * p.z + this[1, 3]
        val z = this[2, 0] * p.x + this[2, 1] * p.y + this[2, 2] * p.z + this[2, 3]
        val w = this[3, 0] * p.x + this[3, 1] * p.y + this[3, 2] * p.z + this[3, 3]
        return if (w != 0f && w != 1f) Vec3(x / w, y / w, z / w) else Vec3(x, y, z)
    }

    /** Transforms a direction (implicit w = 0, translation ignored). */
    public fun transformDirection(d: Vec3): Vec3 =
        Vec3(
            this[0, 0] * d.x + this[0, 1] * d.y + this[0, 2] * d.z,
            this[1, 0] * d.x + this[1, 1] * d.y + this[1, 2] * d.z,
            this[2, 0] * d.x + this[2, 1] * d.y + this[2, 2] * d.z,
        )

    public fun transpose(): Mat4 {
        val out = FloatArray(16)
        for (row in 0..3) {
            for (col in 0..3) {
                out[col * 4 + row] = this[row, col]
            }
        }
        return Mat4(out)
    }

    override fun equals(other: Any?): Boolean = other is Mat4 && elements.contentEquals(other.elements)

    override fun hashCode(): Int = elements.contentHashCode()

    override fun toString(): String =
        (0..3).joinToString(prefix = "Mat4[", postfix = "]") { row ->
            (0..3).joinToString(prefix = "[", postfix = "]") { col -> this[row, col].toString() }
        }

    public companion object {
        public val IDENTITY: Mat4 =
            Mat4(
                floatArrayOf(
                    1f,
                    0f,
                    0f,
                    0f,
                    0f,
                    1f,
                    0f,
                    0f,
                    0f,
                    0f,
                    1f,
                    0f,
                    0f,
                    0f,
                    0f,
                    1f,
                ),
            )

        public fun of(elements: FloatArray): Mat4 {
            require(elements.size == 16) { "Mat4 needs exactly 16 elements, got ${elements.size}" }
            return Mat4(elements.copyOf())
        }

        public fun translation(t: Vec3): Mat4 =
            Mat4(
                floatArrayOf(
                    1f,
                    0f,
                    0f,
                    t.x,
                    0f,
                    1f,
                    0f,
                    t.y,
                    0f,
                    0f,
                    1f,
                    t.z,
                    0f,
                    0f,
                    0f,
                    1f,
                ),
            )

        public fun scale(s: Vec3): Mat4 =
            Mat4(
                floatArrayOf(
                    s.x,
                    0f,
                    0f,
                    0f,
                    0f,
                    s.y,
                    0f,
                    0f,
                    0f,
                    0f,
                    s.z,
                    0f,
                    0f,
                    0f,
                    0f,
                    1f,
                ),
            )

        public fun rotation(q: Quat): Mat4 {
            val n = q.normalized()
            val x = n.x
            val y = n.y
            val z = n.z
            val w = n.w
            val xx = x * x
            val yy = y * y
            val zz = z * z
            val xy = x * y
            val xz = x * z
            val yz = y * z
            val wx = w * x
            val wy = w * y
            val wz = w * z
            return Mat4(
                floatArrayOf(
                    1f - 2f * (yy + zz),
                    2f * (xy - wz),
                    2f * (xz + wy),
                    0f,
                    2f * (xy + wz),
                    1f - 2f * (xx + zz),
                    2f * (yz - wx),
                    0f,
                    2f * (xz - wy),
                    2f * (yz + wx),
                    1f - 2f * (xx + yy),
                    0f,
                    0f,
                    0f,
                    0f,
                    1f,
                ),
            )
        }

        /** Right-handed perspective projection, clip-space depth in [-1, 1] (OpenGL style). */
        public fun perspective(
            fovYRadians: Float,
            aspect: Float,
            near: Float,
            far: Float,
        ): Mat4 {
            require(aspect > 0f) { "aspect must be positive" }
            require(near > 0f && far > near) { "require 0 < near < far" }
            val f = 1f / kotlin.math.tan(fovYRadians * 0.5f)
            val rangeInv = 1f / (near - far)
            return Mat4(
                floatArrayOf(
                    f / aspect,
                    0f,
                    0f,
                    0f,
                    0f,
                    f,
                    0f,
                    0f,
                    0f,
                    0f,
                    (far + near) * rangeInv,
                    2f * far * near * rangeInv,
                    0f,
                    0f,
                    -1f,
                    0f,
                ),
            )
        }
    }
}

/** Position, rotation and scale. Composition applies scale, then rotation, then translation. */
public data class Transform(
    public val position: Vec3 = Vec3.ZERO,
    public val rotation: Quat = Quat.IDENTITY,
    public val scale: Vec3 = Vec3.ONE,
) {
    public fun toMatrix(): Mat4 = Mat4.translation(position) * Mat4.rotation(rotation) * Mat4.scale(scale)

    public fun transformPoint(p: Vec3): Vec3 {
        val scaled = Vec3(p.x * scale.x, p.y * scale.y, p.z * scale.z)
        return position + rotation.rotate(scaled)
    }

    /** Composes this transform with a child local transform: parent * child. */
    public fun compose(child: Transform): Transform =
        Transform(
            position = transformPoint(child.position),
            rotation = (rotation * child.rotation).normalized(),
            scale = Vec3(scale.x * child.scale.x, scale.y * child.scale.y, scale.z * child.scale.z),
        )

    public fun isFinite(): Boolean = position.isFinite() && rotation.isFinite() && scale.isFinite()

    public companion object {
        public val IDENTITY: Transform = Transform()
    }
}

/** Small deterministic helpers shared by simulation code. */
public object MathKit {
    public const val PI: Float = 3.141592653589793f
    public const val TAU: Float = 6.283185307179586f
    public const val DEG_TO_RAD: Float = PI / 180f
    public const val RAD_TO_DEG: Float = 180f / PI

    public fun clamp(
        value: Float,
        min: Float,
        max: Float,
    ): Float {
        require(min <= max) { "clamp min > max" }
        return value.coerceIn(min, max)
    }

    public fun lerp(
        a: Float,
        b: Float,
        t: Float,
    ): Float = a + (b - a) * t

    public fun approxEquals(
        a: Float,
        b: Float,
        epsilon: Float = 1e-5f,
    ): Boolean = abs(a - b) <= epsilon

    public fun approxEquals(
        a: Vec3,
        b: Vec3,
        epsilon: Float = 1e-5f,
    ): Boolean =
        approxEquals(a.x, b.x, epsilon) &&
            approxEquals(a.y, b.y, epsilon) &&
            approxEquals(a.z, b.z, epsilon)
}
