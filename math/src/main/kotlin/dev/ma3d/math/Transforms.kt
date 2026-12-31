package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** 4D vector (homogeneous coordinates, colors, shader-style math). */
public data class Vec4(
    public val x: Float,
    public val y: Float,
    public val z: Float,
    public val w: Float,
) {
    public operator fun plus(other: Vec4): Vec4 = Vec4(x + other.x, y + other.y, z + other.z, w + other.w)

    public operator fun minus(other: Vec4): Vec4 = Vec4(x - other.x, y - other.y, z - other.z, w - other.w)

    public operator fun times(scale: Float): Vec4 = Vec4(x * scale, y * scale, z * scale, w * scale)

    public operator fun times(other: Vec4): Vec4 = Vec4(x * other.x, y * other.y, z * other.z, w * other.w)

    public operator fun div(scale: Float): Vec4 {
        require(scale != 0f) { "Vec4 division by zero" }
        return Vec4(x / scale, y / scale, z / scale, w / scale)
    }

    public operator fun unaryMinus(): Vec4 = Vec4(-x, -y, -z, -w)

    public fun dot(other: Vec4): Float = x * other.x + y * other.y + z * other.z + w * other.w

    public fun length(): Float = sqrt(dot(this))

    public fun normalized(): Vec4 {
        val len = length()
        require(len > 0f) { "Cannot normalize a zero Vec4" }
        return this / len
    }

    public fun lerp(
        other: Vec4,
        t: Float,
    ): Vec4 = this + (other - this) * t

    public fun xyz(): Vec3 = Vec3(x, y, z)

    public fun xy(): Vec2 = Vec2(x, y)

    /** Perspective divide to a 3D point. */
    public fun perspectiveDivide(): Vec3 {
        require(w != 0f) { "Vec4 w is zero" }
        return Vec3(x / w, y / w, z / w)
    }

    public fun isFinite(): Boolean = x.isFinite() && y.isFinite() && z.isFinite() && w.isFinite()

    public companion object {
        public val ZERO: Vec4 = Vec4(0f, 0f, 0f, 0f)
        public val ONE: Vec4 = Vec4(1f, 1f, 1f, 1f)

        public fun fromVec3(
            v: Vec3,
            w: Float,
        ): Vec4 = Vec4(v.x, v.y, v.z, w)
    }
}

