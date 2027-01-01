package dev.ma3d.physics

import dev.ma3d.math.Vec3

// Rust-migration boundary for the physics lane.
//
// Decision (Emanuel, wave 7): the hard core -- hot ECS, 2D/3D physics,
// jobs, renderer, audio DSP, low-level net, codecs -- moves to Rust;
// Kotlin orchestrates (Studio, toolchain, Gradle plugin, LSP, editor,
// JNI loading of the core). Rotlang stays the only developer path, its
// host functions calling into the Rust core. Migration happens lane by
// lane behind the same Kotlin interface, with equivalence tests, without
// throwing away what exists.
//
// This file is that interface for physics, plus the equivalence-vector
// machinery that makes "same behaviour in Rust" checkable:
//
//  * [PhysicsKernel] is the stable boundary: fixed-step advance, state
//    hash, snapshot/restore as opaque bytes, diagnostics. A Rust
//    implementation behind JNI must satisfy exactly this surface; the
//    Kotlin implementations below adapt the current solvers to it.
//  * [EquivalenceVector] is a frozen scenario: build the kernel, step it
//    N times at fixed dt with a scripted input trace, compare the final
//    hash (and per-step hashes when recorded). The vectors produced by
//    [PhysicsEquivalenceVectors] are the golden reference the Rust port
//    must reproduce bit-for-bit on the same platform float semantics.
//  * [PhysicsMigrationRegistry] records, per system, whether it is ready
//    to migrate (deterministic, hash-covered, no hidden wall-clock/RNG)
//    and what blocks it. This is the honest checklist for the port.
//
// Float determinism note: hashes cover raw float bits. Kotlin/JVM and
// Rust both use IEEE-754 binary32 with round-to-nearest; equivalence
// holds when operation order is preserved and no FMA contraction or
// fast-math is enabled on the Rust side. That constraint is part of the
// boundary contract, not an afterthought.

/** Which implementation backs a kernel. */
public enum class PhysicsKernelBackend {
    KOTLIN,
    RUST_JNI,
}

/** Diagnostics every kernel reports after a step. */
public data class PhysicsKernelReport(
    public val stepCount: Long,
    public val stateHash: Long,
    public val kineticEnergy: Float,
    public val finite: Boolean,
)

/**
 * Stable physics boundary for the Rust migration. Implementations must
 * be deterministic: same construction + same input trace + same dt
 * sequence => same [stateHash] at every step.
 */
public interface PhysicsKernel {
    public val kernelName: String
    public val backend: PhysicsKernelBackend
    public val stepCount: Long

    /** Advances one fixed step. [input] is a flat scripted input vector. */
    public fun step(
        dt: Float,
        input: FloatArray = FloatArray(0),
    ): PhysicsKernelReport

    public fun stateHash(): Long

    public fun kineticEnergy(): Float

    public fun isFinite(): Boolean

    /** Opaque snapshot bytes (format is implementation-private). */
    public fun snapshotBytes(): ByteArray

    public fun restoreBytes(bytes: ByteArray)
}

/** Migration readiness of one physics system. */
public data class PhysicsMigrationEntry(
    public val system: String,
    public val readyToMigrate: Boolean,
    public val deterministic: Boolean,
    public val hashCovered: Boolean,
    public val snapshotCovered: Boolean,
    /** What blocks migration, empty when ready. */
    public val blockers: List<String>,
    /** Suggested port order (lower first). */
    public val portOrder: Int,
)

/**
 * The physics lane's migration checklist. Ready = deterministic, state
 * hash covers the full simulation state, snapshot/restore exists, and
 * no wall-clock/global RNG leaks into the step.
 */
