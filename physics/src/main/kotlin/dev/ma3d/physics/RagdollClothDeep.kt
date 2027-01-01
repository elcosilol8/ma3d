package dev.ma3d.physics

import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max

// Wave 7 depth for characters and cloth.
//
// [ActiveRagdollController] turns the passive [Ragdoll] into the powered
// ragdoll the flagship characters need: PD "muscles" drive every bone
// toward an animated target pose with per-bone strength, a balance
// controller keeps the centre of mass over the support polygon while the
// character is still trying to stand, hits knock strength out of the
// struck limb (and its children) for a recovery window, and a get-up
// state machine blends a fallen ragdoll back to the animated pose once it
// settles. States: ANIMATED (muscles stiff, physics follows animation),
// PARTIAL (hit reaction: some bones limp), RAGDOLL (full physics),
// GETTING_UP (strength ramps back, root pulled to the stand pose).
//
// [DeepCloth] is an XPBD cloth with the production extras the base
// builder lacks: tearable structural constraints (strain threshold with
// per-constraint fatigue), aerodynamic wind/lift per triangle, self
// collision through a spatial hash with cloth thickness, pin sets that
// follow moving anchors, and a presenter mesh (positions, normals,
// triangle list that drops torn quads) for rendering. Constraints are
// solved by this class between [XpbdWorld] substeps so tearing can remove
// them; particles, colliders and integration stay in the XPBD world.
//
// Deterministic throughout: fixed iteration order, no RNG, hashes for
// replay verification.

// ----------------------------------------------------------------------
// Active ragdoll
// ----------------------------------------------------------------------

public enum class RagdollMode {
    ANIMATED,
    PARTIAL,
    RAGDOLL,
    GETTING_UP,
}

/** Animated target for one bone: where animation wants it this tick. */
public data class BoneTarget(
    public val position: Vec3,
    public val orientation: Quat = Quat.IDENTITY,
    /** Muscle strength multiplier for this bone, 0..1. */
    public val strength: Float = 1f,
) {
    init {
        require(position.isFinite()) { "target position must be finite" }
        require(strength in 0f..1f) { "strength in [0,1]" }
    }
}

/** Tuning for [ActiveRagdollController]. */
public data class ActiveRagdollConfig(
    /** Positional PD stiffness, N per metre per kg of bone mass. */
    public val muscleStiffness: Float = 260f,
    /** Positional PD damping, N s per metre per kg. */
    public val muscleDamping: Float = 22f,
    /** Angular PD stiffness, N m per radian per kg. */
    public val angularStiffness: Float = 90f,
    public val angularDamping: Float = 9f,
    /** Seconds a hit limb stays limp. */
    public val hitRecoverySeconds: Float = 0.9f,
    /** Impulse (N s) above which a hit forces full ragdoll. */
    public val knockdownImpulse: Float = 260f,
    /** Balance gain: extra root force per metre of COM offset. */
    public val balanceGain: Float = 900f,
    /** Seconds to ramp strength back during get-up. */
    public val getUpSeconds: Float = 1.4f,
    /** Max muscle force per kg, clamps PD explosions. */
    public val maxForcePerKg: Float = 400f,
) {
    init {
        require(muscleStiffness >= 0f && muscleDamping >= 0f) { "muscle PD rates >= 0" }
        require(angularStiffness >= 0f && angularDamping >= 0f) { "angular PD rates >= 0" }
        require(hitRecoverySeconds > 0f) { "hitRecoverySeconds > 0" }
        require(knockdownImpulse > 0f) { "knockdownImpulse > 0" }
        require(balanceGain >= 0f && getUpSeconds > 0f) { "balance/get-up tuning invalid" }
        require(maxForcePerKg > 0f) { "maxForcePerKg > 0" }
    }
}

/** Per-step diagnostics of the active ragdoll. */
public data class ActiveRagdollReport(
    public val mode: RagdollMode,
    public val meanPoseError: Float,
    public val maxPoseError: Float,
    public val centreOfMass: Vec3,
    public val balanceOffset: Float,
    public val limpBones: Int,
    public val strengthScale: Float,
    public val kineticEnergy: Float,
)