/** Row-major 3x3 matrix: rotations, normal matrices, 2D affine transforms. */
public class Mat3 private constructor(
    private val elements: FloatArray,
) {
    public operator fun get(
        row: Int,
        col: Int,
    ): Float {
        require(row in 0..2 && col in 0..2) { "Mat3 index out of range" }
        return elements[row * 3 + col]
    }

    public fun toFloatArray(): FloatArray = elements.copyOf()

    public operator fun times(other: Mat3): Mat3 {
        val out = FloatArray(9)
        for (row in 0..2) {
            for (col in 0..2) {
                var sum = 0f
                for (k in 0..2) sum += this[row, k] * other[k, col]
                out[row * 3 + col] = sum
            }
        }
        return Mat3(out)
    }

    public operator fun times(v: Vec3): Vec3 =
        Vec3(
            this[0, 0] * v.x + this[0, 1] * v.y + this[0, 2] * v.z,
            this[1, 0] * v.x + this[1, 1] * v.y + this[1, 2] * v.z,
            this[2, 0] * v.x + this[2, 1] * v.y + this[2, 2] * v.z,
        )

    public fun transpose(): Mat3 {
        val out = FloatArray(9)
        for (row in 0..2) for (col in 0..2) out[col * 3 + row] = this[row, col]
        return Mat3(out)
    }

    public fun determinant(): Float =
        this[0, 0] * (this[1, 1] * this[2, 2] - this[1, 2] * this[2, 1]) -
            this[0, 1] * (this[1, 0] * this[2, 2] - this[1, 2] * this[2, 0]) +
            this[0, 2] * (this[1, 0] * this[2, 1] - this[1, 1] * this[2, 0])

    public fun inverse(): Mat3 {
        val det = determinant()
        require(abs(det) > 1e-12f) { "Mat3 is singular" }
        val invDet = 1f / det
        return Mat3(
            floatArrayOf(
                (this[1, 1] * this[2, 2] - this[1, 2] * this[2, 1]) * invDet,
                (this[0, 2] * this[2, 1] - this[0, 1] * this[2, 2]) * invDet,
                (this[0, 1] * this[1, 2] - this[0, 2] * this[1, 1]) * invDet,
                (this[1, 2] * this[2, 0] - this[1, 0] * this[2, 2]) * invDet,
                (this[0, 0] * this[2, 2] - this[0, 2] * this[2, 0]) * invDet,
                (this[0, 2] * this[1, 0] - this[0, 0] * this[1, 2]) * invDet,
                (this[1, 0] * this[2, 1] - this[1, 1] * this[2, 0]) * invDet,
                (this[0, 1] * this[2, 0] - this[0, 0] * this[2, 1]) * invDet,
                (this[0, 0] * this[1, 1] - this[0, 1] * this[1, 0]) * invDet,
            ),
        )
    }

    /** Inverse-transpose: the correct transform for normals under non-uniform scale. */
    public fun normalMatrix(): Mat3 = inverse().transpose()

    public fun toMat4(): Mat4 =
        Mat4.of(
            floatArrayOf(
                this[0, 0],
                this[0, 1],
                this[0, 2],
                0f,
                this[1, 0],
                this[1, 1],
                this[1, 2],
                0f,
                this[2, 0],
                this[2, 1],
                this[2, 2],
                0f,
                0f,
                0f,
                0f,
                1f,
            ),
        )

    public fun toQuat(): Quat = QuatOps.fromMat3(this)

    override fun equals(other: Any?): Boolean = other is Mat3 && elements.contentEquals(other.elements)

    override fun hashCode(): Int = elements.contentHashCode()

    public companion object {
        public val IDENTITY: Mat3 =
            Mat3(
                floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
            )

        public fun of(elements: FloatArray): Mat3 {
            require(elements.size == 9) { "Mat3 needs exactly 9 elements" }
            return Mat3(elements.copyOf())
        }

        public fun fromColumns(
            c0: Vec3,
            c1: Vec3,
            c2: Vec3,
        ): Mat3 =
            Mat3(
                floatArrayOf(
                    c0.x,
                    c1.x,
                    c2.x,
                    c0.y,
                    c1.y,
                    c2.y,
                    c0.z,
                    c1.z,
                    c2.z,
                ),
            )

        public fun fromMat4(m: Mat4): Mat3 =
            Mat3(
                floatArrayOf(
                    m[0, 0],
                    m[0, 1],
                    m[0, 2],
                    m[1, 0],
                    m[1, 1],
                    m[1, 2],
                    m[2, 0],
                    m[2, 1],
                    m[2, 2],
                ),
            )

        public fun rotationX(radians: Float): Mat3 {
            val c = cos(radians)
            val s = sin(radians)
            return Mat3(floatArrayOf(1f, 0f, 0f, 0f, c, -s, 0f, s, c))
        }

        public fun rotationY(radians: Float): Mat3 {
            val c = cos(radians)
            val s = sin(radians)
            return Mat3(floatArrayOf(c, 0f, s, 0f, 1f, 0f, -s, 0f, c))
        }

        public fun rotationZ(radians: Float): Mat3 {
            val c = cos(radians)
            val s = sin(radians)
            return Mat3(floatArrayOf(c, -s, 0f, s, c, 0f, 0f, 0f, 1f))
        }

        public fun scale(s: Vec3): Mat3 =
            Mat3(
                floatArrayOf(s.x, 0f, 0f, 0f, s.y, 0f, 0f, 0f, s.z),
            )

        public fun fromQuat(q: Quat): Mat3 = fromMat4(Mat4.rotation(q))
    }
}