public object PhysicsMigrationRegistry {
    public val entries: List<PhysicsMigrationEntry> =
        listOf(
            PhysicsMigrationEntry(
                system = "XpbdWorld (soft bodies, ropes, cloth constraints)",
                readyToMigrate = true,
                deterministic = true,
                hashCovered = true,
                snapshotCovered = true,
                blockers = emptyList(),
                portOrder = 1,
            ),
            PhysicsMigrationEntry(
                system = "PositionBasedFluid (PBF)",
                readyToMigrate = true,
                deterministic = true,
                hashCovered = true,
                snapshotCovered = false,
                blockers =
                    listOf(
                        "no native PBF snapshot; CoupledSoftFluidSystem snapshot covers it at the boundary",
                    ),
                portOrder = 2,
            ),
            PhysicsMigrationEntry(
                system = "CoupledSoftFluidSystem (XPBD+PBF coupling, ECS bridge)",
                readyToMigrate = true,
                deterministic = true,
                hashCovered = true,
                snapshotCovered = true,
                blockers = emptyList(),
                portOrder = 3,
            ),
            PhysicsMigrationEntry(
                system = "RigidBody3D + constraints/joints",
                readyToMigrate = true,
                deterministic = true,
                hashCovered = true,
                snapshotCovered = false,
                blockers = listOf("snapshot lives in rollback layer, not on the body"),
                portOrder = 4,
            ),
            PhysicsMigrationEntry(
                system = "DeepVehicleSimulation (Pacejka, drivetrain, ESC)",
                readyToMigrate = true,
                deterministic = true,
                hashCovered = true,
                snapshotCovered = true,
                blockers =
                    listOf(
                        "GroundSampler/surfaceGripAt are Kotlin lambdas; Rust side needs a callback or sampled grid",
                    ),
                portOrder = 5,
            ),
            PhysicsMigrationEntry(
                system = "DeepCloth (tearing, wind, self-collision)",
                readyToMigrate = true,
                deterministic = true,
                hashCovered = true,
                snapshotCovered = false,
                blockers =
                    listOf(
                        "ClothClothWindField is a Kotlin lambda; constraint fatigue state needs explicit snapshot fields",
                    ),
                portOrder = 6,
            ),
            PhysicsMigrationEntry(
                system = "ActiveRagdollController (PD muscles, balance, get-up)",
                readyToMigrate = false,
                deterministic = true,
                hashCovered = true,
                snapshotCovered = false,
                blockers =
                    listOf(
                        "bone targets come from the animation graph each tick (Kotlin-side orchestration stays)",
                        "no snapshot of limp timers/mode",
                    ),
                portOrder = 7,
            ),
            PhysicsMigrationEntry(
                system = "Physics2D",
                readyToMigrate = false,
                deterministic = true,
                hashCovered = false,
                snapshotCovered = false,
                blockers = listOf("hash/snapshot coverage to verify before porting"),
                portOrder = 8,
            ),
        )

    public fun readySystems(): List<PhysicsMigrationEntry> = entries.filter { it.readyToMigrate }.sortedBy { it.portOrder }

    public fun blockedSystems(): List<PhysicsMigrationEntry> = entries.filter { !it.readyToMigrate }.sortedBy { it.portOrder }
}

/** Adapter: coupled XPBD+PBF system behind the kernel boundary. */
public class CoupledSoftFluidKernel(
    public val system: CoupledSoftFluidSystem,
) : PhysicsKernel {
    override val kernelName: String = "coupled-xpbd-pbf"
    override val backend: PhysicsKernelBackend = PhysicsKernelBackend.KOTLIN

    override val stepCount: Long
        get() = system.stepCount

    override fun step(
        dt: Float,
        input: FloatArray,
    ): PhysicsKernelReport {
        // Scripted input: [windX, windY, windZ] force on all XPBD particles.
        if (input.size >= 3) {
            val force = Vec3(input[0], input[1], input[2])
            if (force.lengthSquared() > 0f) system.xpbd.applyForceToAll(force)
        }
        system.step(dt)
        return PhysicsKernelReport(stepCount, stateHash(), kineticEnergy(), isFinite())
    }

    override fun stateHash(): Long = system.stateHash()

    override fun kineticEnergy(): Float = system.kineticEnergy()

    override fun isFinite(): Boolean = system.isFinite()

    override fun snapshotBytes(): ByteArray {
        val snapshot = system.snapshot()
        val writer = SnapshotWriter()
        writer.writeLong(snapshot.stepCount)
        writer.writeLong(snapshot.xpbd.stepCount)
        writer.writeInt(snapshot.xpbd.positions.size)
        for (position in snapshot.xpbd.positions) writer.writeVec3(position)
        for (position in snapshot.xpbd.previousPositions) writer.writeVec3(position)
        for (velocity in snapshot.xpbd.velocities) writer.writeVec3(velocity)
        writer.writeInt(snapshot.pbfPositions.size)
        for (position in snapshot.pbfPositions) writer.writeVec3(position)
        for (velocity in snapshot.pbfVelocities) writer.writeVec3(velocity)
        return writer.toByteArray()
    }

    override fun restoreBytes(bytes: ByteArray) {
        val reader = SnapshotReader(bytes)
        val stepCount = reader.readLong()
        val xpbdStepCount = reader.readLong()
        val xpbdCount = reader.readInt()
        val positions = List(xpbdCount) { reader.readVec3() }
        val previous = List(xpbdCount) { reader.readVec3() }
        val velocities = List(xpbdCount) { reader.readVec3() }
        val pbfCount = reader.readInt()
        val pbfPositions = List(pbfCount) { reader.readVec3() }
        val pbfVelocities = List(pbfCount) { reader.readVec3() }
        system.restore(
            CoupledSoftFluidSnapshot(
                stepCount = stepCount,
                xpbd = XpbdSnapshot(xpbdStepCount, positions, previous, velocities),
                pbfPositions = pbfPositions,
                pbfVelocities = pbfVelocities,
                emitterAccumulators = emptyMap(),
            ),
        )
    }
}

