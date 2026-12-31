package dev.ma3d.physics

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Persistent contact manifolds with warm starting, per-material-pair
 * friction/restitution overrides, anisotropic friction and a sequential
 * impulse solver over [RigidBody3D].
 *
 * Why persistence matters: a manifold that survives between frames keeps the
 * accumulated normal/tangent impulses of last frame's solve. Re-applying them
 * before iterating (warm starting) makes stacks converge in far fewer
 * iterations and removes the jitter a cold solver shows on resting piles.
 * Points are matched across frames by a stable [ContactFeatureId] (the
 * colliding features, e.g. face/vertex ids from narrowphase), falling back to
 * nearest-point matching when feature ids are unavailable.
 *
 * Convention: [ContactManifold.normal] points from body A toward body B.
 * Penetration is positive when the bodies overlap. All iteration orders are
 * insertion order and every reduction tie-break is deterministic, so the same
 * inputs always produce bit-identical impulses (see PhysicsSnapshot for the
 * rollback layer built on top of this determinism).
 */

/** Stable identity of one contact point: the two features that generated it. */
public data class ContactFeatureId(
    public val featureA: Int,
    public val featureB: Int,
) {
    public fun flipped(): ContactFeatureId = ContactFeatureId(featureB, featureA)

    public companion object {
        /** Sentinel for narrowphase paths that cannot name their features. */
        public val UNKNOWN: ContactFeatureId = ContactFeatureId(-1, -1)
    }
}

/** Canonical unordered pair of body ids; the cache key for a manifold. */
public data class BodyPairKey(
    public val lowId: Int,
    public val highId: Int,
) {
    init {
        require(lowId < highId) { "BodyPairKey must be canonical, got ($lowId, $highId)" }
    }

    public companion object {
        public fun of(
            a: Int,
            b: Int,
        ): BodyPairKey {
            require(a != b) { "a body cannot form a contact pair with itself (id $a)" }
            return if (a < b) BodyPairKey(a, b) else BodyPairKey(b, a)
        }
    }
}

/** Orthonormal tangent frame around a contact normal. */
public data class TangentBasis(
    public val normal: Vec3,
    public val tangent1: Vec3,
    public val tangent2: Vec3,
) {
    init {
        require(normal.isFinite() && tangent1.isFinite() && tangent2.isFinite()) { "tangent basis must be finite" }
    }

    /** Projects a world vector into (tangent1, tangent2) coordinates. */
    public fun toTangent(v: Vec3): Vec2 = Vec2(v.dot(tangent1), v.dot(tangent2))

    /** Lifts tangent coordinates back to world space. */
    public fun fromTangent(t: Vec2): Vec3 = tangent1 * t.x + tangent2 * t.y

    /** Tangential part of [v] (normal component removed). */
    public fun tangentialPart(v: Vec3): Vec3 = v - normal * v.dot(normal)

    public companion object {
        /**
         * Builds a stable basis for [normal]: picks the world axis least
         * aligned with the normal so the cross product never degenerates.
         */
        public fun fromNormal(normal: Vec3): TangentBasis {
            val n = normal.normalized()
            val helper =
                when {
                    abs(n.x) <= abs(n.y) && abs(n.x) <= abs(n.z) -> Vec3.UNIT_X
                    abs(n.y) <= abs(n.z) -> Vec3.UNIT_Y
                    else -> Vec3.UNIT_Z
                }
            val t1 = helper.cross(n).normalized()
            val t2 = n.cross(t1)
            return TangentBasis(n, t1, t2)
        }
    }
}

/**
 * One point of a manifold plus its accumulated impulses. The accumulated
 * values are the warm-start state carried across frames; they are mutated by
 * [ManifoldSolver] and reset when the point is new or the pair separates.
 */
public class ManifoldPoint(
    public val point: Vec3,
    public val penetration: Float,
    public val featureId: ContactFeatureId = ContactFeatureId.UNKNOWN,
) {
    init {
        require(point.isFinite()) { "contact point must be finite, got $point" }
        require(penetration.isFinite()) { "penetration must be finite, got $penetration" }
    }

    /** Accumulated normal impulse from the previous solve (warm start). */
    public var normalImpulse: Float = 0f

    /** Accumulated tangent impulse in the manifold's tangent basis. */
    public var tangentImpulse: Vec2 = Vec2.ZERO

    /** Normal relative speed captured before solving, for restitution. */
    public var preSolveNormalSpeed: Float = 0f

    /** Age in frames this point has been matched continuously. */
    public var ageFrames: Int = 0
        internal set

    public fun copyFresh(): ManifoldPoint = ManifoldPoint(point, penetration, featureId)

    override fun toString(): String =
        "ManifoldPoint(point=$point, pen=$penetration, feature=$featureId, nImp=$normalImpulse, tImp=$tangentImpulse)"
}

