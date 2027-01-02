package dev.ma3d.math

// Wave 9 depth: rotation as a first-class deterministic citizen. Wave 8
// gave the simulation Fixed32 vectors but left orientation visual-only in
// 2D and gameplay-driven in 3D; this file is the missing algebra the
// oriented physics core, the animation graph and rollback all share:
//   * DetRot2   — a unit (cos, sin) pair, cheaper and stabler than an angle
//                 when composing thousands of body transforms per tick;
//   * FixedQuat — unit quaternion in Q16.16 with slerp, angular-velocity
//                 integration and matrix conversion, integer math only;
//   * FixedMat3 — row-major 3x3 for inertia tensors and basis changes;
//   * DetTransform2 / DetTransform3 — pose values that snapshot and hash;
//   * InertiaTensor3 — full symmetric tensor with parallel-axis shifts, so
//                 compound bodies and ragdoll links agree across peers.
// Every operation is Fixed32 arithmetic with a fixed evaluation order: the
// same inputs produce the same bits on every peer and in the Rust mirror.

/**
 * Unit 2D rotation stored as (cos, sin). Composing rotations is four
 * multiplies and never needs angle wrapping; [angle] is only for authoring,
 * limits and diagnostics. Instances are expected to stay near unit length:
 * [normalized] renormalizes after long composition chains.
 */
public data class DetRot2(
    public val cos: Fixed32,
    public val sin: Fixed32,
) {
    public fun rotate(vector: FixedVec2): FixedVec2 =
        FixedVec2(
            cos * vector.x - sin * vector.y,
            sin * vector.x + cos * vector.y,
        )

    /** Inverse rotation (transpose): rotates by the negated angle. */
    public fun inverseRotate(vector: FixedVec2): FixedVec2 =
        FixedVec2(
            cos * vector.x + sin * vector.y,
            -sin * vector.x + cos * vector.y,
        )

    /** Composition: applies [other] first, then this rotation. */
    public operator fun times(other: DetRot2): DetRot2 =
        DetRot2(
            cos * other.cos - sin * other.sin,
            sin * other.cos + cos * other.sin,
        )

    public fun inverse(): DetRot2 = DetRot2(cos, -sin)

    public fun lengthSquared(): Fixed32 = cos * cos + sin * sin

    public fun normalized(): DetRot2 {
        val length = lengthSquared().sqrt()
        require(length.raw > 0) { "cannot normalize a zero DetRot2" }
        return DetRot2(cos / length, sin / length)
    }

    /** Angle in [-PI, PI). Diagnostics and joint limits only. */
    public fun angle(): Fixed32 = FixedTrig.atan2(sin, cos)

    /** The local X axis in world space. */
    public fun axisX(): FixedVec2 = FixedVec2(cos, sin)

    /** The local Y axis in world space. */
    public fun axisY(): FixedVec2 = FixedVec2(-sin, cos)

    /**
     * Shortest-arc interpolation. Uses normalized lerp, which is exact at
     * the endpoints and monotonic in between; for the small angles poses
     * blend over, the speed distortion is below one fixed-point ulp band.
     */
    public fun slerp(
        other: DetRot2,
        t: Fixed32,
    ): DetRot2 {
        val clamped = t.coerceIn(Fixed32.ZERO, Fixed32.ONE)
        val dot = cos * other.cos + sin * other.sin
        val target = if (dot.raw < 0) DetRot2(-other.cos, -other.sin) else other
        val blended =
            DetRot2(
                cos + (target.cos - cos) * clamped,
                sin + (target.sin - sin) * clamped,
            )
        return if (blended.lengthSquared().raw == 0) this else blended.normalized()
    }

    /** Signed smallest angle from this rotation to [other], in [-PI, PI). */
    public fun angleTo(other: DetRot2): Fixed32 {
        val relative = inverse() * other
        return relative.angle()
    }

    /** Integrates an angular velocity (rad/s) for [dt] seconds. */
    public fun integrate(
        angularVelocity: Fixed32,
        dt: Fixed32,
    ): DetRot2 = (fromAngle(angularVelocity * dt) * this).normalized()

    public fun hashInto(
        hash: DetHash64,
        tag: Int,
    ): DetHash64 = hash.mixFixed(tag, cos).mixFixed(tag + 1, sin)

    public companion object {
        public val IDENTITY: DetRot2 = DetRot2(Fixed32.ONE, Fixed32.ZERO)

        public fun fromAngle(angle: Fixed32): DetRot2 = DetRot2(FixedTrig.cos(angle), FixedTrig.sin(angle))

        /** Rotation taking unit [from] to unit [to]; opposite vectors pick +90 degrees. */
        public fun between(
            from: FixedVec2,
            to: FixedVec2,
        ): DetRot2 {
            val a = from.normalizedOrZero()
            val b = to.normalizedOrZero()
            require(a.lengthSquared().raw > 0 && b.lengthSquared().raw > 0) { "DetRot2.between needs non-zero vectors" }
            val dot = a.dot(b)
            val cross = a.cross(b)
            if (dot < -Fixed32.ofDouble(0.9999)) return DetRot2(Fixed32.ZERO, Fixed32.ONE)
            return DetRot2(dot, cross).normalized()
        }
    }
}

/** Angle helpers that never leave fixed point and never wrap ambiguously. */
public object DetAngles {
    /** Smallest signed difference `to - from`, wrapped into [-PI, PI). */
    public fun difference(
        from: Fixed32,
        to: Fixed32,
    ): Fixed32 = FixedTrig.wrapAngle(to - from)

    /** Shortest-arc angle interpolation; result wrapped into [-PI, PI). */
    public fun lerp(
        from: Fixed32,
        to: Fixed32,
        t: Fixed32,
    ): Fixed32 {
        val clamped = t.coerceIn(Fixed32.ZERO, Fixed32.ONE)
        return FixedTrig.wrapAngle(from + difference(from, to) * clamped)
    }