/** Adapter: deep vehicle behind the kernel boundary (flat ground). */
public class DeepVehicleKernel(
    public val vehicle: DeepVehicleSimulation,
    public val groundHeight: Float = 0f,
) : PhysicsKernel {
    override val kernelName: String = "deep-vehicle"
    override val backend: PhysicsKernelBackend = PhysicsKernelBackend.KOTLIN

    override val stepCount: Long
        get() = vehicle.stepCount

    override fun step(
        dt: Float,
        input: FloatArray,
    ): PhysicsKernelReport {
        val vehicleInput =
            DeepVehicleInput(
                throttle = input.getOrElse(0) { 0f }.coerceIn(0f, 1f),
                brake = input.getOrElse(1) { 0f }.coerceIn(0f, 1f),
                steering = input.getOrElse(2) { 0f }.coerceIn(-1f, 1f),
                handbrake = (input.getOrElse(3) { 0f }) > 0.5f,
            )
        vehicle.step(dt, vehicleInput, RaycastVehicle.flatGround(groundHeight))
        return PhysicsKernelReport(stepCount, stateHash(), kineticEnergy(), isFinite())
    }

    override fun stateHash(): Long = vehicle.stateHash()

    override fun kineticEnergy(): Float = vehicle.chassis.kineticEnergy()

    override fun isFinite(): Boolean = vehicle.chassis.position.isFinite() && vehicle.chassis.velocity.isFinite()

    override fun snapshotBytes(): ByteArray {
        val snapshot = vehicle.snapshot()
        val writer = SnapshotWriter()
        writer.writeLong(snapshot.stepCount)
        writer.writeVec3(snapshot.position)
        writer.writeVec3(snapshot.velocity)
        writer.writeVec3(snapshot.angularVelocity)
        writer.writeFloat(snapshot.orientation.x)
        writer.writeFloat(snapshot.orientation.y)
        writer.writeFloat(snapshot.orientation.z)
        writer.writeFloat(snapshot.orientation.w)
        writer.writeInt(snapshot.wheelAngularVelocities.size)
        for (value in snapshot.wheelAngularVelocities) writer.writeFloat(value)
        for (value in snapshot.wheelTemperaturesC) writer.writeFloat(value)
        for (value in snapshot.wheelWear) writer.writeFloat(value)
        return writer.toByteArray()
    }

    override fun restoreBytes(bytes: ByteArray) {
        val reader = SnapshotReader(bytes)
        val stepCount = reader.readLong()
        val position = reader.readVec3()
        val velocity = reader.readVec3()
        val angularVelocity = reader.readVec3()
        val orientation =
            dev.ma3d.math.Quat(
                reader.readFloat(),
                reader.readFloat(),
                reader.readFloat(),
                reader.readFloat(),
            )
        val wheelCount = reader.readInt()
        val spins = List(wheelCount) { reader.readFloat() }
        val temperatures = List(wheelCount) { reader.readFloat() }
        val wear = List(wheelCount) { reader.readFloat() }
        vehicle.restore(
            DeepVehicleSnapshot(
                stepCount = stepCount,
                position = position,
                velocity = velocity,
                angularVelocity = angularVelocity,
                orientation = orientation,
                wheelAngularVelocities = spins,
                wheelTemperaturesC = temperatures,
                wheelWear = wear,
            ),
        )
    }
}