/**
 * A set of contact points between two bodies sharing one normal and one
 * combined material response. Points are reduced to at most [MAX_POINTS]:
 * the deepest point plus the points that maximise the covered area, which is
 * what keeps a resting box stable with only four constraints.
 */
public class ContactManifold(
    public val bodyA: RigidBody3D,
    public val bodyB: RigidBody3D,
    public val normal: Vec3,
    points: List<ManifoldPoint>,
    public val material: CombinedMaterial,
) {
    init {
        require(bodyA.id != bodyB.id) { "manifold bodies must differ" }
        require(normal.isFinite() && normal.lengthSquared() > 0f) { "manifold normal must be non-zero" }
        require(points.isNotEmpty()) { "manifold needs at least one point" }
    }

    public val unitNormal: Vec3 = normal.normalized()
    public val basis: TangentBasis = TangentBasis.fromNormal(unitNormal)

    /** Reduced point set, deepest first. */
    public val points: List<ManifoldPoint> = reducePoints(points, unitNormal)

    public val pairKey: BodyPairKey = BodyPairKey.of(bodyA.id, bodyB.id)

    /** True when [bodyA] is the low-id body of the pair (canonical order). */
    public val isCanonicalOrder: Boolean = bodyA.id < bodyB.id

    public fun deepestPenetration(): Float = points.maxOf { it.penetration }

    public fun averagePoint(): Vec3 {
        var sum = Vec3.ZERO
        for (p in points) sum += p.point
        return sum / points.size.toFloat()
    }

    /** Total accumulated normal impulse across points (load estimate). */
    public fun totalNormalImpulse(): Float = points.sumOf { it.normalImpulse.toDouble() }.toFloat()

    /**
     * True when every point is separating or barely touching and the load is
     * negligible: the cache may drop this manifold instead of keeping it warm.
     */
    public fun isStale(separationSlop: Float = DEFAULT_SEPARATION_SLOP): Boolean =
        points.all { it.penetration < -separationSlop } && totalNormalImpulse() <= 0f

    public companion object {
        public const val MAX_POINTS: Int = 4
        public const val DEFAULT_SEPARATION_SLOP: Float = 0.01f

        /**
         * Reduces [candidates] to at most [MAX_POINTS] points: deepest first,
         * then greedily the point maximising distance to the already chosen
         * set projected on the tangent plane (maximises support area). Ties
         * break toward the earlier candidate, keeping the result deterministic.
         */
        public fun reducePoints(
            candidates: List<ManifoldPoint>,
            normal: Vec3,
        ): List<ManifoldPoint> {
            require(candidates.isNotEmpty()) { "cannot reduce an empty point set" }
            if (candidates.size <= MAX_POINTS) {
                return candidates.sortedByDescending { it.penetration }
            }
            val basis = TangentBasis.fromNormal(normal)
            val remaining = candidates.toMutableList()
            val chosen = mutableListOf<ManifoldPoint>()
            val deepest = remaining.maxByOrNull { it.penetration }!!
            chosen += deepest
            remaining -= deepest
            while (chosen.size < MAX_POINTS && remaining.isNotEmpty()) {
                var best: ManifoldPoint? = null
                var bestScore = -1f
                for (candidate in remaining) {
                    val cp = basis.toTangent(candidate.point)
                    var minDistSq = Float.MAX_VALUE
                    for (picked in chosen) {
                        val pp = basis.toTangent(picked.point)
                        val d = (cp - pp).lengthSquared()
                        if (d < minDistSq) minDistSq = d
                    }
                    // Slight depth bonus so equally-spread points prefer contact.
                    val score = minDistSq + max(0f, candidate.penetration) * 0.01f
                    if (score > bestScore) {
                        bestScore = score
                        best = candidate
                    }
                }
                chosen += best!!
                remaining -= best
            }
            return chosen
        }
    }
}