    /** Moves [current] toward [target] by at most [maxStep] radians (shortest arc). */
    public fun moveTowards(
        current: Fixed32,
        target: Fixed32,
        maxStep: Fixed32,
    ): Fixed32 {
        require(maxStep.raw >= 0) { "maxStep must be >= 0" }
        val delta = difference(current, target)
        val step = delta.coerceIn(-maxStep, maxStep)
        return FixedTrig.wrapAngle(current + step)
    }

    /**
     * Clamps [angle] into `[center - halfRange, center + halfRange]` along
     * the shortest arc from [center]. Joint limits use this so a hinge
     * authored near +/-PI does not flip across the wrap.
     */
    public fun clampAround(
        angle: Fixed32,
        center: Fixed32,
        halfRange: Fixed32,
    ): Fixed32 {
        require(halfRange.raw >= 0) { "halfRange must be >= 0" }
        val offset = difference(center, angle).coerceIn(-halfRange, halfRange)
        return FixedTrig.wrapAngle(center + offset)
    }

    /** True when [angle] lies within [halfRange] of [center] on the shortest arc. */
    public fun isWithin(
        angle: Fixed32,
        center: Fixed32,
        halfRange: Fixed32,
    ): Boolean = difference(center, angle).abs() <= halfRange

    /**
     * Exponential angle damping with a rational factor `dt / (dt + tau)`:
     * frame-rate independent in the limit, integer-only, and never
     * overshoots, which is what camera and aim smoothing in lockstep need.
     */
    public fun damp(
        current: Fixed32,
        target: Fixed32,
        tau: Fixed32,
        dt: Fixed32,
    ): Fixed32 {
        require(tau.raw > 0 && dt.raw >= 0) { "tau must be > 0 and dt >= 0" }
        val factor = dt / (dt + tau)
        return lerp(current, target, factor)
    }
}

/**
 * Row-major 3x3 fixed-point matrix. Used for inertia tensors, basis
 * changes and oriented-box axes; gameplay transforms prefer [FixedQuat]
 * plus [DetTransform3] because they renormalize cleanly.
 */