/** Quaternion helpers beyond the core type: Euler angles, look-at, squad, exp/log. */
public object QuatOps {
    /** Intrinsic Tait-Bryan YXZ (yaw, pitch, roll), the usual FPS convention. */
    public fun fromEulerYawPitchRoll(
        yaw: Float,
        pitch: Float,
        roll: Float,
    ): Quat {
        val qYaw = Quat.axisAngle(Vec3.UNIT_Y, yaw)
        val qPitch = Quat.axisAngle(Vec3.UNIT_X, pitch)
        val qRoll = Quat.axisAngle(Vec3.UNIT_Z, roll)
        return (qYaw * qPitch * qRoll).normalized()
    }

    /** Returns (yaw, pitch, roll) for the YXZ convention. */
    public fun toEulerYawPitchRoll(q: Quat): Triple<Float, Float, Float> {
        val m = Mat3.fromQuat(q)
        val pitch = atan2(-m[1, 2], sqrt(m[0, 2] * m[0, 2] + m[2, 2] * m[2, 2]))
        val yaw = atan2(m[0, 2], m[2, 2])
        val roll = atan2(m[1, 0], m[1, 1])
        return Triple(yaw, pitch, roll)
    }

    public fun fromMat3(m: Mat3): Quat {
        val trace = m[0, 0] + m[1, 1] + m[2, 2]
        val result =
            when {
                trace > 0f -> {
                    val s = sqrt(trace + 1f) * 2f
                    Quat(
                        (m[2, 1] - m[1, 2]) / s,
                        (m[0, 2] - m[2, 0]) / s,
                        (m[1, 0] - m[0, 1]) / s,
                        0.25f * s,
                    )
                }
                m[0, 0] > m[1, 1] && m[0, 0] > m[2, 2] -> {
                    val s = sqrt(1f + m[0, 0] - m[1, 1] - m[2, 2]) * 2f
                    Quat(
                        0.25f * s,
                        (m[0, 1] + m[1, 0]) / s,
                        (m[0, 2] + m[2, 0]) / s,
                        (m[2, 1] - m[1, 2]) / s,
                    )
                }
                m[1, 1] > m[2, 2] -> {
                    val s = sqrt(1f + m[1, 1] - m[0, 0] - m[2, 2]) * 2f
                    Quat(
                        (m[0, 1] + m[1, 0]) / s,
                        0.25f * s,
                        (m[1, 2] + m[2, 1]) / s,
                        (m[0, 2] - m[2, 0]) / s,
                    )
                }
                else -> {
                    val s = sqrt(1f + m[2, 2] - m[0, 0] - m[1, 1]) * 2f
                    Quat(
                        (m[0, 2] + m[2, 0]) / s,
                        (m[1, 2] + m[2, 1]) / s,
                        0.25f * s,
                        (m[1, 0] - m[0, 1]) / s,
                    )
                }
            }
        return result.normalized()
    }

    /** Shortest arc rotating [from] onto [to] (both normalized internally). */
    public fun fromToRotation(
        from: Vec3,
        to: Vec3,
    ): Quat {
        val a = from.normalized()
        val b = to.normalized()
        val dot = a.dot(b)
        if (dot > 0.999999f) return Quat.IDENTITY
        if (dot < -0.999999f) {
            val axis = Vec3Ops.anyPerpendicular(a)
            return Quat.axisAngle(axis, MathKit.PI)
        }
        val axis = a.cross(b)
        return Quat(axis.x, axis.y, axis.z, 1f + dot).normalized()
    }

    /** Rotation whose -Z faces [forward] with [up] as close as possible to world up. */
    public fun lookRotation(
        forward: Vec3,
        up: Vec3 = Vec3.UNIT_Y,
    ): Quat {
        val zAxis = -forward.normalized()
        var xAxis = up.cross(zAxis)
        if (xAxis.lengthSquared() < 1e-8f) {
            xAxis = Vec3.UNIT_X.cross(zAxis)
        }
        xAxis = xAxis.normalized()
        val yAxis = zAxis.cross(xAxis)
        return fromMat3(Mat3.fromColumns(xAxis, yAxis, zAxis))
    }