/** Material response after combining two surfaces (and pair overrides). */
public data class CombinedMaterial(
    public val staticFriction: Float,
    public val dynamicFriction: Float,
    public val restitution: Float,
    /** Multiplier on friction along tangent1 (1 = isotropic). */
    public val anisotropy1: Float = 1f,
    /** Multiplier on friction along tangent2 (1 = isotropic). */
    public val anisotropy2: Float = 1f,
    /** Approach speed below which restitution is suppressed (resting jitter). */
    public val restitutionVelocityThreshold: Float = 1.0f,
    /** Rolling resistance coefficient; 0 disables the rolling torque. */
    public val rollingResistance: Float = 0f,
) {
    init {
        require(staticFriction.isFinite() && staticFriction >= 0f) { "staticFriction must be >= 0" }
        require(dynamicFriction.isFinite() && dynamicFriction >= 0f) { "dynamicFriction must be >= 0" }
        require(restitution.isFinite() && restitution in 0f..1f) { "restitution must be in [0, 1]" }
        require(anisotropy1 > 0f && anisotropy2 > 0f) { "anisotropy multipliers must be > 0" }
        require(restitutionVelocityThreshold >= 0f) { "restitution threshold must be >= 0" }
        require(rollingResistance >= 0f) { "rollingResistance must be >= 0" }
    }

    public val isAnisotropic: Boolean get() = anisotropy1 != 1f || anisotropy2 != 1f

    public companion object {
        public fun combine(
            a: PhysicsMaterial,
            b: PhysicsMaterial,
        ): CombinedMaterial =
            CombinedMaterial(
                staticFriction = a.combinedStaticFriction(b),
                dynamicFriction = a.combinedDynamicFriction(b),
                restitution = a.combinedRestitution(b),
            )
    }
}

/** Explicit response for one unordered material-name pair. */
public data class MaterialPairOverride(
    public val materialA: String,
    public val materialB: String,
    public val combined: CombinedMaterial,
) {
    init {
        require(materialA.isNotBlank() && materialB.isNotBlank()) { "override material names must not be blank" }
    }

    public fun matches(
        a: String,
        b: String,
    ): Boolean =
        (materialA.equals(a, true) && materialB.equals(b, true)) ||
            (materialA.equals(b, true) && materialB.equals(a, true))
}

/**
 * Table of per-pair material overrides on top of [PhysicsMaterial] combine
 * rules: ice-on-rubber can grip while ice-on-ice slides, without inventing a
 * fake material for either surface.
 */
public class MaterialPairTable {
    private val overrides = mutableListOf<MaterialPairOverride>()

    public val size: Int get() = overrides.size

    public fun add(override: MaterialPairOverride): MaterialPairTable {
        overrides.removeAll { it.matches(override.materialA, override.materialB) }
        overrides += override
        return this
    }

    public fun remove(
        a: String,
        b: String,
    ): Boolean = overrides.removeAll { it.matches(a, b) }

    public fun clear() {
        overrides.clear()
    }

    public fun overrideFor(
        a: String,
        b: String,
    ): CombinedMaterial? = overrides.firstOrNull { it.matches(a, b) }?.combined

    /** Override when present, otherwise the materials' own combine rules. */
    public fun resolve(
        a: PhysicsMaterial,
        b: PhysicsMaterial,
    ): CombinedMaterial = overrideFor(a.name, b.name) ?: CombinedMaterial.combine(a, b)

    public fun overrides(): List<MaterialPairOverride> = overrides.toList()
}

/**
 * Coulomb friction cone in tangent space, optionally anisotropic (an ellipse
 * when the material grips differently along the two tangent axes, e.g. a
 * sled runner or a tyre). Clamping is exact: the returned impulse is the
 * closest point of the cone cross-section to the requested impulse.
 */
public object FrictionCone {
    /** Maximum tangent impulse magnitude for a given normal impulse. */
    public fun maxTangentImpulse(
        mu: Float,
        normalImpulse: Float,
    ): Float {
        require(mu >= 0f && normalImpulse.isFinite()) { "mu must be >= 0 and impulse finite" }
        return mu * max(0f, normalImpulse)
    }