/**
 * Powered ragdoll over an existing [Ragdoll]. The caller supplies animated
 * bone targets each tick (from the animation graph), calls [step] before
 * integrating bone bodies, and reads [mode] to decide whether animation or
 * physics owns the rendered pose (blend by [strengthScale]).
 */
public class ActiveRagdollController(
    public val ragdoll: Ragdoll,
    public val config: ActiveRagdollConfig = ActiveRagdollConfig(),
) {
    public var mode: RagdollMode = RagdollMode.ANIMATED
        private set

    /** Global muscle strength 0..1 (ramps during get-up, 0 in ragdoll). */
    public var strengthScale: Float = 1f
        private set

    public var stepCount: Long = 0L
        private set

    private val limpTimers: MutableMap<String, Float> = mutableMapOf()
    private var getUpElapsed: Float = 0f
    private var supportCentre: Vec3 = ragdoll.centreOfMass()
    private var lastTargets: Map<String, BoneTarget> = emptyMap()

    /** Sets the ground support centre the balance controller aims for. */
    public fun setSupportCentre(centre: Vec3) {
        require(centre.isFinite()) { "support centre must be finite" }
        supportCentre = centre
    }

    public fun isLimp(boneName: String): Boolean = (limpTimers[boneName] ?: 0f) > 0f

    public fun limpBoneCount(): Int = limpTimers.values.count { it > 0f }

    /**
     * Registers a hit: impulse applied to the bone, the bone and its
     * descendants go limp for the recovery window, and a heavy enough hit
     * knocks the whole character into RAGDOLL.
     */
    public fun applyHit(
        boneName: String,
        impulse: Vec3,
        worldPoint: Vec3? = null,
    ) {
        require(impulse.isFinite()) { "impulse must be finite" }
        ragdoll.applyImpulseToBone(boneName, impulse, worldPoint)
        for (name in subtreeOf(boneName)) {
            limpTimers[name] = config.hitRecoverySeconds
        }
        if (impulse.length() >= config.knockdownImpulse) {
            mode = RagdollMode.RAGDOLL
            strengthScale = 0f
        } else if (mode == RagdollMode.ANIMATED) {
            mode = RagdollMode.PARTIAL
        }
    }

    /** Forces full ragdoll (death, explosion, scripted fall). */
    public fun knockDown() {
        mode = RagdollMode.RAGDOLL
        strengthScale = 0f
        ragdoll.wakeAll()
    }

    /** Starts get-up if ragdolled; returns false when already standing. */
    public fun beginGetUp(): Boolean {
        if (mode != RagdollMode.RAGDOLL && mode != RagdollMode.PARTIAL) return false
        mode = RagdollMode.GETTING_UP
        getUpElapsed = 0f
        limpTimers.clear()
        ragdoll.wakeAll()
        return true
    }

    /** True when the ragdoll is slow enough that get-up will look sane. */
    public fun isSettled(): Boolean = ragdoll.isAtRest(maxSpeed = 0.35f, maxAngularSpeed = 0.6f)

    private fun subtreeOf(root: String): List<String> {
        val result = mutableListOf(root)
        var frontier = listOf(root)
        while (frontier.isNotEmpty()) {
            val next = ragdoll.bones.filter { it.parent in frontier }.map { it.name }
            result.addAll(next)
            frontier = next
        }
        return result
    }

    /**
     * Applies muscle/balance forces for one tick and integrates every bone
     * body. [targets] may omit bones (they stay limp that tick).
     */
    public fun step(
        dt: Float,
        targets: Map<String, BoneTarget>,
        gravity: Vec3 = Vec3(0f, -9.81f, 0f),
    ): ActiveRagdollReport {
        require(dt.isFinite() && dt > 0f) { "dt must be positive" }
        lastTargets = targets
        decayLimpTimers(dt)
        updateMode(dt)

        var errorSum = 0f
        var errorMax = 0f
        var errorCount = 0
        if (strengthScale > 0f) {
            for (bone in ragdoll.bones) {
                val target = targets[bone.name] ?: continue
                val body = ragdoll.body(bone.name)
                val error = target.position - body.position
                errorSum += error.length()
                errorMax = max(errorMax, error.length())
                errorCount++
                if (isLimp(bone.name)) continue
                val strength = strengthScale * target.strength
                if (strength <= 0f) continue
                val mass = if (body.mass.isFinite()) body.mass else 1f
                var force =
                    error * (config.muscleStiffness * mass * strength) -
                        body.velocity * (config.muscleDamping * mass * strength)
                val maxForce = config.maxForcePerKg * mass
                val magnitude = force.length()
                if (magnitude > maxForce) force *= maxForce / magnitude
                body.applyForce(force)
                applyAngularMuscle(body, target, strength, mass)
            }
            applyBalance()
        }
        ragdoll.applyAnchorSprings(dt)
        ragdoll.applyLimits(dt)
        integrateBodies(dt, gravity)
        stepCount++
        val com = ragdoll.centreOfMass()
        val balanceOffset = Vec3(com.x - supportCentre.x, 0f, com.z - supportCentre.z).length()
        return ActiveRagdollReport(
            mode = mode,
            meanPoseError = if (errorCount > 0) errorSum / errorCount else 0f,
            maxPoseError = errorMax,
            centreOfMass = com,
            balanceOffset = balanceOffset,
            limpBones = limpBoneCount(),
            strengthScale = strengthScale,
            kineticEnergy = ragdoll.kineticEnergy(),
        )
    }

    // Limp timers decay; partial mode ends when the last limb recovers.
    private fun decayLimpTimers(dt: Float) {
        val iterator = limpTimers.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            entry.setValue(entry.value - dt)
            if (entry.value <= 0f) iterator.remove()
        }
    }

    private fun updateMode(dt: Float) {
        when (mode) {
            RagdollMode.ANIMATED -> strengthScale = 1f
            RagdollMode.PARTIAL -> {
                strengthScale = 1f
                if (limpTimers.isEmpty()) mode = RagdollMode.ANIMATED
            }
            RagdollMode.RAGDOLL -> strengthScale = 0f
            RagdollMode.GETTING_UP -> {
                getUpElapsed += dt
                val t = (getUpElapsed / config.getUpSeconds).coerceIn(0f, 1f)
                // Smoothstep ramp: gentle start, firm finish.
                strengthScale = t * t * (3f - 2f * t)
                if (t >= 1f) {
                    mode = RagdollMode.ANIMATED
                    strengthScale = 1f
                }
            }
        }
    }

    private fun integrateBodies(
        dt: Float,
        gravity: Vec3,
    ) {
        for (body in ragdoll.bodies.values) {
            body.integrate(dt, gravity)
            // Stability caps: a powered ragdoll never needs >25 m/s or
            // >35 rad/s per bone; beyond that is solver noise.
            if (body.velocity.lengthSquared() > 625f) {
                body.velocity = body.velocity.normalized() * 25f
            }
            if (body.angularVelocity.lengthSquared() > 1225f) {
                body.angularVelocity = body.angularVelocity.normalized() * 35f
            }
            if (body.orientation.length() > 1e-9f) {
                body.orientation = body.orientation.normalized()
            } else {
                body.orientation = Quat.IDENTITY
            }
        }
    }

    private fun applyAngularMuscle(
        body: RigidBody3D,
        target: BoneTarget,
        strength: Float,
        mass: Float,
    ) {
        val relative = target.orientation.normalized() * body.orientation.conjugate()
        var axisAngle = Vec3(relative.x, relative.y, relative.z)
        var w = relative.w
        if (w < 0f) {
            axisAngle = -axisAngle
            w = -w
        }
        val sinHalf = axisAngle.length()
        if (sinHalf < 1e-6f) return
        val angle = 2f * atan2(sinHalf, w)
        val axis = axisAngle / sinHalf
        var torque =
            axis * (angle * config.angularStiffness * mass * strength) -
                body.angularVelocity * (config.angularDamping * mass * strength)
        // Limb inertia is tiny; unclamped PD torque spins bones into
        // numerical explosion within a few ticks.
        val maxTorque = 55f * mass
        val torqueMagnitude = torque.length()
        if (torqueMagnitude > maxTorque) torque *= maxTorque / torqueMagnitude
        body.applyTorque(torque)
    }

    private fun applyBalance() {
        if (config.balanceGain <= 0f) return
        val com = ragdoll.centreOfMass()
        val offset = Vec3(supportCentre.x - com.x, 0f, supportCentre.z - com.z)
        if (offset.lengthSquared() < 1e-8f) return
        // Push the root bone toward the support centre; legs follow through
        // anchor springs. Scaled by strength so ragdolls do not levitate.
        val root = ragdoll.bones.firstOrNull { it.parent == null } ?: return
        val body = ragdoll.body(root.name)
        val mass = if (body.mass.isFinite()) body.mass else 1f
        body.applyForce(offset * (config.balanceGain * strengthScale) + Vec3(0f, mass * 2f * strengthScale, 0f))
    }

    /** Pose error of one bone against its last target, metres. */
    public fun poseError(boneName: String): Float {
        val target = lastTargets[boneName] ?: return 0f
        return ragdoll.body(boneName).position.distanceTo(target.position)
    }

    public fun stateHash(): Long {
        var hash = stepCount * 1099511628211L xor mode.ordinal.toLong()
        for (bone in ragdoll.bones) {
            hash = hash * 1099511628211L xor ragdoll.body(bone.name).stateHash()
        }
        hash = hash * 1099511628211L xor (strengthScale.toRawBits().toLong() and 0xFFFFFFFFL)
        return hash
    }

    public companion object {
        /** Targets that hold the ragdoll at its current bone positions. */
        public fun holdTargets(ragdoll: Ragdoll): Map<String, BoneTarget> =
            ragdoll.bones.associate { bone ->
                val body = ragdoll.body(bone.name)
                bone.name to BoneTarget(body.position, body.orientation)
            }

        /** Targets for the builder's standing humanoid at [origin]. */
        public fun standingTargets(origin: Vec3 = Vec3.ZERO): Map<String, BoneTarget> =
            RagdollBuilder.humanoidBones().associate { bone ->
                bone.name to BoneTarget(origin + bone.centre)
            }
    }
}