public data class FixedMat3(
    public val m00: Fixed32,
    public val m01: Fixed32,
    public val m02: Fixed32,
    public val m10: Fixed32,
    public val m11: Fixed32,
    public val m12: Fixed32,
    public val m20: Fixed32,
    public val m21: Fixed32,
    public val m22: Fixed32,
) {
    public fun row(index: Int): FixedVec3 =
        when (index) {
            0 -> FixedVec3(m00, m01, m02)
            1 -> FixedVec3(m10, m11, m12)
            2 -> FixedVec3(m20, m21, m22)
            else -> throw IllegalArgumentException("row index out of range: $index")
        }

    public fun column(index: Int): FixedVec3 =
        when (index) {
            0 -> FixedVec3(m00, m10, m20)
            1 -> FixedVec3(m01, m11, m21)
            2 -> FixedVec3(m02, m12, m22)
            else -> throw IllegalArgumentException("column index out of range: $index")
        }

    public operator fun times(vector: FixedVec3): FixedVec3 =
        FixedVec3(
            m00 * vector.x + m01 * vector.y + m02 * vector.z,
            m10 * vector.x + m11 * vector.y + m12 * vector.z,
            m20 * vector.x + m21 * vector.y + m22 * vector.z,
        )

    /** Matrix product: applies [other] first, then this matrix. */
    public operator fun times(other: FixedMat3): FixedMat3 {
        fun entry(
            r: Int,
            c: Int,
        ): Fixed32 = row(r).dot(other.column(c))
        return FixedMat3(
            entry(0, 0),
            entry(0, 1),
            entry(0, 2),
            entry(1, 0),
            entry(1, 1),
            entry(1, 2),
            entry(2, 0),
            entry(2, 1),
            entry(2, 2),
        )
    }

    public operator fun plus(other: FixedMat3): FixedMat3 =
        FixedMat3(
            m00 + other.m00,
            m01 + other.m01,
            m02 + other.m02,
            m10 + other.m10,
            m11 + other.m11,
            m12 + other.m12,
            m20 + other.m20,
            m21 + other.m21,
            m22 + other.m22,
        )

    public operator fun times(scale: Fixed32): FixedMat3 =
        FixedMat3(
            m00 * scale,
            m01 * scale,
            m02 * scale,
            m10 * scale,
            m11 * scale,
            m12 * scale,
            m20 * scale,
            m21 * scale,
            m22 * scale,
        )

    public fun transpose(): FixedMat3 =
        FixedMat3(
            m00,
            m10,
            m20,
            m01,
            m11,
            m21,
            m02,
            m12,
            m22,
        )

    public fun trace(): Fixed32 = m00 + m11 + m22

    public fun determinant(): Fixed32 =
        m00 * (m11 * m22 - m12 * m21) -
            m01 * (m10 * m22 - m12 * m20) +
            m02 * (m10 * m21 - m11 * m20)

    /**
     * General inverse via the adjugate; rejects singular matrices. The
     * matrix is first scaled by its largest entry, so tiny-but-valid
     * matrices (small-body inertia tensors, determinant ~1e-7) invert
     * instead of tripping an absolute epsilon.
     */
    public fun inverse(): FixedMat3 {
        val entries = listOf(m00, m01, m02, m10, m11, m12, m20, m21, m22)
        val scale = entries.maxOf { it.abs() }
        require(scale.raw > 0) { "FixedMat3 is singular" }
        val scaled = this * (Fixed32.ONE / scale)
        val det = scaled.determinant()
        require(det.abs() > Fixed32.ofDouble(0.000001)) { "FixedMat3 is singular" }
        val invDet = Fixed32.ONE / det / scale
        val m00 = scaled.m00
        val m01 = scaled.m01
        val m02 = scaled.m02
        val m10 = scaled.m10
        val m11 = scaled.m11
        val m12 = scaled.m12
        val m20 = scaled.m20
        val m21 = scaled.m21
        val m22 = scaled.m22
        return FixedMat3(
            (m11 * m22 - m12 * m21) * invDet,
            (m02 * m21 - m01 * m22) * invDet,
            (m01 * m12 - m02 * m11) * invDet,
            (m12 * m20 - m10 * m22) * invDet,
            (m00 * m22 - m02 * m20) * invDet,
            (m02 * m10 - m00 * m12) * invDet,
            (m10 * m21 - m11 * m20) * invDet,
            (m01 * m20 - m00 * m21) * invDet,
            (m00 * m11 - m01 * m10) * invDet,
        )
    }

    /**
     * Gram-Schmidt orthonormalization of the columns, in fixed order.
     * Long chains of composed rotations drift; this pulls a basis back to
     * orthonormal without any peer-dependent branching.
     */
    public fun orthonormalized(): FixedMat3 {
        val x = column(0).normalizedOrZero()
        require(x.lengthSquared().raw > 0) { "cannot orthonormalize a zero basis" }
        val yRaw = column(1) - x * x.dot(column(1))
        val y = yRaw.normalizedOrZero()
        require(y.lengthSquared().raw > 0) { "basis columns are parallel" }
        val z = x.cross(y)
        return fromColumns(x, y, z)
    }

    /** Largest deviation of `M * M^T` from identity; zero for a pure rotation. */
    public fun orthonormalityError(): Fixed32 {
        val product = this * transpose()
        var worst = Fixed32.ZERO
        for (r in 0..2) {
            for (c in 0..2) {
                val expected = if (r == c) Fixed32.ONE else Fixed32.ZERO
                val error = (product.row(r).component(c) - expected).abs()
                if (error > worst) worst = error
            }
        }
        return worst
    }

    public fun hashInto(
        hash: DetHash64,
        tag: Int,
    ): DetHash64 {
        var result = hash
        val entries = listOf(m00, m01, m02, m10, m11, m12, m20, m21, m22)
        for ((index, entry) in entries.withIndex()) {
            result = result.mixFixed(tag + index, entry)
        }
        return result
    }

    public companion object {
        public val IDENTITY: FixedMat3 =
            FixedMat3(
                Fixed32.ONE,
                Fixed32.ZERO,
                Fixed32.ZERO,
                Fixed32.ZERO,
                Fixed32.ONE,
                Fixed32.ZERO,
                Fixed32.ZERO,
                Fixed32.ZERO,
                Fixed32.ONE,
            )
        public val ZERO: FixedMat3 =
            FixedMat3(
                Fixed32.ZERO,
                Fixed32.ZERO,
                Fixed32.ZERO,
                Fixed32.ZERO,
                Fixed32.ZERO,
                Fixed32.ZERO,
                Fixed32.ZERO,
                Fixed32.ZERO,
                Fixed32.ZERO,
            )

        public fun diagonal(
            x: Fixed32,
            y: Fixed32,
            z: Fixed32,
        ): FixedMat3 =
            FixedMat3(
                x,
                Fixed32.ZERO,
                Fixed32.ZERO,
                Fixed32.ZERO,
                y,
                Fixed32.ZERO,
                Fixed32.ZERO,
                Fixed32.ZERO,
                z,
            )

        public fun fromColumns(
            x: FixedVec3,
            y: FixedVec3,
            z: FixedVec3,
        ): FixedMat3 =
            FixedMat3(
                x.x,
                y.x,
                z.x,
                x.y,
                y.y,
                z.y,
                x.z,
                y.z,
                z.z,
            )

        /** Outer product `a * b^T`. */
        public fun outer(
            a: FixedVec3,
            b: FixedVec3,
        ): FixedMat3 =
            FixedMat3(
                a.x * b.x,
                a.x * b.y,
                a.x * b.z,
                a.y * b.x,
                a.y * b.y,
                a.y * b.z,
                a.z * b.x,
                a.z * b.y,
                a.z * b.z,
            )
    }
}

/** Component access by index for fixed vectors (0=x, 1=y, 2=z). */
public fun FixedVec3.component(index: Int): Fixed32 =
    when (index) {
        0 -> x
        1 -> y
        2 -> z
        else -> throw IllegalArgumentException("component index out of range: $index")
    }

/** Component access by index for fixed 2D vectors (0=x, 1=y). */
public fun FixedVec2.component(index: Int): Fixed32 =
    when (index) {
        0 -> x
        1 -> y
        else -> throw IllegalArgumentException("component index out of range: $index")
    }

/**
 * Unit quaternion in fixed point, stored (x, y, z, w). Multiplication
 * applies the right operand first, matching [Quat] and the Rust mirror.
 * This is the orientation type of the deterministic 3D core: bodies,
 * ragdoll links and animated bones in lockstep all carry one.
 */