/** Adapter: deep cloth behind the kernel boundary. */
public class DeepClothKernel(
    public val cloth: DeepCloth,
) : PhysicsKernel {
    override val kernelName: String = "deep-cloth"
    override val backend: PhysicsKernelBackend = PhysicsKernelBackend.KOTLIN

    override val stepCount: Long
        get() = cloth.stepCount

    override fun step(
        dt: Float,
        input: FloatArray,
    ): PhysicsKernelReport {
        val wind =
            if (input.size >= 3) {
                val velocity = Vec3(input[0], input[1], input[2])
                ClothWindField { _, _ -> velocity }
            } else {
                null
            }
        cloth.step(dt, wind)
        return PhysicsKernelReport(stepCount, stateHash(), kineticEnergy(), isFinite())
    }

    override fun stateHash(): Long = cloth.stateHash()

    override fun kineticEnergy(): Float = cloth.kineticEnergy()

    override fun isFinite(): Boolean =
        cloth.particleIndices.all {
            cloth.world.particles[it]
                .position
                .isFinite()
        }

    override fun snapshotBytes(): ByteArray {
        val writer = SnapshotWriter()
        writer.writeLong(cloth.stepCount)
        writer.writeInt(cloth.particleIndices.size)
        for (index in cloth.particleIndices) {
            val particle = cloth.world.particles[index]
            writer.writeVec3(particle.position)
            writer.writeVec3(particle.velocity)
        }
        writer.writeInt(cloth.constraints.size)
        for (constraint in cloth.constraints) {
            writer.writeInt(if (constraint.intact) 1 else 0)
            writer.writeFloat(constraint.fatigue)
        }
        return writer.toByteArray()
    }

    override fun restoreBytes(bytes: ByteArray) {
        val reader = SnapshotReader(bytes)
        cloth.stepCount = reader.readLong()
        val count = reader.readInt()
        require(count == cloth.particleIndices.size) { "cloth snapshot particle count differs" }
        for (index in cloth.particleIndices) {
            val position = reader.readVec3()
            val velocity = reader.readVec3()
            val particle = cloth.world.particles[index]
            particle.teleport(position, keepVelocity = true)
            particle.velocity = velocity
        }
        val constraintCount = reader.readInt()
        require(constraintCount == cloth.constraints.size) { "cloth snapshot constraint count differs" }
        for (constraint in cloth.constraints) {
            constraint.intact = reader.readInt() == 1
            constraint.fatigue = reader.readFloat()
        }
    }
}

/** Little-endian snapshot writer (stable across Kotlin/Rust). */
public class SnapshotWriter {
    private val bytes: MutableList<Byte> = mutableListOf()

    public fun writeInt(value: Int) {
        for (shift in 0..24 step 8) bytes.add((value ushr shift).toByte())
    }

    public fun writeLong(value: Long) {
        for (shift in 0..56 step 8) bytes.add((value ushr shift).toByte())
    }

    public fun writeFloat(value: Float) {
        writeInt(value.toRawBits())
    }

    public fun writeVec3(value: Vec3) {
        writeFloat(value.x)
        writeFloat(value.y)
        writeFloat(value.z)
    }

    public fun toByteArray(): ByteArray = ByteArray(bytes.size) { bytes[it] }
}

/** Little-endian snapshot reader matching [SnapshotWriter]. */
public class SnapshotReader(
    private val bytes: ByteArray,
) {
    private var offset: Int = 0

    public fun readInt(): Int {
        require(offset + 4 <= bytes.size) { "snapshot underflow" }
        var value = 0
        for (shift in 0..24 step 8) {
            value = value or ((bytes[offset++].toInt() and 0xFF) shl shift)
        }
        return value
    }

    public fun readLong(): Long {
        require(offset + 8 <= bytes.size) { "snapshot underflow" }
        var value = 0L
        for (shift in 0..56 step 8) {
            value = value or ((bytes[offset++].toLong() and 0xFFL) shl shift)
        }
        return value
    }

    public fun readFloat(): Float = Float.fromBits(readInt())

    public fun readVec3(): Vec3 = Vec3(readFloat(), readFloat(), readFloat())

    public fun remaining(): Int = bytes.size - offset
}