// ----------------------------------------------------------------------
// Deep cloth
// ----------------------------------------------------------------------

/** Kind of cloth constraint; tearing applies to structural links. */
public enum class ClothConstraintKind {
    STRUCTURAL,
    SHEAR,
    BENDING,
}

/** One tearable distance constraint between cloth particles. */
public class ClothConstraint(
    public val a: Int,
    public val b: Int,
    public val restLength: Float,
    public val kind: ClothConstraintKind,
    /** XPBD compliance alpha (m/N); 0 = rigid. */
    public val compliance: Float = 0f,
) {
    public var intact: Boolean = true
        internal set

    /** Accumulated over-strain; tearing when it crosses the threshold. */
    public var fatigue: Float = 0f
        internal set

    init {
        require(a != b) { "constraint needs two distinct particles" }
        require(restLength > 0f) { "restLength must be > 0" }
        require(compliance >= 0f) { "compliance >= 0" }
    }

    public fun currentLength(world: XpbdWorld): Float = world.particles[a].position.distanceTo(world.particles[b].position)

    public fun strain(world: XpbdWorld): Float = currentLength(world) / restLength - 1f
}

/** Tuning for [DeepCloth]. */
public data class DeepClothConfig(
    /** Strain (stretch ratio - 1) at which structural links tear. */
    public val tearStrain: Float = 0.85f,
    /** Fatigue accumulation rate under over-strain, per second. */
    public val fatigueRate: Float = 2.5f,
    /** Cloth thickness for self collision, metres. */
    public val thickness: Float = 0.02f,
    /** Aerodynamic drag coefficient for wind/lift. */
    public val aeroCoefficient: Float = 1.1f,
    /** Air density kg/m^3. */
    public val airDensity: Float = 1.225f,
    /** Solver iterations per substep for cloth constraints. */
    public val iterations: Int = 3,
    /** XPBD substeps per fixed step. */
    public val substeps: Int = 8,
) {
    init {
        require(tearStrain > 0f) { "tearStrain must be > 0" }
        require(fatigueRate >= 0f) { "fatigueRate >= 0" }
        require(thickness >= 0f) { "thickness >= 0" }
        require(aeroCoefficient >= 0f && airDensity > 0f) { "aero tuning invalid" }
        require(iterations >= 1 && substeps >= 1) { "iterations/substeps >= 1" }
    }
}