    /**
     * Clamps [tangentImpulse] into the (possibly elliptical) friction cone.
     * [anisotropy] scales the cone radius per axis.
     */
    public fun clamp(
        tangentImpulse: Vec2,
        mu: Float,
        normalImpulse: Float,
        anisotropy: Vec2 = Vec2.ONE,
    ): Vec2 {
        val radius = maxTangentImpulse(mu, normalImpulse)
        if (radius <= 0f) return Vec2.ZERO
        val rx = radius * anisotropy.x
        val ry = radius * anisotropy.y
        require(rx > 0f && ry > 0f) { "anisotropy must be positive, got $anisotropy" }
        val nx = tangentImpulse.x / rx
        val ny = tangentImpulse.y / ry
        val normSq = nx * nx + ny * ny
        if (normSq <= 1f) return tangentImpulse
        val scale = 1f / sqrt(normSq)
        return Vec2(tangentImpulse.x * scale, tangentImpulse.y * scale)
    }

    /** True when [tangentImpulse] lies inside the cone (static friction holds). */
    public fun isInside(
        tangentImpulse: Vec2,
        mu: Float,
        normalImpulse: Float,
        anisotropy: Vec2 = Vec2.ONE,
    ): Boolean {
        val radius = maxTangentImpulse(mu, normalImpulse)
        if (radius <= 0f) return tangentImpulse.lengthSquared() == 0f
        val nx = tangentImpulse.x / (radius * anisotropy.x)
        val ny = tangentImpulse.y / (radius * anisotropy.y)
        return nx * nx + ny * ny <= 1f + 1e-6f
    }

    /**
     * Chooses static vs dynamic coefficient: static while the tangential
     * slip speed is under [staticSpeedThreshold], dynamic once sliding.
     * A smooth blend band avoids a force discontinuity at breakaway.
     */
    public fun effectiveMu(
        material: CombinedMaterial,
        slipSpeed: Float,
        staticSpeedThreshold: Float = 0.05f,
    ): Float {
        require(slipSpeed.isFinite() && staticSpeedThreshold > 0f) { "invalid slip speed/threshold" }
        val speed = abs(slipSpeed)
        if (speed <= staticSpeedThreshold) return material.staticFriction
        val band = staticSpeedThreshold * 4f
        if (speed >= band) return material.dynamicFriction
        val t = (speed - staticSpeedThreshold) / (band - staticSpeedThreshold)
        return material.staticFriction + (material.dynamicFriction - material.staticFriction) * t
    }
}

/** Tuning for [ManifoldSolver]. Defaults match a 60 Hz fixed step. */
public data class ManifoldSolverConfig(
    public val iterations: Int = 10,
    /** Baumgarte factor: fraction of penetration corrected per step. */
    public val baumgarte: Float = 0.2f,
    /** Penetration allowed to remain (prevents fighting at rest). */
    public val penetrationSlop: Float = 0.005f,
    /** Cap on positional correction speed, metres/second. */
    public val maxCorrectionSpeed: Float = 10f,
    public val warmStart: Boolean = true,
    /** Fraction of last frame's impulse re-applied (1 = full warm start). */
    public val warmStartFactor: Float = 1f,
) {
    init {
        require(iterations in 1..100) { "iterations must be in 1..100, got $iterations" }
        require(baumgarte in 0f..1f) { "baumgarte must be in [0, 1]" }
        require(penetrationSlop >= 0f) { "penetrationSlop must be >= 0" }
        require(maxCorrectionSpeed > 0f) { "maxCorrectionSpeed must be > 0" }
        require(warmStartFactor in 0f..1f) { "warmStartFactor must be in [0, 1]" }
    }
}

/** Per-solve statistics, for diagnostics and convergence tests. */
public data class ManifoldSolveReport(
    public val manifolds: Int,
    public val points: Int,
    public val iterations: Int,
    public val maxResidualPenetrationSpeed: Float,
    public val totalNormalImpulse: Float,
    public val totalTangentImpulse: Float,
    public val warmStartedPoints: Int,
)

/**
 * Sequential-impulse solver for persistent manifolds. Normal impulses are
 * accumulated and clamped to be non-negative (contacts push, never pull);
 * tangent impulses are accumulated and clamped into the friction cone, so
 * static friction can hold a body on a slope across iterations instead of
 * creeping. Restitution uses the pre-solve approach speed and only fires
 * above the material threshold.
 */