    public fun angleBetween(
        a: Quat,
        b: Quat,
    ): Float {
        val dot = abs(a.normalized().dot(b.normalized())).coerceIn(0f, 1f)
        return 2f * acos(dot)
    }

    public fun nlerp(
        a: Quat,
        b: Quat,
        t: Float,
    ): Quat {
        val target = if (a.dot(b) < 0f) Quat(-b.x, -b.y, -b.z, -b.w) else b
        return Quat(
            a.x + (target.x - a.x) * t,
            a.y + (target.y - a.y) * t,
            a.z + (target.z - a.z) * t,
            a.w + (target.w - a.w) * t,
        ).normalized()
    }

    /** Spherical quadrangle interpolation through four control quaternions. */
    public fun squad(
        q0: Quat,
        q1: Quat,
        q2: Quat,
        q3: Quat,
        t: Float,
    ): Quat {
        fun inner(
            a: Quat,
            b: Quat,
            c: Quat,
        ): Quat {
            val inv = b.inverse()
            val log1 = log(inv * a)
            val log2 = log(inv * c)
            val sum =
                Vec3(
                    log1.x + log2.x,
                    log1.y + log2.y,
                    log1.z + log2.z,
                ) * -0.25f
            return b * exp(Quat(sum.x, sum.y, sum.z, 0f))
        }
        val s1 = inner(q0, q1, q2)
        val s2 = inner(q1, q2, q3)
        val a = q1.slerp(q2, t)
        val b = s1.slerp(s2, t)
        return a.slerp(b, 2f * t * (1f - t))
    }

    /** Quaternion logarithm: unit q -> (axis * theta/2, 0). */
    public fun log(q: Quat): Quat {
        val n = q.normalized()
        val vectorLength = sqrt(n.x * n.x + n.y * n.y + n.z * n.z)
        if (vectorLength < 1e-8f) return Quat(0f, 0f, 0f, 0f)
        val theta = atan2(vectorLength, n.w)
        val scale = theta / vectorLength
        return Quat(n.x * scale, n.y * scale, n.z * scale, 0f)
    }

    /** Quaternion exponential of a pure quaternion (x, y, z, 0). */
    public fun exp(q: Quat): Quat {
        val theta = sqrt(q.x * q.x + q.y * q.y + q.z * q.z)
        if (theta < 1e-8f) return Quat(q.x, q.y, q.z, 1f).normalized()
        val scale = sin(theta) / theta
        return Quat(q.x * scale, q.y * scale, q.z * scale, cos(theta))
    }

    public fun pow(
        q: Quat,
        exponent: Float,
    ): Quat {
        val logged = log(q)
        return exp(Quat(logged.x * exponent, logged.y * exponent, logged.z * exponent, 0f))
    }

    /** Angular velocity (rad/s, world axis) that rotates a to b in [dt] seconds. */
    public fun angularVelocity(
        a: Quat,
        b: Quat,
        dt: Float,
    ): Vec3 {
        require(dt > 0f) { "dt must be positive" }
        val delta = b * a.inverse()
        val logged = log(delta)
        return Vec3(logged.x, logged.y, logged.z) * (2f / dt)
    }

    /** Integrates angular velocity for dt: q' = exp(omega * dt / 2) * q. */
    public fun integrate(
        q: Quat,
        angularVelocity: Vec3,
        dt: Float,
    ): Quat {
        val half = angularVelocity * (dt * 0.5f)
        val delta = exp(Quat(half.x, half.y, half.z, 0f))
        return (delta * q).normalized()
    }
}

/** Mat4 extras: look-at, orthographic, inverse, decomposition, projections. */
public object Mat4Ops {
    public fun lookAt(
        eye: Vec3,
        target: Vec3,
        up: Vec3,
    ): Mat4 {
        val forward = (target - eye).normalized()
        val right = forward.cross(up).normalized()
        val trueUp = right.cross(forward)
        return Mat4.of(
            floatArrayOf(
                right.x,
                right.y,
                right.z,
                -right.dot(eye),
                trueUp.x,
                trueUp.y,
                trueUp.z,
                -trueUp.dot(eye),
                -forward.x,
                -forward.y,
                -forward.z,
                forward.dot(eye),
                0f,
                0f,
                0f,
                1f,
            ),
        )
    }