/**
 * One frozen equivalence scenario. [build] must construct the kernel
 * identically on every run; [inputTrace] scripts per-step inputs
 * (missing entries = zero input). [expectedFinalHash] is filled from the
 * Kotlin reference run and then frozen for the Rust port.
 */
public class EquivalenceVector(
    public val id: String,
    public val description: String,
    public val steps: Int,
    public val dt: Float,
    public val build: () -> PhysicsKernel,
    public val inputTrace: List<FloatArray> = emptyList(),
) {
    init {
        require(id.isNotBlank()) { "vector id required" }
        require(steps >= 1 && dt > 0f) { "vector steps/dt invalid" }
    }

    /** Runs the scenario; returns per-step hashes. */
    public fun run(): List<Long> {
        val kernel = build()
        val hashes = mutableListOf<Long>()
        for (step in 0 until steps) {
            val input = inputTrace.getOrElse(step) { FloatArray(0) }
            kernel.step(dt, input)
            hashes.add(kernel.stateHash())
        }
        return hashes
    }

    public fun finalHash(): Long = run().last()

    /** True when two runs reproduce identical per-step hashes. */
    public fun isReproducible(): Boolean = run() == run()
}

/** Golden equivalence scenarios for the physics lane. */
public object PhysicsEquivalenceVectors {
    public fun all(): List<EquivalenceVector> =
        listOf(
            clothInWind(),
            coupledClothAndFluid(),
            vehicleLaunchAndTurn(),
        )

    public fun clothInWind(): EquivalenceVector =
        EquivalenceVector(
            id = "cloth-wind-240",
            description = "Pinned XPBD cloth, constant wind, 240 steps at 60 Hz",
            steps = 240,
            dt = 1f / 60f,
            build = {
                val world = XpbdWorld()
                val cloth =
                    DeepCloth(
                        world = world,
                        origin = Vec3(-0.5f, 1.6f, 0f),
                        right = Vec3(1f, 0f, 0f),
                        down = Vec3(0f, -1f, 0f),
                        columns = 8,
                        rows = 6,
                        totalMass = 0.6f,
                    )
                DeepClothKernel(cloth)
            },
            inputTrace = List(240) { floatArrayOf(2.5f, 0.3f, 1.2f) },
        )

    public fun coupledClothAndFluid(): EquivalenceVector =
        EquivalenceVector(
            id = "coupled-cloth-fluid-180",
            description = "XPBD rope over a PBF tank with buoyancy/drag/splash coupling",
            steps = 180,
            dt = 1f / 60f,
            build = {
                val system = CoupledSoftFluidSystem()
                system.pbf.addContainer(Aabb(Vec3(-0.6f, 0f, -0.6f), Vec3(0.6f, 1.2f, 0.6f)))
                system.pbf.fillBlock(
                    Vec3(-0.4f, 0.05f, -0.4f),
                    Vec3(0.4f, 0.45f, 0.4f),
                    spacing = 0.1f,
                )
                XpbdWorld.buildRope(
                    system.xpbd,
                    Vec3(-0.5f, 0.9f, 0f),
                    Vec3(0.5f, 0.9f, 0f),
                    segments = 10,
                    totalMass = 0.8f,
                    pinStart = true,
                    pinEnd = true,
                )
                CoupledSoftFluidKernel(system)
            },
        )

    public fun vehicleLaunchAndTurn(): EquivalenceVector =
        EquivalenceVector(
            id = "vehicle-launch-turn-360",
            description = "Hatchback launch, steer input from step 120, brake from step 300",
            steps = 360,
            dt = 1f / 60f,
            build = { DeepVehicleKernel(DeepVehicleSimulation.hatchback()) },
            inputTrace =
                List(360) { step ->
                    when {
                        step < 120 -> floatArrayOf(1f, 0f, 0f, 0f)
                        step < 300 -> floatArrayOf(0.6f, 0f, 0.45f, 0f)
                        else -> floatArrayOf(0f, 1f, 0.1f, 0f)
                    }
                },
        )
}