public class ManifoldSolver(
    public val config: ManifoldSolverConfig = ManifoldSolverConfig(),
) {
    /**
     * Solves [manifolds] for one step of [dt] seconds. Bodies must already
     * have gravity/forces integrated into velocity; positions are integrated
     * by the caller afterwards.
     */
    public fun solve(
        manifolds: List<ContactManifold>,
        dt: Float,
    ): ManifoldSolveReport {
        require(dt.isFinite() && dt > 0f) { "dt must be positive and finite, got $dt" }
        var warmStarted = 0
        for (manifold in manifolds) {
            for (point in manifold.points) {
                point.preSolveNormalSpeed = relativeVelocity(manifold, point).dot(manifold.unitNormal)
                if (config.warmStart && (point.normalImpulse > 0f || point.tangentImpulse.lengthSquared() > 0f)) {
                    val impulse =
                        manifold.unitNormal * (point.normalImpulse * config.warmStartFactor) +
                            manifold.basis.fromTangent(point.tangentImpulse * config.warmStartFactor)
                    applyPairImpulse(manifold, point.point, impulse)
                    point.normalImpulse *= config.warmStartFactor
                    point.tangentImpulse = point.tangentImpulse * config.warmStartFactor
                    warmStarted++
                } else {
                    point.normalImpulse = 0f
                    point.tangentImpulse = Vec2.ZERO
                }
            }
        }
        repeat(config.iterations) {
            for (manifold in manifolds) {
                for (point in manifold.points) {
                    solveNormal(manifold, point, dt)
                    solveTangent(manifold, point)
                }
            }
        }
        applyRollingResistance(manifolds, dt)
        var maxResidual = 0f
        var totalNormal = 0f
        var totalTangent = 0f
        var pointCount = 0
        for (manifold in manifolds) {
            for (point in manifold.points) {
                pointCount++
                totalNormal += point.normalImpulse
                totalTangent += point.tangentImpulse.length()
                if (point.penetration > config.penetrationSlop) {
                    val vn = relativeVelocity(manifold, point).dot(manifold.unitNormal)
                    if (vn < 0f) maxResidual = max(maxResidual, -vn)
                }
            }
        }
        return ManifoldSolveReport(
            manifolds = manifolds.size,
            points = pointCount,
            iterations = config.iterations,
            maxResidualPenetrationSpeed = maxResidual,
            totalNormalImpulse = totalNormal,
            totalTangentImpulse = totalTangent,
            warmStartedPoints = warmStarted,
        )
    }

    private fun solveNormal(
        manifold: ContactManifold,
        point: ManifoldPoint,
        dt: Float,
    ) {
        val n = manifold.unitNormal
        val inverseMass = inverseEffectiveMass(manifold, point.point, n)
        if (inverseMass <= 0f) return
        val vn = relativeVelocity(manifold, point).dot(n)
        val correction =
            min(
                config.maxCorrectionSpeed,
                config.baumgarte / dt * max(0f, point.penetration - config.penetrationSlop),
            )
        var targetSpeed = correction
        val approach = -point.preSolveNormalSpeed
        if (approach > manifold.material.restitutionVelocityThreshold) {
            targetSpeed = max(targetSpeed, manifold.material.restitution * approach)
        }
        val lambda = (targetSpeed - vn) / inverseMass
        val newAccumulated = max(0f, point.normalImpulse + lambda)
        val delta = newAccumulated - point.normalImpulse
        point.normalImpulse = newAccumulated
        if (delta != 0f) applyPairImpulse(manifold, point.point, n * delta)
    }

    private fun solveTangent(
        manifold: ContactManifold,
        point: ManifoldPoint,
    ) {
        val material = manifold.material
        if (material.staticFriction <= 0f && material.dynamicFriction <= 0f) return
        val relVel = relativeVelocity(manifold, point)
        val slip = manifold.basis.toTangent(relVel)
        val mu = FrictionCone.effectiveMu(material, slip.length())
        if (mu <= 0f) return
        // Diagonal approximation of the 2x2 tangent mass matrix; exact for
        // point masses and stable for rigid bodies at game iteration counts.
        val invMass1 = inverseEffectiveMass(manifold, point.point, manifold.basis.tangent1)
        val invMass2 = inverseEffectiveMass(manifold, point.point, manifold.basis.tangent2)
        if (invMass1 <= 0f && invMass2 <= 0f) return
        val desired =
            Vec2(
                if (invMass1 > 0f) point.tangentImpulse.x - slip.x / invMass1 else point.tangentImpulse.x,
                if (invMass2 > 0f) point.tangentImpulse.y - slip.y / invMass2 else point.tangentImpulse.y,
            )
        val clamped =
            FrictionCone.clamp(
                desired,
                mu,
                point.normalImpulse,
                Vec2(material.anisotropy1, material.anisotropy2),
            )
        val delta = clamped - point.tangentImpulse
        point.tangentImpulse = clamped
        if (delta.lengthSquared() > 0f) {
            applyPairImpulse(manifold, point.point, manifold.basis.fromTangent(delta))
        }
    }

    private fun applyRollingResistance(
        manifolds: List<ContactManifold>,
        dt: Float,
    ) {
        for (manifold in manifolds) {
            val coefficient = manifold.material.rollingResistance
            if (coefficient <= 0f) continue
            for (body in listOf(manifold.bodyA, manifold.bodyB)) {
                if (!body.isDynamic || body.angularVelocity.lengthSquared() == 0f) continue
                // Torque opposing spin, scaled by contact load and dt.
                val load = manifold.totalNormalImpulse() / max(dt, 1e-6f)
                val spin = body.angularVelocity
                val magnitude = min(spin.length(), coefficient * load * body.inverseMass * dt)
                if (magnitude > 0f) {
                    body.angularVelocity = spin - spin.normalized() * magnitude
                }
            }
        }
    }

    /** Velocity of B's contact point relative to A's, world space. */
    public fun relativeVelocity(
        manifold: ContactManifold,
        point: ManifoldPoint,
    ): Vec3 = manifold.bodyB.pointVelocity(point.point) - manifold.bodyA.pointVelocity(point.point)

    private fun inverseEffectiveMass(
        manifold: ContactManifold,
        point: Vec3,
        direction: Vec3,
    ): Float {
        var sum = 0f
        for (body in listOf(manifold.bodyA, manifold.bodyB)) {
            val effective = body.effectiveMassAtPoint(point, direction)
            if (effective > 0f) sum += 1f / effective
        }
        return sum
    }

    private fun applyPairImpulse(
        manifold: ContactManifold,
        point: Vec3,
        impulse: Vec3,
    ) {
        // Normal points A -> B: B receives +impulse, A receives -impulse.
        if (manifold.bodyB.isDynamic) manifold.bodyB.applyImpulseAtPoint(impulse, point)
        if (manifold.bodyA.isDynamic) manifold.bodyA.applyImpulseAtPoint(-impulse, point)
    }
}