    public fun orthographic(
        left: Float,
        right: Float,
        bottom: Float,
        top: Float,
        near: Float,
        far: Float,
    ): Mat4 {
        require(right != left && top != bottom && far != near) { "degenerate orthographic frustum" }
        return Mat4.of(
            floatArrayOf(
                2f / (right - left),
                0f,
                0f,
                -(right + left) / (right - left),
                0f,
                2f / (top - bottom),
                0f,
                -(top + bottom) / (top - bottom),
                0f,
                0f,
                -2f / (far - near),
                -(far + near) / (far - near),
                0f,
                0f,
                0f,
                1f,
            ),
        )
    }

    /** General 4x4 inverse via the adjugate; throws when singular. */
    public fun inverse(m: Mat4): Mat4 {
        val a = m.toFloatArray()
        val inv = FloatArray(16)
        inv[0] = a[5] * a[10] * a[15] - a[5] * a[11] * a[14] - a[9] * a[6] * a[15] +
            a[9] * a[7] * a[14] + a[13] * a[6] * a[11] - a[13] * a[7] * a[10]
        inv[4] = -a[4] * a[10] * a[15] + a[4] * a[11] * a[14] + a[8] * a[6] * a[15] -
            a[8] * a[7] * a[14] - a[12] * a[6] * a[11] + a[12] * a[7] * a[10]
        inv[8] = a[4] * a[9] * a[15] - a[4] * a[11] * a[13] - a[8] * a[5] * a[15] +
            a[8] * a[7] * a[13] + a[12] * a[5] * a[11] - a[12] * a[7] * a[9]
        inv[12] = -a[4] * a[9] * a[14] + a[4] * a[10] * a[13] + a[8] * a[5] * a[14] -
            a[8] * a[6] * a[13] - a[12] * a[5] * a[10] + a[12] * a[6] * a[9]
        inv[1] = -a[1] * a[10] * a[15] + a[1] * a[11] * a[14] + a[9] * a[2] * a[15] -
            a[9] * a[3] * a[14] - a[13] * a[2] * a[11] + a[13] * a[3] * a[10]
        inv[5] = a[0] * a[10] * a[15] - a[0] * a[11] * a[14] - a[8] * a[2] * a[15] +
            a[8] * a[3] * a[14] + a[12] * a[2] * a[11] - a[12] * a[3] * a[10]
        inv[9] = -a[0] * a[9] * a[15] + a[0] * a[11] * a[13] + a[8] * a[1] * a[15] -
            a[8] * a[3] * a[13] - a[12] * a[1] * a[11] + a[12] * a[3] * a[9]
        inv[13] = a[0] * a[9] * a[14] - a[0] * a[10] * a[13] - a[8] * a[1] * a[14] +
            a[8] * a[2] * a[13] + a[12] * a[1] * a[10] - a[12] * a[2] * a[9]
        inv[2] = a[1] * a[6] * a[15] - a[1] * a[7] * a[14] - a[5] * a[2] * a[15] +
            a[5] * a[3] * a[14] + a[13] * a[2] * a[7] - a[13] * a[3] * a[6]
        inv[6] = -a[0] * a[6] * a[15] + a[0] * a[7] * a[14] + a[4] * a[2] * a[15] -
            a[4] * a[3] * a[14] - a[12] * a[2] * a[7] + a[12] * a[3] * a[6]
        inv[10] = a[0] * a[5] * a[15] - a[0] * a[7] * a[13] - a[4] * a[1] * a[15] +
            a[4] * a[3] * a[13] + a[12] * a[1] * a[7] - a[12] * a[3] * a[5]
        inv[14] = -a[0] * a[5] * a[14] + a[0] * a[6] * a[13] + a[4] * a[1] * a[14] -
            a[4] * a[2] * a[13] - a[12] * a[1] * a[6] + a[12] * a[2] * a[5]
        inv[3] = -a[1] * a[6] * a[11] + a[1] * a[7] * a[10] + a[5] * a[2] * a[11] -
            a[5] * a[3] * a[10] - a[9] * a[2] * a[7] + a[9] * a[3] * a[6]
        inv[7] = a[0] * a[6] * a[11] - a[0] * a[7] * a[10] - a[4] * a[2] * a[11] +
            a[4] * a[3] * a[10] + a[8] * a[2] * a[7] - a[8] * a[3] * a[6]
        inv[11] = -a[0] * a[5] * a[11] + a[0] * a[7] * a[9] + a[4] * a[1] * a[11] -
            a[4] * a[3] * a[9] - a[8] * a[1] * a[7] + a[8] * a[3] * a[5]
        inv[15] = a[0] * a[5] * a[10] - a[0] * a[6] * a[9] - a[4] * a[1] * a[10] +
            a[4] * a[2] * a[9] + a[8] * a[1] * a[6] - a[8] * a[2] * a[5]
        var det = a[0] * inv[0] + a[1] * inv[4] + a[2] * inv[8] + a[3] * inv[12]
        require(abs(det) > 1e-12f) { "Mat4 is singular" }
        det = 1f / det
        for (i in 0 until 16) inv[i] *= det
        return Mat4.of(inv)
    }