public data class FixedQuat(
    public val x: Fixed32,
    public val y: Fixed32,
    public val z: Fixed32,
    public val w: Fixed32,
) {
    public operator fun times(other: FixedQuat): FixedQuat =
        FixedQuat(
            w * other.x + x * other.w + y * other.z - z * other.y,
            w * other.y - x * other.z + y * other.w + z * other.x,
            w * other.z + x * other.y - y * other.x + z * other.w,
            w * other.w - x * other.x - y * other.y - z * other.z,
        )

    public operator fun unaryMinus(): FixedQuat = FixedQuat(-x, -y, -z, -w)

    public fun conjugate(): FixedQuat = FixedQuat(-x, -y, -z, w)

    public fun dot(other: FixedQuat): Fixed32 = x * other.x + y * other.y + z * other.z + w * other.w

    public fun lengthSquared(): Fixed32 = dot(this)

    public fun normalized(): FixedQuat {
        val length = lengthSquared().sqrt()
        require(length.raw > 0) { "cannot normalize a zero FixedQuat" }
        return FixedQuat(x / length, y / length, z / length, w / length)
    }

    /** Inverse rotation; assumes unit length (renormalizes defensively). */
    public fun inverse(): FixedQuat = conjugate().normalized()

    public fun vectorPart(): FixedVec3 = FixedVec3(x, y, z)

    /** Rotates [vector] by this quaternion. */
    public fun rotate(vector: FixedVec3): FixedVec3 {
        val q = vectorPart()
        val inner = q.cross(vector) + vector * w
        return vector + q.cross(inner) * Fixed32.ofInt(2)
    }

    /** Rotates [vector] by the inverse of this quaternion. */
    public fun inverseRotate(vector: FixedVec3): FixedVec3 = conjugate().rotate(vector)

    public fun toMat3(): FixedMat3 {
        val xx = x * x
        val yy = y * y
        val zz = z * z
        val xy = x * y
        val xz = x * z
        val yz = y * z
        val wx = w * x
        val wy = w * y
        val wz = w * z
        val two = Fixed32.ofInt(2)
        return FixedMat3(
            Fixed32.ONE - two * (yy + zz),
            two * (xy - wz),
            two * (xz + wy),
            two * (xy + wz),
            Fixed32.ONE - two * (xx + zz),
            two * (yz - wx),
            two * (xz - wy),
            two * (yz + wx),
            Fixed32.ONE - two * (xx + yy),
        )
    }

    /** Local axes in world space: the columns of [toMat3]. */
    public fun axisX(): FixedVec3 = rotate(FixedVec3.of(1.0, 0.0, 0.0))

    public fun axisY(): FixedVec3 = rotate(FixedVec3.of(0.0, 1.0, 0.0))

    public fun axisZ(): FixedVec3 = rotate(FixedVec3.of(0.0, 0.0, 1.0))

    /**
     * Spherical interpolation along the shortest arc. Falls back to
     * normalized lerp for near-parallel inputs where `sin(theta)` would
     * lose all fixed-point precision.
     */
    public fun slerp(
        other: FixedQuat,
        t: Fixed32,
    ): FixedQuat {
        val clamped = t.coerceIn(Fixed32.ZERO, Fixed32.ONE)
        var target = other
        var dot = dot(other)
        if (dot.raw < 0) {
            target = -other
            dot = -dot
        }
        if (dot > Fixed32.ofDouble(0.9995)) return nlerp(target, clamped)
        val theta = FixedTrig.acos(dot.coerceIn(-Fixed32.ONE, Fixed32.ONE))
        val sinTheta = FixedTrig.sin(theta)
        if (sinTheta.raw == 0) return this
        val weightA = FixedTrig.sin((Fixed32.ONE - clamped) * theta) / sinTheta
        val weightB = FixedTrig.sin(clamped * theta) / sinTheta
        return FixedQuat(
            x * weightA + target.x * weightB,
            y * weightA + target.y * weightB,
            z * weightA + target.z * weightB,
            w * weightA + target.w * weightB,
        ).normalized()
    }

    /** Normalized lerp (shortest arc); cheaper than [slerp], uneven speed. */
    public fun nlerp(
        other: FixedQuat,
        t: Fixed32,
    ): FixedQuat {
        val clamped = t.coerceIn(Fixed32.ZERO, Fixed32.ONE)
        val target = if (dot(other).raw < 0) -other else other
        val blended =
            FixedQuat(
                x + (target.x - x) * clamped,
                y + (target.y - y) * clamped,
                z + (target.z - z) * clamped,
                w + (target.w - w) * clamped,
            )
        return if (blended.lengthSquared().raw == 0) this else blended.normalized()
    }

    /** Smallest angle between the two orientations, in [0, PI]. */
    public fun angleTo(other: FixedQuat): Fixed32 {
        val dot = dot(other).abs().coerceIn(Fixed32.ZERO, Fixed32.ONE)
        return FixedTrig.acos(dot) * Fixed32.ofInt(2)
    }

    /**
     * Integrates a world-space angular velocity (rad/s) for [dt] seconds
     * with the exact exponential map of the step, then renormalizes. The
     * exponential map keeps fast spinners from shrinking or precessing the
     * way a first-order `q + 0.5 * omega * q * dt` step does.
     */
    public fun integrate(
        angularVelocity: FixedVec3,
        dt: Fixed32,
    ): FixedQuat {
        val speed = angularVelocity.length()
        if (speed.raw == 0 || dt.raw == 0) return this
        val angle = speed * dt
        val delta = axisAngle(angularVelocity * (Fixed32.ONE / speed), angle)
        return (delta * this).normalized()
    }

    /** Angular velocity (rad/s) that rotates this orientation to [other] in [dt]. */
    public fun angularVelocityTo(
        other: FixedQuat,
        dt: Fixed32,
    ): FixedVec3 {
        require(dt.raw > 0) { "dt must be > 0" }
        val relative = other * inverse()
        val signed = if (relative.w.raw < 0) -relative else relative
        val vector = signed.vectorPart()
        val vectorLength = vector.length()
        if (vectorLength.raw == 0) return FixedVec3.ZERO
        val angle = FixedTrig.atan2(vectorLength, signed.w) * Fixed32.ofInt(2)
        val axis = vector * (Fixed32.ONE / vectorLength)
        return axis * (angle / dt)
    }

    /** Swing/twist split around [axis]: returns (swing, twist). */
    public fun swingTwist(axis: FixedVec3): Pair<FixedQuat, FixedQuat> {
        val unitAxis = axis.normalizedOrZero()
        require(unitAxis.lengthSquared().raw > 0) { "swingTwist axis must be non-zero" }
        val projection = unitAxis * vectorPart().dot(unitAxis)
        val twistRaw = FixedQuat(projection.x, projection.y, projection.z, w)
        val twist = if (twistRaw.lengthSquared().raw == 0) IDENTITY else twistRaw.normalized()
        val swing = (this * twist.inverse()).normalized()
        return swing to twist
    }

    public fun hashInto(
        hash: DetHash64,
        tag: Int,
    ): DetHash64 =
        hash
            .mixFixed(tag, x)
            .mixFixed(tag + 1, y)
            .mixFixed(tag + 2, z)
            .mixFixed(tag + 3, w)

    public companion object {
        public val IDENTITY: FixedQuat = FixedQuat(Fixed32.ZERO, Fixed32.ZERO, Fixed32.ZERO, Fixed32.ONE)

        public fun axisAngle(
            axis: FixedVec3,
            angle: Fixed32,
        ): FixedQuat {
            val unit = axis.normalizedOrZero()
            require(unit.lengthSquared().raw > 0) { "axisAngle axis must be non-zero" }
            val half = angle * Fixed32.HALF
            val s = FixedTrig.sin(half)
            return FixedQuat(unit.x * s, unit.y * s, unit.z * s, FixedTrig.cos(half)).normalized()
        }

        /** Yaw (Y) then pitch (X) then roll (Z), the authoring convention. */
        public fun fromEulerYawPitchRoll(
            yaw: Fixed32,
            pitch: Fixed32,
            roll: Fixed32,
        ): FixedQuat {
            val qYaw = axisAngle(FixedVec3.of(0.0, 1.0, 0.0), yaw)
            val qPitch = axisAngle(FixedVec3.of(1.0, 0.0, 0.0), pitch)
            val qRoll = axisAngle(FixedVec3.of(0.0, 0.0, 1.0), roll)
            return (qYaw * qPitch * qRoll).normalized()
        }

        /** Rotation taking unit [from] to unit [to] along the shortest arc. */
        public fun between(
            from: FixedVec3,
            to: FixedVec3,
        ): FixedQuat {
            val a = from.normalizedOrZero()
            val b = to.normalizedOrZero()
            require(a.lengthSquared().raw > 0 && b.lengthSquared().raw > 0) { "FixedQuat.between needs non-zero vectors" }
            val dot = a.dot(b)
            if (dot < -Fixed32.ofDouble(0.9999)) {
                val axis = arbitraryPerpendicular(a)
                return axisAngle(axis, FixedTrig.PI)
            }
            val cross = a.cross(b)
            return FixedQuat(cross.x, cross.y, cross.z, Fixed32.ONE + dot).normalized()
        }

        /** Deterministic perpendicular: picks the least-aligned world axis. */
        public fun arbitraryPerpendicular(direction: FixedVec3): FixedVec3 {
            val unit = direction.normalizedOrZero()
            val ax = unit.x.abs()
            val ay = unit.y.abs()
            val az = unit.z.abs()
            val basis =
                when {
                    ax <= ay && ax <= az -> FixedVec3.of(1.0, 0.0, 0.0)
                    ay <= az -> FixedVec3.of(0.0, 1.0, 0.0)
                    else -> FixedVec3.of(0.0, 0.0, 1.0)
                }
            return unit.cross(basis).normalizedOrZero()
        }

        /** Quaternion from an orthonormal basis matrix (columns are axes). */
        public fun fromMat3(matrix: FixedMat3): FixedQuat {
            val trace = matrix.trace()
            val result =
                when {
                    trace.raw > 0 -> {
                        val s = (trace + Fixed32.ONE).sqrt() * Fixed32.ofInt(2)
                        FixedQuat(
                            (matrix.m21 - matrix.m12) / s,
                            (matrix.m02 - matrix.m20) / s,
                            (matrix.m10 - matrix.m01) / s,
                            s * Fixed32.ofDouble(0.25),
                        )
                    }
                    matrix.m00 > matrix.m11 && matrix.m00 > matrix.m22 -> {
                        val s = (Fixed32.ONE + matrix.m00 - matrix.m11 - matrix.m22).sqrt() * Fixed32.ofInt(2)
                        FixedQuat(
                            s * Fixed32.ofDouble(0.25),
                            (matrix.m01 + matrix.m10) / s,
                            (matrix.m02 + matrix.m20) / s,
                            (matrix.m21 - matrix.m12) / s,
                        )
                    }
                    matrix.m11 > matrix.m22 -> {
                        val s = (Fixed32.ONE + matrix.m11 - matrix.m00 - matrix.m22).sqrt() * Fixed32.ofInt(2)
                        FixedQuat(
                            (matrix.m01 + matrix.m10) / s,
                            s * Fixed32.ofDouble(0.25),
                            (matrix.m12 + matrix.m21) / s,
                            (matrix.m02 - matrix.m20) / s,
                        )
                    }
                    else -> {
                        val s = (Fixed32.ONE + matrix.m22 - matrix.m00 - matrix.m11).sqrt() * Fixed32.ofInt(2)
                        FixedQuat(
                            (matrix.m02 + matrix.m20) / s,
                            (matrix.m12 + matrix.m21) / s,
                            s * Fixed32.ofDouble(0.25),
                            (matrix.m10 - matrix.m01) / s,
                        )
                    }
                }
            return result.normalized()
        }
    }
}