/** Wind field sample function: velocity at a point and time. */
public fun interface ClothWindField {
    public fun velocityAt(
        point: Vec3,
        timeSeconds: Float,
    ): Vec3
}

/** Diagnostics for one deep-cloth step. */
public data class DeepClothReport(
    public val stepCount: Long,
    public val intactConstraints: Int,
    public val tornThisStep: Int,
    public val maxStrain: Float,
    public val meanStrain: Float,
    public val selfCollisions: Int,
    public val kineticEnergy: Float,
    public val centroid: Vec3,
)

/** Presenter mesh for cloth: positions, normals, surviving triangles. */
public class ClothPresenterMesh(
    public val positions: List<Vec3>,
    public val normals: List<Vec3>,
    /** Triangle vertex indices into [positions], cloth-local. */
    public val triangles: List<Int>,
) {
    init {
        require(positions.size == normals.size) { "mesh arrays differ" }
        require(triangles.size % 3 == 0) { "triangles must be triples" }
    }

    public val triangleCount: Int
        get() = triangles.size / 3

    /** Total surface area of surviving triangles, m^2. */
    public fun surfaceArea(): Float {
        var total = 0f
        var index = 0
        while (index < triangles.size) {
            val a = positions[triangles[index]]
            val b = positions[triangles[index + 1]]
            val c = positions[triangles[index + 2]]
            total += 0.5f * (b - a).cross(c - a).length()
            index += 3
        }
        return total
    }
}