    public fun determinant(m: Mat4): Float {
        val asMatrix = Matrix.of(4, 4, DoubleArray(16) { m[it / 4, it % 4].toDouble() })
        return asMatrix.determinant().toFloat()
    }

    /** Decomposes an affine matrix into translation, rotation, scale (no shear). */
    public fun decompose(m: Mat4): Transform {
        val translation = Vec3(m[0, 3], m[1, 3], m[2, 3])
        val column0 = Vec3(m[0, 0], m[1, 0], m[2, 0])
        val column1 = Vec3(m[0, 1], m[1, 1], m[2, 1])
        val column2 = Vec3(m[0, 2], m[1, 2], m[2, 2])
        var scaleX = column0.length()
        val scaleY = column1.length()
        val scaleZ = column2.length()
        val rotationMatrix = Mat3.fromMat4(m)
        if (rotationMatrix.determinant() < 0f) scaleX = -scaleX
        val normalized =
            Mat3.fromColumns(
                column0 / scaleX,
                column1 / scaleY,
                column2 / scaleZ,
            )
        return Transform(
            position = translation,
            rotation = QuatOps.fromMat3(normalized),
            scale = Vec3(scaleX, scaleY, scaleZ),
        )
    }

    public fun transformVec4(
        m: Mat4,
        v: Vec4,
    ): Vec4 =
        Vec4(
            m[0, 0] * v.x + m[0, 1] * v.y + m[0, 2] * v.z + m[0, 3] * v.w,
            m[1, 0] * v.x + m[1, 1] * v.y + m[1, 2] * v.z + m[1, 3] * v.w,
            m[2, 0] * v.x + m[2, 1] * v.y + m[2, 2] * v.z + m[2, 3] * v.w,
            m[3, 0] * v.x + m[3, 1] * v.y + m[3, 2] * v.z + m[3, 3] * v.w,
        )

    /** Reversed-Z perspective (depth 1 at near, 0 at far) for precision. */
    public fun perspectiveReversedZ(
        fovYRadians: Float,
        aspect: Float,
        near: Float,
    ): Mat4 {
        require(aspect > 0f && near > 0f) { "bad reversed-Z parameters" }
        val f = 1f / kotlin.math.tan(fovYRadians * 0.5f)
        return Mat4.of(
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
                0f,
                near,
                0f,
                0f,
                -1f,
                0f,
            ),
        )
    }

    /** Oblique near-plane projection (portal / reflection clipping). */
    public fun obliqueProjection(
        projection: Mat4,
        clipPlaneViewSpace: Plane,
    ): Mat4 {
        val q =
            Vec4(
                (signOf(clipPlaneViewSpace.normal.x) + projection[0, 2]) / projection[0, 0],
                (signOf(clipPlaneViewSpace.normal.y) + projection[1, 2]) / projection[1, 1],
                -1f,
                (1f + projection[2, 2]) / projection[2, 3],
            )
        val plane =
            Vec4(
                clipPlaneViewSpace.normal.x,
                clipPlaneViewSpace.normal.y,
                clipPlaneViewSpace.normal.z,
                -clipPlaneViewSpace.distance,
            )
        val scale = 2f / plane.dot(q)
        val elements = projection.toFloatArray()
        elements[8] = plane.x * scale - elements[12]
        elements[9] = plane.y * scale - elements[13]
        elements[10] = plane.z * scale - elements[14]
        elements[11] = plane.w * scale - elements[15]
        return Mat4.of(elements)
    }

    private fun signOf(v: Float): Float =
        when {
            v > 0f -> 1f
            v < 0f -> -1f
            else -> 0f
        }
}