/** Deterministic 2D pose: position plus [DetRot2]. Snapshots and hashes as a value. */
public data class DetTransform2(
    public val position: FixedVec2 = FixedVec2.ZERO,
    public val rotation: DetRot2 = DetRot2.IDENTITY,
) {
    public fun applyPoint(local: FixedVec2): FixedVec2 = position + rotation.rotate(local)

    public fun applyVector(local: FixedVec2): FixedVec2 = rotation.rotate(local)

    public fun inversePoint(world: FixedVec2): FixedVec2 = rotation.inverseRotate(world - position)

    public fun inverseVector(world: FixedVec2): FixedVec2 = rotation.inverseRotate(world)

    /** Composition: applies [other] (child) first, then this (parent). */
    public operator fun times(other: DetTransform2): DetTransform2 =
        DetTransform2(
            position + rotation.rotate(other.position),
            (rotation * other.rotation).normalized(),
        )

    public fun inverse(): DetTransform2 {
        val inverseRotation = rotation.inverse()
        return DetTransform2(inverseRotation.rotate(-position), inverseRotation)
    }

    public fun blend(
        other: DetTransform2,
        t: Fixed32,
    ): DetTransform2 =
        DetTransform2(
            position.lerp(other.position, t),
            rotation.slerp(other.rotation, t),
        )

    public fun hashInto(
        hash: DetHash64,
        tag: Int,
    ): DetHash64 = rotation.hashInto(hash.mixVec2(tag, position), tag + 2)

    public companion object {
        public val IDENTITY: DetTransform2 = DetTransform2()

        public fun of(
            x: Double,
            y: Double,
            angleRadians: Double,
        ): DetTransform2 =
            DetTransform2(
                FixedVec2.of(x, y),
                DetRot2.fromAngle(Fixed32.ofDouble(angleRadians)),
            )
    }
}