/**
 * Cache of manifolds keyed by body pair. Each frame narrowphase hands fresh
 * manifolds to [update]; points matched to the previous frame inherit their
 * accumulated impulses (warm start) and age, unmatched points start cold, and
 * pairs absent for [maxAbsentFrames] frames are evicted. Matching prefers
 * feature ids and falls back to nearest point within [matchDistance].
 */
public class ManifoldCache(
    public val maxAbsentFrames: Int = 2,
    public val matchDistance: Float = 0.05f,
) {
    init {
        require(maxAbsentFrames >= 0) { "maxAbsentFrames must be >= 0" }
        require(matchDistance > 0f) { "matchDistance must be > 0" }
    }

    private class Entry(
        var manifold: ContactManifold,
        var absentFrames: Int = 0,
    )

    private val entries = LinkedHashMap<BodyPairKey, Entry>()

    public val size: Int get() = entries.size

    public fun manifoldFor(
        a: Int,
        b: Int,
    ): ContactManifold? = entries[BodyPairKey.of(a, b)]?.manifold

    public fun manifolds(): List<ContactManifold> = entries.values.map { it.manifold }

    public fun clear() {
        entries.clear()
    }

    public fun removeBody(bodyId: Int): Int {
        val keys = entries.keys.filter { it.lowId == bodyId || it.highId == bodyId }
        for (key in keys) entries.remove(key)
        return keys.size
    }

    /**
     * Merges this frame's [fresh] manifolds into the cache and returns the
     * manifolds to solve (fresh geometry, inherited impulses). Manifolds not
     * present this frame age out after [maxAbsentFrames] absences.
     */
    public fun update(fresh: List<ContactManifold>): List<ContactManifold> {
        val seen = HashSet<BodyPairKey>()
        val result = mutableListOf<ContactManifold>()
        for (manifold in fresh) {
            val key = manifold.pairKey
            require(seen.add(key)) { "duplicate manifold for pair $key in one frame" }
            val previous = entries[key]?.manifold
            if (previous != null) inheritImpulses(previous, manifold)
            entries[key] = Entry(manifold, absentFrames = 0)
            result += manifold
        }
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val (key, entry) = iterator.next()
            if (key !in seen) {
                entry.absentFrames++
                if (entry.absentFrames > maxAbsentFrames || entry.manifold.isStale()) {
                    iterator.remove()
                }
            }
        }
        return result
    }

    private fun inheritImpulses(
        previous: ContactManifold,
        fresh: ContactManifold,
    ) {
        // If the pair order flipped, tangent impulses change sign with the basis.
        val flipped = previous.bodyA.id != fresh.bodyA.id
        val usedPrevious = HashSet<Int>()
        for (point in fresh.points) {
            val matchIndex = findMatch(previous, point, usedPrevious)
            if (matchIndex < 0) continue
            usedPrevious += matchIndex
            val old = previous.points[matchIndex]
            point.normalImpulse = old.normalImpulse
            point.tangentImpulse =
                if (flipped) {
                    // Re-express in the new basis instead of guessing signs.
                    val world = previous.basis.fromTangent(old.tangentImpulse)
                    fresh.basis.toTangent(-world)
                } else {
                    val world = previous.basis.fromTangent(old.tangentImpulse)
                    fresh.basis.toTangent(world)
                }
            point.ageFrames = old.ageFrames + 1
        }
    }

    private fun findMatch(
        previous: ContactManifold,
        point: ManifoldPoint,
        used: Set<Int>,
    ): Int {
        if (point.featureId != ContactFeatureId.UNKNOWN) {
            for ((index, old) in previous.points.withIndex()) {
                if (index in used) continue
                if (old.featureId == point.featureId || old.featureId == point.featureId.flipped()) {
                    return index
                }
            }
        }
        var best = -1
        var bestDistSq = matchDistance * matchDistance
        for ((index, old) in previous.points.withIndex()) {
            if (index in used) continue
            val distSq = (old.point - point.point).lengthSquared()
            if (distSq < bestDistSq) {
                bestDistSq = distSq
                best = index
            }
        }
        return best
    }
}