/** Dual quaternion for rigid transforms (skinning without candy-wrapper artifacts). */
public class DualQuat(
    public val real: Quat,
    public val dual: Quat,
) {
    public operator fun times(other: DualQuat): DualQuat {
        val realPart = real * other.real
        val dualPart = addQuats(real * other.dual, dual * other.real)
        return DualQuat(realPart, dualPart)
    }

    public fun normalized(): DualQuat {
        val length = real.length()
        require(length > 0f) { "cannot normalize zero dual quaternion" }
        val realNormalized = Quat(real.x / length, real.y / length, real.z / length, real.w / length)
        val dot = real.dot(dual) / (length * length)
        val dualNormalized =
            Quat(
                dual.x / length - realNormalized.x * dot,
                dual.y / length - realNormalized.y * dot,
                dual.z / length - realNormalized.z * dot,
                dual.w / length - realNormalized.w * dot,
            )
        return DualQuat(realNormalized, dualNormalized)
    }

    public fun transformPoint(p: Vec3): Vec3 {
        val normalized = normalized()
        val rotated = normalized.real.rotate(p)
        val translation = extractTranslation(normalized)
        return rotated + translation
    }

    public fun toTransform(): Transform {
        val normalized = normalized()
        return Transform(
            position = extractTranslation(normalized),
            rotation = normalized.real,
            scale = Vec3.ONE,
        )
    }

    public fun blend(
        other: DualQuat,
        t: Float,
    ): DualQuat {
        val sign = if (real.dot(other.real) < 0f) -1f else 1f
        val blendedReal =
            Quat(
                real.x + (sign * other.real.x - real.x) * t,
                real.y + (sign * other.real.y - real.y) * t,
                real.z + (sign * other.real.z - real.z) * t,
                real.w + (sign * other.real.w - real.w) * t,
            )
        val blendedDual =
            Quat(
                dual.x + (sign * other.dual.x - dual.x) * t,
                dual.y + (sign * other.dual.y - dual.y) * t,
                dual.z + (sign * other.dual.z - dual.z) * t,
                dual.w + (sign * other.dual.w - dual.w) * t,
            )
        return DualQuat(blendedReal, blendedDual).normalized()
    }

    public companion object {
        public val IDENTITY: DualQuat = DualQuat(Quat.IDENTITY, Quat(0f, 0f, 0f, 0f))

        public fun fromTransform(transform: Transform): DualQuat {
            val t = transform.position
            val translationQuat = Quat(t.x, t.y, t.z, 0f)
            val dual = scaleQuat(translationQuat * transform.rotation, 0.5f)
            return DualQuat(transform.rotation, dual)
        }

        private fun addQuats(
            a: Quat,
            b: Quat,
        ): Quat = Quat(a.x + b.x, a.y + b.y, a.z + b.z, a.w + b.w)

        private fun scaleQuat(
            q: Quat,
            scale: Float,
        ): Quat = Quat(q.x * scale, q.y * scale, q.z * scale, q.w * scale)

        private fun extractTranslation(dq: DualQuat): Vec3 {
            val t = scaleQuat(dq.dual * dq.real.conjugate(), 2f)
            return Vec3(t.x, t.y, t.z)
        }
    }
}