/** Deterministic 3D pose: position, [FixedQuat] rotation, uniform-ish scale. */
public data class DetTransform3(
    public val position: FixedVec3 = FixedVec3.ZERO,
    public val rotation: FixedQuat = FixedQuat.IDENTITY,
    public val scale: FixedVec3 = FixedVec3.of(1.0, 1.0, 1.0),
) {
    init {
        require(scale.x.raw != 0 && scale.y.raw != 0 && scale.z.raw != 0) { "scale components must be non-zero" }
    }

    public fun applyPoint(local: FixedVec3): FixedVec3 =
        position + rotation.rotate(FixedVec3(local.x * scale.x, local.y * scale.y, local.z * scale.z))

    public fun applyVector(local: FixedVec3): FixedVec3 =
        rotation.rotate(FixedVec3(local.x * scale.x, local.y * scale.y, local.z * scale.z))

    public fun inversePoint(world: FixedVec3): FixedVec3 {
        val unrotated = rotation.inverseRotate(world - position)
        return FixedVec3(unrotated.x / scale.x, unrotated.y / scale.y, unrotated.z / scale.z)
    }

    /** Composition for uniform scales; non-uniform parent scale shears children. */
    public operator fun times(other: DetTransform3): DetTransform3 =
        DetTransform3(
            applyPoint(other.position),
            (rotation * other.rotation).normalized(),
            FixedVec3(scale.x * other.scale.x, scale.y * other.scale.y, scale.z * other.scale.z),
        )

    public fun inverse(): DetTransform3 {
        val inverseRotation = rotation.inverse()
        val inverseScale = FixedVec3(Fixed32.ONE / scale.x, Fixed32.ONE / scale.y, Fixed32.ONE / scale.z)
        val unrotated = inverseRotation.rotate(-position)
        return DetTransform3(
            FixedVec3(unrotated.x / scale.x, unrotated.y / scale.y, unrotated.z / scale.z),
            inverseRotation,
            inverseScale,
        )
    }

    public fun blend(
        other: DetTransform3,
        t: Fixed32,
    ): DetTransform3 =
        DetTransform3(
            position.lerp(other.position, t),
            rotation.slerp(other.rotation, t),
            scale.lerp(other.scale, t),
        )

    /** World-space AABB of a local AABB under this transform (8-corner fit). */
    public fun boundsOf(local: FixedAabb3): FixedAabb3 {
        var min = applyPoint(FixedVec3(local.min.x, local.min.y, local.min.z))
        var max = min
        for (corner in 1 until 8) {
            val point =
                applyPoint(
                    FixedVec3(
                        if (corner and 1 == 0) local.min.x else local.max.x,
                        if (corner and 2 == 0) local.min.y else local.max.y,
                        if (corner and 4 == 0) local.min.z else local.max.z,
                    ),
                )
            min = FixedVec3(minFixed(min.x, point.x), minFixed(min.y, point.y), minFixed(min.z, point.z))
            max = FixedVec3(maxFixed(max.x, point.x), maxFixed(max.y, point.y), maxFixed(max.z, point.z))
        }
        return FixedAabb3(min, max)
    }

    public fun hashInto(
        hash: DetHash64,
        tag: Int,
    ): DetHash64 {
        val withPosition = hash.mixVec3(tag, position)
        val withRotation = rotation.hashInto(withPosition, tag + 3)
        return withRotation.mixVec3(tag + 7, scale)
    }

    public companion object {
        public val IDENTITY: DetTransform3 = DetTransform3()
    }
}

/**
 * Symmetric inertia tensor in body space. Compound bodies sum shifted
 * tensors ([parallelAxis]); the solver rotates the tensor to world space
 * once per body per tick ([rotatedBy]) instead of inverting per contact.
 */