/** Sleep/wake heuristics driven by manifold load instead of raw velocity. */
public object ContactSleepHeuristics {
    /**
     * A body may sleep when every manifold touching it has been persistent
     * for [minAgeFrames] and its kinetic energy per unit mass is tiny; this
     * stops piles from sleeping mid-collapse just because one frame was slow.
     */
    public fun canSleep(
        body: RigidBody3D,
        manifolds: List<ContactManifold>,
        minAgeFrames: Int = 10,
        maxSpecificEnergy: Float = 0.001f,
    ): Boolean {
        require(minAgeFrames >= 0 && maxSpecificEnergy >= 0f) { "invalid sleep thresholds" }
        if (!body.isDynamic || !body.canSleep) return false
        val touching = manifolds.filter { it.bodyA.id == body.id || it.bodyB.id == body.id }
        if (touching.isEmpty()) return false
        val persistent = touching.all { manifold -> manifold.points.all { it.ageFrames >= minAgeFrames } }
        if (!persistent) return false
        val specificEnergy =
            if (body.mass.isFinite() && body.mass > 0f) body.kineticEnergy() / body.mass else Float.MAX_VALUE
        return specificEnergy <= maxSpecificEnergy
    }

    /** Load (newtons, approx) a manifold transmits over a step of [dt]. */
    public fun transmittedForce(
        manifold: ContactManifold,
        dt: Float,
    ): Float {
        require(dt > 0f) { "dt must be > 0" }
        return manifold.totalNormalImpulse() / dt
    }

    /** True when the transmitted force exceeds [breakForce] (breakable props). */
    public fun shouldBreak(
        manifold: ContactManifold,
        dt: Float,
        breakForce: Float,
    ): Boolean {
        require(breakForce > 0f) { "breakForce must be > 0" }
        return transmittedForce(manifold, dt) > breakForce
    }
}