/**
 * Production cloth over an [XpbdWorld]: grid particles plus tearable
 * structural/shear/bending constraints, wind aerodynamics, self collision
 * and a presenter mesh. The world may be shared with other XPBD content;
 * cloth particle indices are exposed for ECS/presenter linking.
 */
public class DeepCloth(
    public val world: XpbdWorld,
    origin: Vec3,
    right: Vec3,
    down: Vec3,
    public val columns: Int,
    public val rows: Int,
    totalMass: Float,
    public val config: DeepClothConfig = DeepClothConfig(),
    pinFirstRow: Boolean = true,
) {
    /** World particle indices, row-major (rows+1) x (columns+1). */
    public val particleIndices: List<Int>

    private val mutableConstraints: MutableList<ClothConstraint> = mutableListOf()
    private val pinAnchors: MutableMap<Int, Vec3> = mutableMapOf()

    public val constraints: List<ClothConstraint>
        get() = mutableConstraints

    public var stepCount: Long = 0L
        internal set

    public var timeSeconds: Float = 0f
        private set

    public var totalTorn: Int = 0
        private set

    init {
        require(columns >= 1 && rows >= 1) { "cloth needs at least 1x1 cells" }
        require(totalMass > 0f) { "cloth mass must be positive" }
        val count = (columns + 1) * (rows + 1)
        val particleMass = totalMass / count
        val indices = mutableListOf<Int>()
        for (row in 0..rows) {
            for (col in 0..columns) {
                val position =
                    origin + right * (col.toFloat() / columns) + down * (row.toFloat() / rows)
                indices.add(
                    if (row == 0 && pinFirstRow) {
                        world.addPinnedParticle(position)
                    } else {
                        world.addParticle(position, particleMass)
                    },
                )
            }
        }
        particleIndices = indices

        fun at(
            row: Int,
            col: Int,
        ): Int = indices[row * (columns + 1) + col]

        fun link(
            a: Int,
            b: Int,
            kind: ClothConstraintKind,
            compliance: Float,
        ) {
            val rest = world.particles[a].position.distanceTo(world.particles[b].position)
            if (rest > 1e-9f) {
                mutableConstraints.add(ClothConstraint(a, b, rest, kind, compliance))
            }
        }
        for (row in 0..rows) {
            for (col in 0..columns) {
                if (col < columns) link(at(row, col), at(row, col + 1), ClothConstraintKind.STRUCTURAL, 0f)
                if (row < rows) link(at(row, col), at(row + 1, col), ClothConstraintKind.STRUCTURAL, 0f)
                if (col < columns && row < rows) {
                    link(at(row, col), at(row + 1, col + 1), ClothConstraintKind.SHEAR, 1e-5f)
                    link(at(row, col + 1), at(row + 1, col), ClothConstraintKind.SHEAR, 1e-5f)
                }
                if (col + 2 <= columns) {
                    link(at(row, col), at(row, col + 2), ClothConstraintKind.BENDING, 2e-4f)
                }
                if (row + 2 <= rows) {
                    link(at(row, col), at(row + 2, col), ClothConstraintKind.BENDING, 2e-4f)
                }
            }
        }
    }

    public fun particleAt(
        row: Int,
        col: Int,
    ): Int {
        require(row in 0..rows && col in 0..columns) { "cloth cell out of range" }
        return particleIndices[row * (columns + 1) + col]
    }

    /** Pins a cloth particle to a (possibly moving) anchor. */
    public fun pin(
        row: Int,
        col: Int,
        anchor: Vec3,
    ) {
        require(anchor.isFinite()) { "anchor must be finite" }
        pinAnchors[particleAt(row, col)] = anchor
    }

    public fun unpin(
        row: Int,
        col: Int,
    ) {
        pinAnchors.remove(particleAt(row, col))
    }

    public fun movePin(
        row: Int,
        col: Int,
        anchor: Vec3,
    ) {
        pin(row, col, anchor)
    }

    public fun intactCount(): Int = mutableConstraints.count { it.intact }

    public fun tornCount(): Int = mutableConstraints.count { !it.intact }

    public fun centroid(): Vec3 {
        var sum = Vec3.ZERO
        for (index in particleIndices) sum += world.particles[index].position
        return sum / particleIndices.size.toFloat()
    }

    public fun maxStrain(): Float {
        var worst = 0f
        for (constraint in mutableConstraints) {
            if (constraint.intact) worst = max(worst, constraint.strain(world))
        }
        return worst
    }

    /** Repairs every torn constraint (respawn, editor reset). */
    public fun repair() {
        for (constraint in mutableConstraints) {
            constraint.intact = true
            constraint.fatigue = 0f
        }
        totalTorn = 0
    }

    /**
     * Advances cloth by fixed [dt]: wind forces, XPBD substeps interleaved
     * with cloth constraint projection, tearing, self collision.
     */
    public fun step(
        dt: Float,
        wind: ClothWindField? = null,
    ): DeepClothReport {
        require(dt.isFinite() && dt > 0f) { "dt must be positive" }
        timeSeconds += dt
        val substepDt = dt / config.substeps
        repeat(config.substeps) {
            // Wind is a force: re-apply every substep, the XPBD world
            // clears external forces after each step.
            if (wind != null) applyWind(substepDt, wind)
            world.step(substepDt, substeps = 1)
            repeat(config.iterations) {
                solveConstraints(substepDt)
            }
            applyPins()
        }
        val torn = updateTearing(dt)
        val collisions = selfCollide()
        // Re-derive velocities after positional corrections.
        for (index in particleIndices) {
            val particle = world.particles[index]
            if (!particle.isPinned) {
                particle.velocity = (particle.position - particle.previousPosition) / dt
            }
        }
        stepCount++
        var strainSum = 0f
        var strainCount = 0
        var worst = 0f
        for (constraint in mutableConstraints) {
            if (!constraint.intact) continue
            val strain = abs(constraint.strain(world))
            strainSum += strain
            strainCount++
            worst = max(worst, strain)
        }
        return DeepClothReport(
            stepCount = stepCount,
            intactConstraints = intactCount(),
            tornThisStep = torn,
            maxStrain = worst,
            meanStrain = if (strainCount > 0) strainSum / strainCount else 0f,
            selfCollisions = collisions,
            kineticEnergy = kineticEnergy(),
            centroid = centroid(),
        )
    }

    private fun applyWind(
        dt: Float,
        wind: ClothWindField,
    ) {
        // Per-triangle aerodynamic force: F = 0.5 rho Cd A (n . v_rel) v_rel
        // distributed to the three vertices. Gives lift and flutter, not
        // just a uniform push.
        for (row in 0 until rows) {
            for (col in 0 until columns) {
                val a = particleAt(row, col)
                val b = particleAt(row, col + 1)
                val c = particleAt(row + 1, col)
                val d = particleAt(row + 1, col + 1)
                applyWindTriangle(a, b, c, wind)
                applyWindTriangle(b, d, c, wind)
            }
        }
        require(dt > 0f) { "dt must be positive" }
    }

    private fun applyWindTriangle(
        ia: Int,
        ib: Int,
        ic: Int,
        wind: ClothWindField,
    ) {
        val a = world.particles[ia]
        val b = world.particles[ib]
        val c = world.particles[ic]
        val normalRaw = (b.position - a.position).cross(c.position - a.position)
        val doubleArea = normalRaw.length()
        if (doubleArea < 1e-12f) return
        val normal = normalRaw / doubleArea
        val area = 0.5f * doubleArea
        val centre = (a.position + b.position + c.position) / 3f
        val clothVelocity = (a.velocity + b.velocity + c.velocity) / 3f
        val relative = wind.velocityAt(centre, timeSeconds) - clothVelocity
        val normalComponent = normal.dot(relative)
        val force =
            normal * (
                0.5f * config.airDensity * config.aeroCoefficient * area *
                    normalComponent * abs(normalComponent)
            )
        val share = force / 3f
        if (!a.isPinned) world.applyForce(ia, share)
        if (!b.isPinned) world.applyForce(ib, share)
        if (!c.isPinned) world.applyForce(ic, share)
    }

    private fun solveConstraints(h: Float) {
        for (constraint in mutableConstraints) {
            if (!constraint.intact) continue
            val pa = world.particles[constraint.a]
            val pb = world.particles[constraint.b]
            val inverseMassSum = pa.inverseMass + pb.inverseMass
            if (inverseMassSum <= 0f) continue
            val delta = pb.position - pa.position
            val length = delta.length()
            if (length < 1e-12f) continue
            val error = length - constraint.restLength
            val alphaTilde = constraint.compliance / (h * h)
            val lambda = -error / (inverseMassSum + alphaTilde)
            val correction = delta * (lambda / length)
            if (!pa.isPinned) pa.position -= correction * pa.inverseMass
            if (!pb.isPinned) pb.position += correction * pb.inverseMass
        }
    }

    private fun applyPins() {
        for ((index, anchor) in pinAnchors) {
            world.particles[index].teleport(anchor, keepVelocity = true)
        }
    }

    private fun updateTearing(dt: Float): Int {
        var torn = 0
        for (constraint in mutableConstraints) {
            if (!constraint.intact) continue
            if (constraint.kind != ClothConstraintKind.STRUCTURAL) continue
            val strain = constraint.strain(world)
            if (strain > config.tearStrain) {
                constraint.fatigue += (strain - config.tearStrain) * config.fatigueRate * dt * 60f
                if (constraint.fatigue >= 1f || strain > config.tearStrain * 2.2f) {
                    constraint.intact = false
                    torn++
                    totalTorn++
                }
            } else {
                constraint.fatigue = max(0f, constraint.fatigue - dt * 0.5f)
            }
        }
        return torn
    }

    /**
     * Self collision: spatial hash over cloth particles, push apart pairs
     * closer than [DeepClothConfig.thickness] that are not grid neighbours.
     */
    private fun selfCollide(): Int {
        if (config.thickness <= 0f) return 0
        val cellSize = config.thickness
        val hash = HashMap<Long, MutableList<Int>>()
        for ((local, index) in particleIndices.withIndex()) {
            val position = world.particles[index].position
            val key = packCell(position, cellSize)
            hash.getOrPut(key) { mutableListOf() }.add(local)
        }
        var resolved = 0
        val width = columns + 1
        for ((local, index) in particleIndices.withIndex()) {
            val particle = world.particles[index]
            if (particle.isPinned) continue
            val cx = floorCell(particle.position.x, cellSize)
            val cy = floorCell(particle.position.y, cellSize)
            val cz = floorCell(particle.position.z, cellSize)
            // 27 neighbour cells in dz/dy/dx order, flattened to one loop.
            for (cell in 0 until 27) {
                val dx = cell % 3 - 1
                val dy = cell / 3 % 3 - 1
                val dz = cell / 9 - 1
                val bucket = hash[packCellCoords(cx + dx, cy + dy, cz + dz)] ?: continue
                for (otherLocal in bucket) {
                    if (resolveSelfCollisionPair(local, particle, otherLocal, width)) resolved++
                }
            }
        }
        return resolved
    }

    /** Pushes one non-neighbour pair apart; true when a push was applied. */
    private fun resolveSelfCollisionPair(
        local: Int,
        particle: XpbdParticle,
        otherLocal: Int,
        width: Int,
    ): Boolean {
        if (otherLocal <= local) return false
        val rowDelta = abs(local / width - otherLocal / width)
        val colDelta = abs(local % width - otherLocal % width)
        if (rowDelta <= 1 && colDelta <= 1) return false
        val other = world.particles[particleIndices[otherLocal]]
        val delta = particle.position - other.position
        val distance = delta.length()
        if (distance >= config.thickness || distance < 1e-12f) return false
        val push = delta * ((config.thickness - distance) / distance * 0.5f)
        particle.position += push
        if (!other.isPinned) other.position -= push
        return true
    }

    public fun kineticEnergy(): Float {
        var total = 0f
        for (index in particleIndices) {
            val particle = world.particles[index]
            if (particle.inverseMass > 0f) {
                total += 0.5f * particle.mass * particle.velocity.lengthSquared()
            }
        }
        return total
    }

    /** Presenter mesh; quads with a torn structural edge are dropped. */
    public fun presenterMesh(): ClothPresenterMesh {
        val positions = particleIndices.map { world.particles[it].position }
        val normals = MutableList(positions.size) { Vec3.ZERO }
        val triangles = mutableListOf<Int>()
        val width = columns + 1

        fun localAt(
            row: Int,
            col: Int,
        ): Int = row * width + col

        fun edgeIntact(
            a: Int,
            b: Int,
        ): Boolean =
            mutableConstraints.any {
                it.intact &&
                    it.kind == ClothConstraintKind.STRUCTURAL &&
                    (
                        (it.a == particleIndices[a] && it.b == particleIndices[b]) ||
                            (it.a == particleIndices[b] && it.b == particleIndices[a])
                    )
            }
        for (row in 0 until rows) {
            for (col in 0 until columns) {
                val a = localAt(row, col)
                val b = localAt(row, col + 1)
                val c = localAt(row + 1, col)
                val d = localAt(row + 1, col + 1)
                if (edgeIntact(a, b) && edgeIntact(a, c)) {
                    triangles.add(a)
                    triangles.add(b)
                    triangles.add(c)
                }
                if (edgeIntact(b, d) && edgeIntact(c, d)) {
                    triangles.add(b)
                    triangles.add(d)
                    triangles.add(c)
                }
            }
        }
        var index = 0
        while (index < triangles.size) {
            val ia = triangles[index]
            val ib = triangles[index + 1]
            val ic = triangles[index + 2]
            val normal =
                (positions[ib] - positions[ia]).cross(positions[ic] - positions[ia])
            normals[ia] += normal
            normals[ib] += normal
            normals[ic] += normal
            index += 3
        }
        val normalized =
            normals.map { normal ->
                if (normal.lengthSquared() > 1e-12f) normal.normalized() else Vec3(0f, 0f, 1f)
            }
        return ClothPresenterMesh(positions, normalized, triangles)
    }

    public fun stateHash(): Long {
        var hash = stepCount * 1099511628211L xor totalTorn.toLong()
        for (index in particleIndices) {
            val particle = world.particles[index]
            hash = hash * 1099511628211L xor (
                particle.position.x
                    .toRawBits()
                    .toLong() and 0xFFFFFFFFL
            )
            hash = hash * 1099511628211L xor (
                particle.position.y
                    .toRawBits()
                    .toLong() and 0xFFFFFFFFL
            )
            hash = hash * 1099511628211L xor (
                particle.position.z
                    .toRawBits()
                    .toLong() and 0xFFFFFFFFL
            )
        }
        for (constraint in mutableConstraints) {
            hash = hash * 31L + if (constraint.intact) 1L else 0L
        }
        return hash
    }

    private companion object {
        private fun floorCell(
            value: Float,
            cellSize: Float,
        ): Int = kotlin.math.floor(value / cellSize).toInt()

        private fun packCellCoords(
            x: Int,
            y: Int,
            z: Int,
        ): Long {
            val bias = 1 shl 20
            val mask = (1L shl 21) - 1L
            return (((x + bias).toLong() and mask) shl 42) or
                (((y + bias).toLong() and mask) shl 21) or
                ((z + bias).toLong() and mask)
        }

        private fun packCell(
            position: Vec3,
            cellSize: Float,
        ): Long =
            packCellCoords(
                floorCell(position.x, cellSize),
                floorCell(position.y, cellSize),
                floorCell(position.z, cellSize),
            )
    }
}