public data class InertiaTensor3(
    public val xx: Fixed32,
    public val yy: Fixed32,
    public val zz: Fixed32,
    public val xy: Fixed32 = Fixed32.ZERO,
    public val xz: Fixed32 = Fixed32.ZERO,
    public val yz: Fixed32 = Fixed32.ZERO,
) {
    public fun toMat3(): FixedMat3 =
        FixedMat3(
            xx,
            xy,
            xz,
            xy,
            yy,
            yz,
            xz,
            yz,
            zz,
        )

    public operator fun plus(other: InertiaTensor3): InertiaTensor3 =
        InertiaTensor3(
            xx + other.xx,
            yy + other.yy,
            zz + other.zz,
            xy + other.xy,
            xz + other.xz,
            yz + other.yz,
        )

    public operator fun times(scale: Fixed32): InertiaTensor3 =
        InertiaTensor3(xx * scale, yy * scale, zz * scale, xy * scale, xz * scale, yz * scale)

    /** Angular momentum `L = I * omega`. */
    public fun angularMomentum(angularVelocity: FixedVec3): FixedVec3 = toMat3() * angularVelocity

    /** Rotational kinetic energy `0.5 * omega . (I * omega)`. */
    public fun kineticEnergy(angularVelocity: FixedVec3): Fixed32 = Fixed32.HALF * angularVelocity.dot(angularMomentum(angularVelocity))

    /** Inverse tensor as a matrix; zero tensor (static body) inverts to zero. */
    public fun inverseMat3(): FixedMat3 {
        if (xx.raw == 0 && yy.raw == 0 && zz.raw == 0) return FixedMat3.ZERO
        if (xy.raw == 0 && xz.raw == 0 && yz.raw == 0) {
            return FixedMat3.diagonal(
                if (xx.raw == 0) Fixed32.ZERO else Fixed32.ONE / xx,
                if (yy.raw == 0) Fixed32.ZERO else Fixed32.ONE / yy,
                if (zz.raw == 0) Fixed32.ZERO else Fixed32.ONE / zz,
            )
        }
        return toMat3().inverse()
    }

    /** Tensor expressed in a rotated frame: `R * I * R^T`. */
    public fun rotatedBy(rotation: FixedQuat): InertiaTensor3 {
        val r = rotation.toMat3()
        val rotated = r * toMat3() * r.transpose()
        return InertiaTensor3(
            rotated.m00,
            rotated.m11,
            rotated.m22,
            rotated.m01,
            rotated.m02,
            rotated.m12,
        )
    }

    /**
     * Parallel-axis shift: tensor about a point displaced by [offset] from
     * the center of mass, for a body of [mass]. Compound shapes sum these.
     */
    public fun parallelAxis(
        mass: Fixed32,
        offset: FixedVec3,
    ): InertiaTensor3 {
        val d2 = offset.lengthSquared()
        val shift =
            InertiaTensor3(
                mass * (d2 - offset.x * offset.x),
                mass * (d2 - offset.y * offset.y),
                mass * (d2 - offset.z * offset.z),
                -mass * offset.x * offset.y,
                -mass * offset.x * offset.z,
                -mass * offset.y * offset.z,
            )
        return this + shift
    }

    /**
     * Gyroscopic torque term `omega x (I * omega)`: the reason a tossed
     * phone flips. Solvers subtract it from applied torque each tick.
     */
    public fun gyroscopicTorque(angularVelocity: FixedVec3): FixedVec3 = angularVelocity.cross(angularMomentum(angularVelocity))

    public fun hashInto(
        hash: DetHash64,
        tag: Int,
    ): DetHash64 = toMat3().hashInto(hash, tag)

    public companion object {
        public val ZERO: InertiaTensor3 =
            InertiaTensor3(Fixed32.ZERO, Fixed32.ZERO, Fixed32.ZERO)

        public fun sphere(
            mass: Fixed32,
            radius: Fixed32,
        ): InertiaTensor3 {
            val value = Fixed32.ofDouble(0.4) * mass * radius * radius
            return InertiaTensor3(value, value, value)
        }

        public fun box(
            mass: Fixed32,
            halfExtents: FixedVec3,
        ): InertiaTensor3 {
            val factor = mass / Fixed32.ofInt(3)
            return InertiaTensor3(
                factor * (halfExtents.y * halfExtents.y + halfExtents.z * halfExtents.z),
                factor * (halfExtents.x * halfExtents.x + halfExtents.z * halfExtents.z),
                factor * (halfExtents.x * halfExtents.x + halfExtents.y * halfExtents.y),
            )
        }

        /** Solid cylinder around the Y axis. */
        public fun cylinderY(
            mass: Fixed32,
            radius: Fixed32,
            halfHeight: Fixed32,
        ): InertiaTensor3 {
            val aroundAxis = Fixed32.HALF * mass * radius * radius
            val across =
                mass * (radius * radius / Fixed32.ofInt(4) + halfHeight * halfHeight / Fixed32.ofInt(3))
            return InertiaTensor3(across, aroundAxis, across)
        }

        /** Capsule approximated as cylinder plus two hemispheres on Y. */
        public fun capsuleY(
            mass: Fixed32,
            radius: Fixed32,
            halfSegment: Fixed32,
        ): InertiaTensor3 {
            val cylinderShare = Fixed32.ofDouble(0.6)
            val sphereShare = Fixed32.ONE - cylinderShare
            val cylinder = cylinderY(mass * cylinderShare, radius, halfSegment)
            val caps =
                sphere(mass * sphereShare, radius)
                    .parallelAxis(mass * sphereShare, FixedVec3(Fixed32.ZERO, halfSegment, Fixed32.ZERO))
            return cylinder + caps
        }

        /** Point mass at [offset] from the reference point. */
        public fun pointMass(
            mass: Fixed32,
            offset: FixedVec3,
        ): InertiaTensor3 = ZERO.parallelAxis(mass, offset)
    }
}

/**
 * Closest-point queries in fixed point, shared by CCD, IK effectors and
 * perception. All ties break toward the smaller parameter, so two peers
 * always pick the same closest point.
 */
