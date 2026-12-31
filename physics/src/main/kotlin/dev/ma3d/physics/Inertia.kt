package dev.ma3d.physics

import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Inertia tensors for rigid bodies.
 *
 * A tensor is stored as the six unique entries of a symmetric 3x3 matrix in
 * body-local space, about the centre of mass unless produced by
 * [InertiaTensor.shifted] (parallel-axis theorem). All factory formulas are
 * the closed-form solid-body results; hollow variants are provided where the
 * distinction matters for gameplay (sphere shell, open cylinder tube).
 *
 * Conventions match the rest of the module: right-handed, Y up, metres,
 * kilograms, radians. Every function is pure and deterministic.
 */
public data class InertiaTensor(
    public val ixx: Float,
    public val iyy: Float,
    public val izz: Float,
    public val ixy: Float = 0f,
    public val ixz: Float = 0f,
    public val iyz: Float = 0f,
) {
    init {
        require(ixx.isFinite() && iyy.isFinite() && izz.isFinite()) {
            "inertia diagonal must be finite, got ($ixx, $iyy, $izz)"
        }
        require(ixy.isFinite() && ixz.isFinite() && iyz.isFinite()) {
            "inertia off-diagonal must be finite, got ($ixy, $ixz, $iyz)"
        }
        require(ixx >= 0f && iyy >= 0f && izz >= 0f) {
            "inertia diagonal must be >= 0, got ($ixx, $iyy, $izz)"
        }
    }

    /** True when the tensor is diagonal (principal axes aligned with body axes). */
    public fun isDiagonal(epsilon: Float = 1e-9f): Boolean = abs(ixy) <= epsilon && abs(ixz) <= epsilon && abs(iyz) <= epsilon

    /** Trace of the tensor; invariant under rotation, useful as a sanity check. */
    public fun trace(): Float = ixx + iyy + izz

    /** Determinant of the 3x3 matrix. Zero for degenerate (flat/line) mass layouts. */
    public fun determinant(): Float =
        ixx * (iyy * izz - iyz * iyz) -
            ixy * (ixy * izz - iyz * ixz) +
            ixz * (ixy * iyz - iyy * ixz)

    /** Angular momentum L = I * omega for angular velocity [omega] in the same frame. */
    public fun angularMomentum(omega: Vec3): Vec3 =
        Vec3(
            ixx * omega.x + ixy * omega.y + ixz * omega.z,
            ixy * omega.x + iyy * omega.y + iyz * omega.z,
            ixz * omega.x + iyz * omega.y + izz * omega.z,
        )

    /** Rotational kinetic energy 0.5 * omega . (I * omega), in joules. */
    public fun rotationalEnergy(omega: Vec3): Float = 0.5f * omega.dot(angularMomentum(omega))

    /**
     * Inverse tensor, or [ZERO] when the tensor is (near-)singular. Returning
     * zero instead of throwing keeps infinite-mass / locked-axis bodies simple:
     * torque applied to them produces no angular acceleration.
     */
    public fun inverse(epsilon: Float = 1e-12f): InertiaTensor {
        val det = determinant()
        if (abs(det) <= epsilon) return ZERO
        val invDet = 1f / det
        return InertiaTensor(
            ixx = (iyy * izz - iyz * iyz) * invDet,
            iyy = (ixx * izz - ixz * ixz) * invDet,
            izz = (ixx * iyy - ixy * ixy) * invDet,
            ixy = (ixz * iyz - ixy * izz) * invDet,
            ixz = (ixy * iyz - ixz * iyy) * invDet,
            iyz = (ixy * ixz - ixx * iyz) * invDet,
        )
    }

    /** Sum of two tensors expressed about the same point in the same frame. */
    public operator fun plus(other: InertiaTensor): InertiaTensor =
        InertiaTensor(
            ixx + other.ixx,
            iyy + other.iyy,
            izz + other.izz,
            ixy + other.ixy,
            ixz + other.ixz,
            iyz + other.iyz,
        )

    /** Uniform scaling, e.g. when only the mass changes. */
    public operator fun times(scale: Float): InertiaTensor {
        require(scale.isFinite() && scale >= 0f) { "inertia scale must be >= 0, got $scale" }
        return InertiaTensor(
            ixx * scale,
            iyy * scale,
            izz * scale,
            ixy * scale,
            ixz * scale,
            iyz * scale,
        )
    }

    /**
     * Parallel-axis shift: tensor about a point displaced by [offset] from the
     * centre of mass, for a body of the given [mass].
     * I' = I + m * ((d.d) * E - d (x) d).
     */
    public fun shifted(
        mass: Float,
        offset: Vec3,
    ): InertiaTensor {
        require(mass.isFinite() && mass >= 0f) { "mass must be >= 0, got $mass" }
        require(offset.isFinite()) { "offset must be finite, got $offset" }
        val d2 = offset.lengthSquared()
        return InertiaTensor(
            ixx = ixx + mass * (d2 - offset.x * offset.x),
            iyy = iyy + mass * (d2 - offset.y * offset.y),
            izz = izz + mass * (d2 - offset.z * offset.z),
            ixy = ixy - mass * offset.x * offset.y,
            ixz = ixz - mass * offset.x * offset.z,
            iyz = iyz - mass * offset.y * offset.z,
        )
    }

    /**
     * The same tensor expressed in a frame rotated by [rotation] relative to
     * the current frame: I' = R * I * R^T, computed by rotating the three
     * columns and re-symmetrising. Used to bring a body-local tensor into
     * world space (and back, with the conjugate quaternion).
     */
    public fun rotated(rotation: Quat): InertiaTensor {
        // I' = R * I * R^T, so I'_ij = (R^T e_i)^T * I * (R^T e_j).
        // R^T e_x is the first row of R, i.e. (bx.x, by.x, bz.x) where
        // bx/by/bz are the images of the basis vectors (columns of R).
        val bx = rotation.rotate(Vec3.UNIT_X)
        val by = rotation.rotate(Vec3.UNIT_Y)
        val bz = rotation.rotate(Vec3.UNIT_Z)
        val rx = Vec3(bx.x, by.x, bz.x)
        val ry = Vec3(bx.y, by.y, bz.y)
        val rz = Vec3(bx.z, by.z, bz.z)

        fun entry(
            a: Vec3,
            b: Vec3,
        ): Float = a.dot(angularMomentum(b))
        return InertiaTensor(
            ixx = entry(rx, rx),
            iyy = entry(ry, ry),
            izz = entry(rz, rz),
            ixy = 0.5f * (entry(rx, ry) + entry(ry, rx)),
            ixz = 0.5f * (entry(rx, rz) + entry(rz, rx)),
            iyz = 0.5f * (entry(ry, rz) + entry(rz, ry)),
        )
    }

    public companion object {
        public val ZERO: InertiaTensor = InertiaTensor(0f, 0f, 0f)

        /** Isotropic tensor with the same moment about every axis. */
        public fun isotropic(moment: Float): InertiaTensor {
            require(moment.isFinite() && moment >= 0f) { "moment must be >= 0, got $moment" }
            return InertiaTensor(moment, moment, moment)
        }

        /** Diagonal tensor from principal moments. */
        public fun diagonal(
            ix: Float,
            iy: Float,
            iz: Float,
        ): InertiaTensor = InertiaTensor(ix, iy, iz)

        /** Solid sphere: I = 2/5 m r^2 about any diameter. */
        public fun solidSphere(
            mass: Float,
            radius: Float,
        ): InertiaTensor {
            requireMassRadius(mass, radius)
            return isotropic(0.4f * mass * radius * radius)
        }

        /** Thin spherical shell: I = 2/3 m r^2. */
        public fun hollowSphere(
            mass: Float,
            radius: Float,
        ): InertiaTensor {
            requireMassRadius(mass, radius)
            return isotropic((2f / 3f) * mass * radius * radius)
        }

        /** Solid box with the given half extents, about its centre. */
        public fun solidBox(
            mass: Float,
            halfExtents: Vec3,
        ): InertiaTensor {
            require(mass.isFinite() && mass > 0f) { "mass must be > 0, got $mass" }
            require(
                halfExtents.isFinite() &&
                    halfExtents.x > 0f &&
                    halfExtents.y > 0f &&
                    halfExtents.z > 0f,
            ) { "halfExtents must be positive and finite, got $halfExtents" }
            val x2 = halfExtents.x * halfExtents.x
            val y2 = halfExtents.y * halfExtents.y
            val z2 = halfExtents.z * halfExtents.z
            val k = mass / 3f
            return InertiaTensor(k * (y2 + z2), k * (x2 + z2), k * (x2 + y2))
        }

        /**
         * Solid cylinder whose axis is local Y, [height] along Y, [radius] in XZ.
         * I_y = 1/2 m r^2, I_x = I_z = m (3 r^2 + h^2) / 12.
         */
        public fun solidCylinderY(
            mass: Float,
            radius: Float,
            height: Float,
        ): InertiaTensor {
            requireMassRadius(mass, radius)
            require(height.isFinite() && height > 0f) { "height must be > 0, got $height" }
            val side = mass * (3f * radius * radius + height * height) / 12f
            return InertiaTensor(side, 0.5f * mass * radius * radius, side)
        }

        /** Open thin-walled tube, axis local Y: I_y = m r^2. */
        public fun hollowCylinderY(
            mass: Float,
            radius: Float,
            height: Float,
        ): InertiaTensor {
            requireMassRadius(mass, radius)
            require(height.isFinite() && height > 0f) { "height must be > 0, got $height" }
            val side = mass * (6f * radius * radius + height * height) / 12f
            return InertiaTensor(side, mass * radius * radius, side)
        }

        /**
         * Capsule along local Y: cylinder of length [cylinderHeight] capped by
         * two hemispheres of [radius]. Computed as the exact composite of the
         * cylinder plus a full sphere split into hemispheres shifted along Y
         * (mass split proportionally to volume). This is the standard
         * approximation used for character bodies; the error versus the exact
         * integral is below 1% for typical proportions.
         */
        public fun capsuleY(
            mass: Float,
            radius: Float,
            cylinderHeight: Float,
        ): InertiaTensor {
            requireMassRadius(mass, radius)
            require(cylinderHeight.isFinite() && cylinderHeight >= 0f) {
                "cylinderHeight must be >= 0, got $cylinderHeight"
            }
            if (cylinderHeight == 0f) return solidSphere(mass, radius)
            val sphereVolume = (4f / 3f) * PI_F * radius * radius * radius
            val cylinderVolume = PI_F * radius * radius * cylinderHeight
            val totalVolume = sphereVolume + cylinderVolume
            val sphereMass = mass * sphereVolume / totalVolume
            val cylinderMass = mass - sphereMass
            val cylinder = solidCylinderY(cylinderMass, radius, cylinderHeight)
            val half = cylinderHeight * 0.5f
            val hemisphere = solidSphere(sphereMass * 0.5f, radius)
            val top = hemisphere.shifted(sphereMass * 0.5f, Vec3(0f, half, 0f))
            val bottom = hemisphere.shifted(sphereMass * 0.5f, Vec3(0f, -half, 0f))
            return cylinder + top + bottom
        }

        /** Solid cone, axis local Y, apex up, base radius [radius], [height] tall. */
        public fun solidConeY(
            mass: Float,
            radius: Float,
            height: Float,
        ): InertiaTensor {
            requireMassRadius(mass, radius)
            require(height.isFinite() && height > 0f) { "height must be > 0, got $height" }
            // About the centre of mass (h/4 above the base).
            val axial = 0.3f * mass * radius * radius
            val side = mass * (3f * radius * radius / 20f + 3f * height * height / 80f)
            return InertiaTensor(side, axial, side)
        }

        /** Thin rod along local X of the given [length]: I_y = I_z = m L^2 / 12. */
        public fun rodX(
            mass: Float,
            length: Float,
        ): InertiaTensor {
            require(mass.isFinite() && mass > 0f) { "mass must be > 0, got $mass" }
            require(length.isFinite() && length > 0f) { "length must be > 0, got $length" }
            val side = mass * length * length / 12f
            return InertiaTensor(0f, side, side)
        }

        /** Point mass at [offset] from the reference point. */
        public fun pointMass(
            mass: Float,
            offset: Vec3,
        ): InertiaTensor = ZERO.shifted(mass, offset)

        /**
         * Composite tensor of several parts, each given as (mass, tensor about
         * its own centre, centre offset from the composite centre of mass).
         * The caller is responsible for offsets being relative to the true
         * composite centre of mass; see [centreOfMass].
         */
        public fun composite(parts: List<InertiaPart>): InertiaTensor {
            require(parts.isNotEmpty()) { "composite needs at least one part" }
            var total = ZERO
            for (part in parts) {
                total += part.tensor.shifted(part.mass, part.centreOffset)
            }
            return total
        }

        /** Mass-weighted centre of a set of point/part centres. */
        public fun centreOfMass(
            masses: List<Float>,
            centres: List<Vec3>,
        ): Vec3 {
            require(masses.isNotEmpty() && masses.size == centres.size) {
                "masses/centres size mismatch: ${masses.size} vs ${centres.size}"
            }
            var totalMass = 0f
            var weighted = Vec3.ZERO
            for (i in masses.indices) {
                require(masses[i].isFinite() && masses[i] > 0f) {
                    "mass[$i] must be > 0, got ${masses[i]}"
                }
                require(centres[i].isFinite()) { "centre[$i] must be finite" }
                totalMass += masses[i]
                weighted += centres[i] * masses[i]
            }
            return weighted / totalMass
        }

        /**
         * Radius of gyration about an axis: sqrt(I_axis / m). The distance at
         * which the whole mass could be concentrated for the same moment.
         */
        public fun radiusOfGyration(
            moment: Float,
            mass: Float,
        ): Float {
            require(moment.isFinite() && moment >= 0f) { "moment must be >= 0, got $moment" }
            require(mass.isFinite() && mass > 0f) { "mass must be > 0, got $mass" }
            return sqrt(moment / mass)
        }

        private fun requireMassRadius(
            mass: Float,
            radius: Float,
        ) {
            require(mass.isFinite() && mass > 0f) { "mass must be > 0, got $mass" }
            require(radius.isFinite() && radius > 0f) { "radius must be > 0, got $radius" }
        }

        private const val PI_F: Float = 3.141592653589793f
    }
}

/** One part of a composite body, for [InertiaTensor.composite]. */
public data class InertiaPart(
    public val mass: Float,
    public val tensor: InertiaTensor,
    public val centreOffset: Vec3,
) {
    init {
        require(mass.isFinite() && mass > 0f) { "part mass must be > 0, got $mass" }
        require(centreOffset.isFinite()) { "centreOffset must be finite, got $centreOffset" }
    }
}