public object DetClosest {
    /** Closest point on segment [a]-[b] to [point]; returns (point, t in [0,1]). */
    public fun segmentPoint2(
        a: FixedVec2,
        b: FixedVec2,
        point: FixedVec2,
    ): Pair<FixedVec2, Fixed32> {
        val ab = b - a
        val lengthSquared = ab.lengthSquared()
        if (lengthSquared.raw == 0) return a to Fixed32.ZERO
        val t = ((point - a).dot(ab) / lengthSquared).coerceIn(Fixed32.ZERO, Fixed32.ONE)
        return (a + ab * t) to t
    }

    /** Closest point on segment [a]-[b] to [point]; returns (point, t in [0,1]). */
    public fun segmentPoint3(
        a: FixedVec3,
        b: FixedVec3,
        point: FixedVec3,
    ): Pair<FixedVec3, Fixed32> {
        val ab = b - a
        val lengthSquared = ab.lengthSquared()
        if (lengthSquared.raw == 0) return a to Fixed32.ZERO
        val t = ((point - a).dot(ab) / lengthSquared).coerceIn(Fixed32.ZERO, Fixed32.ONE)
        return (a + ab * t) to t
    }

    /**
     * Closest points between two 3D segments; returns (onA, onB, s, t).
     * The parallel case resolves deterministically toward s = 0.
     */
    public fun segmentSegment3(
        a0: FixedVec3,
        a1: FixedVec3,
        b0: FixedVec3,
        b1: FixedVec3,
    ): SegmentSegmentResult {
        val d1 = a1 - a0
        val d2 = b1 - b0
        val r = a0 - b0
        val a = d1.dot(d1)
        val e = d2.dot(d2)
        val f = d2.dot(r)
        var s = Fixed32.ZERO
        var t = Fixed32.ZERO
        if (a.raw == 0 && e.raw == 0) {
            return SegmentSegmentResult(a0, b0, s, t)
        }
        if (a.raw == 0) {
            t = (f / e).coerceIn(Fixed32.ZERO, Fixed32.ONE)
        } else {
            val c = d1.dot(r)
            if (e.raw == 0) {
                s = (-c / a).coerceIn(Fixed32.ZERO, Fixed32.ONE)
            } else {
                val b = d1.dot(d2)
                val denominator = a * e - b * b
                s =
                    if (denominator.raw > 0) {
                        ((b * f - c * e) / denominator).coerceIn(Fixed32.ZERO, Fixed32.ONE)
                    } else {
                        Fixed32.ZERO
                    }
                t = (b * s + f) / e
                if (t.raw < 0) {
                    t = Fixed32.ZERO
                    s = (-c / a).coerceIn(Fixed32.ZERO, Fixed32.ONE)
                } else if (t > Fixed32.ONE) {
                    t = Fixed32.ONE
                    s = ((b - c) / a).coerceIn(Fixed32.ZERO, Fixed32.ONE)
                }
            }
        }
        return SegmentSegmentResult(a0 + d1 * s, b0 + d2 * t, s, t)
    }

    public data class SegmentSegmentResult(
        public val pointA: FixedVec3,
        public val pointB: FixedVec3,
        public val s: Fixed32,
        public val t: Fixed32,
    ) {
        public fun distance(): Fixed32 = pointA.distanceTo(pointB)

        public fun distanceSquared(): Fixed32 = (pointA - pointB).lengthSquared()
    }

    /** Signed distance from [point] to a capsule surface (negative inside). */
    public fun capsuleDistance(
        segmentA: FixedVec3,
        segmentB: FixedVec3,
        radius: Fixed32,
        point: FixedVec3,
    ): Fixed32 {
        val (closest, _) = segmentPoint3(segmentA, segmentB, point)
        return point.distanceTo(closest) - radius
    }
}

/**
 * Critically damped springs in fixed point (semi-implicit, stable for any
 * dt at game scales). Used for camera, aim, secondary motion and joint
 * motors that must agree across peers; float springs would drift apart.
 */
public object DetSpring {
    /** One spring step for a scalar; returns (newValue, newVelocity). */
    public fun step(
        value: Fixed32,
        velocity: Fixed32,
        target: Fixed32,
        stiffness: Fixed32,
        damping: Fixed32,
        dt: Fixed32,
    ): Pair<Fixed32, Fixed32> {
        require(stiffness.raw >= 0 && damping.raw >= 0 && dt.raw >= 0) { "spring parameters must be >= 0" }
        val acceleration = (target - value) * stiffness - velocity * damping
        val newVelocity = velocity + acceleration * dt
        return (value + newVelocity * dt) to newVelocity
    }

    /** Damping coefficient for critical damping at [stiffness] and [mass]. */
    public fun criticalDamping(
        stiffness: Fixed32,
        mass: Fixed32,
    ): Fixed32 {
        require(stiffness.raw >= 0 && mass.raw > 0) { "stiffness >= 0 and mass > 0 required" }
        return Fixed32.ofInt(2) * (stiffness * mass).sqrt()
    }

    /** Vector spring step; returns (newValue, newVelocity). */
    public fun stepVec3(
        value: FixedVec3,
        velocity: FixedVec3,
        target: FixedVec3,
        stiffness: Fixed32,
        damping: Fixed32,
        dt: Fixed32,
    ): Pair<FixedVec3, FixedVec3> {
        val acceleration = (target - value) * stiffness - velocity * damping
        val newVelocity = velocity + acceleration * dt
        return (value + newVelocity * dt) to newVelocity
    }

    /** Vector spring step in 2D; returns (newValue, newVelocity). */
    public fun stepVec2(
        value: FixedVec2,
        velocity: FixedVec2,
        target: FixedVec2,
        stiffness: Fixed32,
        damping: Fixed32,
        dt: Fixed32,
    ): Pair<FixedVec2, FixedVec2> {
        val acceleration = (target - value) * stiffness - velocity * damping
        val newVelocity = velocity + acceleration * dt
        return (value + newVelocity * dt) to newVelocity
    }
}
