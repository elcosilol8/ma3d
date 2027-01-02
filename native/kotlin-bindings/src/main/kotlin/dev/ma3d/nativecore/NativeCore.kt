package dev.ma3d.nativecore

import java.io.File

/**
 * Kotlin side of the Ma3d native core (ADR-0044): loads the Rust
 * `ma3d-native` cdylib and exposes its hot systems behind the same
 * interfaces the pure-Kotlin implementations use, so migration is a
 * wiring choice per system, not a rewrite of callers.
 *
 * Loading follows the AotNativeLibrary pattern exactly: typed
 * results, no exceptions crossing the API, ABI version verified
 * before first use. The raw JNI shim in Rust (no `jni` crate, no
 * JNA) binds the `external fun`s below on desktop JVM and
 * Android/ART from the same library file.
 *
 * Threading: stateless calls (checksums, codecs, broadphase) are
 * safe from any thread. Handles (biquad, physics, ECS) are owned by
 * one wrapper instance and must be used from one thread at a time,
 * exactly like their Kotlin counterparts; wrappers are
 * [AutoCloseable] and guard against double-close.
 */
public class NativeCore private constructor(
    /** Path or name the library was loaded from. */
    public val libraryPath: String,
    /** ABI version reported by the native shim. */
    public val abiVersion: Int,
) {
    // ---- stateless batch systems -----------------------------------

    /** CRC-32 (IEEE), identical to `dev.ma3d.core.Checksums.crc32`. */
    public fun crc32(data: ByteArray): Int = nativeCrc32(data)

    /** FNV-1a 64-bit, identical to `Checksums.fnv1a64`. */
    public fun fnv1a64(data: ByteArray): Long = nativeFnv1a64(data)

    /**
     * M3DZ compression, byte-identical to `Ma3dDeflate.compress`.
     * Typed result: native failures are values, never exceptions.
     */
    public fun deflateCompress(data: ByteArray): NativeResult<ByteArray> {
        val out = nativeDeflateCompress(data)
        return if (out != null) {
            NativeResult.Ok(out)
        } else {
            NativeResult.Failed(nativeLastError())
        }
    }

    /** M3DZ decompression with size + CRC verification. */
    public fun deflateDecompress(data: ByteArray): NativeResult<ByteArray> {
        val out = nativeDeflateDecompress(data)
        return if (out != null) {
            NativeResult.Ok(out)
        } else {
            NativeResult.Failed(nativeLastError())
        }
    }

    /**
     * Broadphase pairs over flat buffers: [ids] plus 6 floats per
     * entry in [bounds] (min xyz, max xyz). Returns flat sorted
     * pairs `(first, second)` with `first < second`, the same
     * contract as `dev.ma3d.physics.Broadphase.pairs`.
     * Strategy: 0 brute force, 1 sweep-and-prune, 2 uniform grid.
     */
    public fun broadphasePairs(
        ids: IntArray,
        bounds: FloatArray,
        strategy: Int = STRATEGY_SWEEP_AND_PRUNE,
        cellSize: Float = 1f,
    ): NativeResult<IntArray> {
        if (bounds.size != ids.size * 6) {
            return NativeResult.Failed(
                "bounds must hold 6 floats per id, got ${bounds.size} for ${ids.size} ids",
            )
        }
        val out = nativeBroadphasePairs(ids, bounds, strategy, cellSize)
        return if (out != null) {
            NativeResult.Ok(out)
        } else {
            NativeResult.Failed(nativeLastError())
        }
    }

    /**
     * LZ4-framed compression (4-byte length + LZ4 block), for save
     * blobs and snapshots where decompression speed matters.
     */
    public fun lz4Compress(data: ByteArray): NativeResult<ByteArray> {
        val out = nativeLz4Compress(data)
        return if (out != null) {
            NativeResult.Ok(out)
        } else {
            NativeResult.Failed(nativeLastError())
        }
    }

    /** Inverse of [lz4Compress]; typed failure on corrupt input. */
    public fun lz4Decompress(data: ByteArray): NativeResult<ByteArray> {
        val out = nativeLz4Decompress(data)
        return if (out != null) {
            NativeResult.Ok(out)
        } else {
            NativeResult.Failed(nativeLastError())
        }
    }

    // ---- handle factories ------------------------------------------

    /** Creates a native RBJ biquad (see [NativeBiquad]). */
    public fun createBiquad(
        type: Int,
        frequencyHz: Double,
        q: Double = 0.7071,
        gainDb: Double = 0.0,
        sampleRate: Int = 44100,
    ): NativeResult<NativeBiquad> {
        val handle = nativeBiquadCreate(type, frequencyHz, q, gainDb, sampleRate)
        return if (handle != 0L) {
            NativeResult.Ok(NativeBiquad(handle))
        } else {
            NativeResult.Failed(nativeLastError())
        }
    }

    /** Creates a native fixed-step physics world. */
    public fun createPhysicsWorld(
        gravityX: Float = 0f,
        gravityY: Float = -9.81f,
        gravityZ: Float = 0f,
        fixedTimeStep: Float = 1f / 60f,
    ): NativeResult<NativePhysicsWorld> {
        val handle = nativePhysicsCreate(gravityX, gravityY, gravityZ, fixedTimeStep)
        return if (handle != 0L) {
            NativeResult.Ok(NativePhysicsWorld(handle))
        } else {
            NativeResult.Failed(nativeLastError())
        }
    }

    /**
     * Creates a native 6DOF rigid-body world (wave 9): dynamic
     * oriented boxes and spheres with rotation, torque, friction
     * and restitution colliding with each other — the rotational
     * counterpart of [createPhysicsWorld], whose translation-only
     * semantics stay pinned to the Kotlin world.
     */
    public fun createWorld6(
        gravityX: Float = 0f,
        gravityY: Float = -9.81f,
        gravityZ: Float = 0f,
        fixedTimeStep: Float = 1f / 60f,
    ): NativeResult<NativeWorld6> {
        val handle = nativeWorld6Create(gravityX, gravityY, gravityZ, fixedTimeStep)
        return if (handle != 0L) {
            NativeResult.Ok(NativeWorld6(handle))
        } else {
            NativeResult.Failed(nativeLastError())
        }
    }

    /** Creates a native archetype ECS world. */
    public fun createEcsWorld(): NativeEcsWorld = NativeEcsWorld(nativeEcsCreate())

    /** Last native error text on this thread. */
    public fun lastError(): String = nativeLastError()

    @Suppress("TooManyFunctions") // flat JNI entry-point table
    public companion object {
        /** ABI version this binding expects. */
        public const val EXPECTED_ABI_VERSION: Int = 1

        public const val STRATEGY_BRUTE_FORCE: Int = 0
        public const val STRATEGY_SWEEP_AND_PRUNE: Int = 1
        public const val STRATEGY_UNIFORM_GRID: Int = 2

        public const val BIQUAD_LOWPASS: Int = 0
        public const val BIQUAD_HIGHPASS: Int = 1
        public const val BIQUAD_BANDPASS: Int = 2
        public const val BIQUAD_NOTCH: Int = 3
        public const val BIQUAD_PEAKING: Int = 4
        public const val BIQUAD_LOW_SHELF: Int = 5
        public const val BIQUAD_HIGH_SHELF: Int = 6

        /**
         * Loads the native core at [path] (`.so`/`.dll`/`.dylib`
         * from `cargo build --release -p ma3d-native`) and verifies
         * its ABI version. Typed result, AotNativeLibrary pattern.
         */
        public fun load(path: String): NativeLoadResult {
            val file = File(path)
            if (!file.isFile) {
                return NativeLoadResult.Failed(
                    "native core library not found: ${file.absolutePath}",
                )
            }
            return try {
                System.load(file.absolutePath)
                verify(file.absolutePath)
            } catch (error: UnsatisfiedLinkError) {
                NativeLoadResult.Failed(
                    "could not load ${file.absolutePath}: ${error.message}",
                )
            }
        }

        /**
         * Loads by library name from `java.library.path` / the app
         * native library directory (Android `jniLibs`, desktop
         * bundle): `loadLibrary("ma3d_native")`.
         */
        public fun loadLibrary(name: String = "ma3d_native"): NativeLoadResult =
            try {
                System.loadLibrary(name)
                verify(name)
            } catch (error: UnsatisfiedLinkError) {
                NativeLoadResult.Failed("could not load library '$name': ${error.message}")
            }

        private fun verify(path: String): NativeLoadResult {
            val version = nativeAbiVersion()
            return if (version != EXPECTED_ABI_VERSION) {
                NativeLoadResult.Failed(
                    "native core ABI mismatch: library reports $version, " +
                        "binding expects $EXPECTED_ABI_VERSION; rebuild native/",
                )
            } else {
                NativeLoadResult.Ok(NativeCore(path, version))
            }
        }

        @JvmStatic
        private external fun nativeAbiVersion(): Int

        @JvmStatic
        public external fun nativeLastError(): String

        @JvmStatic
        private external fun nativeCrc32(data: ByteArray): Int

        @JvmStatic
        private external fun nativeFnv1a64(data: ByteArray): Long

        @JvmStatic
        private external fun nativeDeflateCompress(data: ByteArray): ByteArray?

        @JvmStatic
        private external fun nativeDeflateDecompress(data: ByteArray): ByteArray?

        @JvmStatic
        private external fun nativeBroadphasePairs(
            ids: IntArray,
            bounds: FloatArray,
            strategy: Int,
            cellSize: Float,
        ): IntArray?

        @JvmStatic
        private external fun nativeBiquadCreate(
            type: Int,
            frequencyHz: Double,
            q: Double,
            gainDb: Double,
            sampleRate: Int,
        ): Long

        @JvmStatic
        private external fun nativePhysicsCreate(
            gravityX: Float,
            gravityY: Float,
            gravityZ: Float,
            fixedTimeStep: Float,
        ): Long

        @JvmStatic
        private external fun nativeEcsCreate(): Long

        @JvmStatic
        public external fun nativeBiquadProcess(
            handle: Long,
            buffer: FloatArray,
        ): Int

        @JvmStatic
        public external fun nativeBiquadDestroy(handle: Long)

        @JvmStatic
        public external fun nativePhysicsDestroy(handle: Long)

        @JvmStatic
        public external fun nativePhysicsAddSphere(
            handle: Long,
            x: Float,
            y: Float,
            z: Float,
            radius: Float,
            mass: Float,
            restitution: Float,
            friction: Float,
        ): Int

        @JvmStatic
        public external fun nativePhysicsAddStaticPlane(
            handle: Long,
            normalX: Float,
            normalY: Float,
            normalZ: Float,
            distance: Float,
            restitution: Float,
            friction: Float,
        ): Int

        @JvmStatic
        public external fun nativePhysicsStep(handle: Long): Int

        @JvmStatic
        private external fun nativeLz4Compress(data: ByteArray): ByteArray?

        @JvmStatic
        private external fun nativeLz4Decompress(data: ByteArray): ByteArray?

        @JvmStatic
        public external fun nativePhysicsAddSpheresBatch(
            handle: Long,
            data: FloatArray,
        ): IntArray?

        @JvmStatic
        public external fun nativePhysicsStepN(
            handle: Long,
            count: Int,
        ): Int

        @JvmStatic
        public external fun nativePhysicsBodyStates(
            handle: Long,
            out: FloatArray,
        ): Int

        @JvmStatic
        public external fun nativePhysicsSetSleeping(
            handle: Long,
            enabled: Int,
            linearSpeedThreshold: Float,
            timeToSleep: Float,
            wakeImpactSpeed: Float,
        ): Int

        @JvmStatic
        public external fun nativePhysicsWakeBody(
            handle: Long,
            bodyId: Int,
        ): Int

        @JvmStatic
        public external fun nativePhysicsLastStepStats(handle: Long): IntArray?

        @JvmStatic
        public external fun nativePhysicsStateHash(handle: Long): Long

        @JvmStatic
        private external fun nativeWorld6Create(
            gravityX: Float,
            gravityY: Float,
            gravityZ: Float,
            fixedTimeStep: Float,
        ): Long

        @JvmStatic
        public external fun nativeWorld6Destroy(handle: Long)

        @JvmStatic
        public external fun nativeWorld6AddStaticPlane(
            handle: Long,
            normalX: Float,
            normalY: Float,
            normalZ: Float,
            distance: Float,
            restitution: Float,
            friction: Float,
        ): Int

        @JvmStatic
        public external fun nativeWorld6AddStaticBox(
            handle: Long,
            record: FloatArray,
        ): Int

        @JvmStatic
        public external fun nativeWorld6AddBodiesBatch(
            handle: Long,
            data: FloatArray,
        ): IntArray?

        @JvmStatic
        public external fun nativeWorld6ApplyImpulsesBatch(
            handle: Long,
            data: FloatArray,
        ): Int

        @JvmStatic
        public external fun nativeWorld6StepN(
            handle: Long,
            count: Int,
        ): Int

        @JvmStatic
        public external fun nativeWorld6BodyStates(
            handle: Long,
            out: FloatArray,
        ): Int

        @JvmStatic
        public external fun nativeWorld6StateHash(handle: Long): Long

        @JvmStatic
        public external fun nativeWorld6SetSleeping(
            handle: Long,
            enabled: Int,
            linearSpeedThreshold: Float,
            angularSpeedThreshold: Float,
            timeToSleep: Float,
            wakeImpactSpeed: Float,
        ): Int

        @JvmStatic
        public external fun nativeWorld6WakeBody(
            handle: Long,
            bodyId: Int,
        ): Int

        @JvmStatic
        public external fun nativeWorld6RemoveBody(
            handle: Long,
            bodyId: Int,
        ): Int

        @JvmStatic
        public external fun nativeWorld6LastStepStats(handle: Long): IntArray?

        @JvmStatic
        public external fun nativeEcsDestroy(handle: Long)

        @JvmStatic
        public external fun nativeEcsRegisterComponent(
            handle: Long,
            name: String,
            size: Int,
        ): Int

        @JvmStatic
        public external fun nativeEcsCreateEntity(handle: Long): Int

        @JvmStatic
        public external fun nativeEcsSetComponent(
            handle: Long,
            entity: Int,
            component: Int,
            data: ByteArray,
        ): Int

        @JvmStatic
        public external fun nativeEcsGetComponent(
            handle: Long,
            entity: Int,
            component: Int,
        ): ByteArray?

        @JvmStatic
        public external fun nativeEcsDestroyEntity(
            handle: Long,
            entity: Int,
        ): Int

        @JvmStatic
        public external fun nativeEcsEntityCount(handle: Long): Int

        @JvmStatic
        public external fun nativeEcsAdvanceTick(handle: Long): Int
    }
}

/** Result of loading the native core: typed, no exceptions. */
public sealed class NativeLoadResult {
    public data class Ok(
        val core: NativeCore,
    ) : NativeLoadResult()

    public data class Failed(
        val reason: String,
    ) : NativeLoadResult()
}

/** Typed result of a native call (ADR-0029: results, not exceptions). */
public sealed class NativeResult<out T> {
    public data class Ok<T>(
        val value: T,
    ) : NativeResult<T>()

    public data class Failed(
        val reason: String,
    ) : NativeResult<Nothing>()
}

/** Native RBJ biquad handle. Close deterministically. */
public class NativeBiquad internal constructor(
    private var handle: Long,
) : AutoCloseable {
    /** Processes [buffer] in place; false after close or on error. */
    public fun processBlock(buffer: FloatArray): Boolean = handle != 0L && NativeCore.nativeBiquadProcess(handle, buffer) == 0

    override fun close() {
        if (handle != 0L) {
            NativeCore.nativeBiquadDestroy(handle)
            handle = 0L
        }
    }
}

/**
 * Native fixed-step physics world handle: same step semantics and
 * state hash as `dev.ma3d.physics.PhysicsWorld`.
 */
public class NativePhysicsWorld internal constructor(
    private var handle: Long,
) : AutoCloseable {
    /** Adds a sphere body; returns its id, or -1 on error. */
    public fun addSphere(
        x: Float,
        y: Float,
        z: Float,
        radius: Float,
        mass: Float = 1f,
        restitution: Float = 0f,
        friction: Float = 0.5f,
    ): Int =
        if (handle == 0L) {
            -1
        } else {
            NativeCore.nativePhysicsAddSphere(handle, x, y, z, radius, mass, restitution, friction)
        }

    /** Adds a static plane; returns its static index, or -1. */
    public fun addStaticPlane(
        normalX: Float,
        normalY: Float,
        normalZ: Float,
        distance: Float,
        restitution: Float = 1f,
        friction: Float = 1f,
    ): Int =
        if (handle == 0L) {
            -1
        } else {
            NativeCore.nativePhysicsAddStaticPlane(
                handle,
                normalX,
                normalY,
                normalZ,
                distance,
                restitution,
                friction,
            )
        }

    /** Advances one fixed step; false after close or on error. */
    public fun step(): Boolean = handle != 0L && NativeCore.nativePhysicsStep(handle) == 0

    /**
     * Batch spawn: [data] holds [SPAWN_STRIDE] floats per sphere
     * (`x, y, z, vx, vy, vz, radius, mass, restitution, friction`).
     * One JNI crossing for the whole batch, all-or-nothing.
     * Returns the new body ids in spawn order.
     */
    public fun addSpheresBatch(data: FloatArray): NativeResult<IntArray> {
        if (handle == 0L) {
            return NativeResult.Failed("physics world is closed")
        }
        if (data.size % SPAWN_STRIDE != 0) {
            return NativeResult.Failed(
                "spawn data must hold $SPAWN_STRIDE floats per sphere, got ${data.size}",
            )
        }
        val ids = NativeCore.nativePhysicsAddSpheresBatch(handle, data)
        return if (ids != null) {
            NativeResult.Ok(ids)
        } else {
            NativeResult.Failed(NativeCore.nativeLastError())
        }
    }

    /** Advances [count] fixed steps in one crossing. */
    public fun step(count: Int): Boolean = handle != 0L && count >= 0 && NativeCore.nativePhysicsStepN(handle, count) == 0

    /**
     * Reads every body state into [out] as [BODY_STATE_STRIDE]-float
     * records (`x, y, z, vx, vy, vz, radius, flags`; flags bit0
     * grounded, bit1 sleeping, bit2 removed) in id order. Returns
     * the body count written, or -1 when [out] is too small.
     * One crossing per frame feeds the renderer.
     */
    public fun bodyStates(out: FloatArray): Int = if (handle == 0L) -1 else NativeCore.nativePhysicsBodyStates(handle, out)

    /**
     * Opt-in sleeping: calm, supported contact islands fall asleep
     * and skip integration until a hard impact, force or neighbour
     * removal wakes them. Off by default (hash parity with the
     * Kotlin world); disabling wakes every body.
     */
    public fun setSleeping(
        enabled: Boolean,
        linearSpeedThreshold: Float = 0.08f,
        timeToSleep: Float = 0.5f,
        wakeImpactSpeed: Float = 1f,
    ): Boolean =
        handle != 0L &&
            NativeCore.nativePhysicsSetSleeping(
                handle,
                if (enabled) 1 else 0,
                linearSpeedThreshold,
                timeToSleep,
                wakeImpactSpeed,
            ) == 0

    /** Wakes a body and its contact island; true when it exists. */
    public fun wakeBody(bodyId: Int): Boolean = handle != 0L && NativeCore.nativePhysicsWakeBody(handle, bodyId) == 1

    /** Diagnostics from the most recent step, or null after close. */
    public fun lastStepStats(): NativeStepStats? {
        if (handle == 0L) {
            return null
        }
        val raw = NativeCore.nativePhysicsLastStepStats(handle) ?: return null
        if (raw.size < 6) {
            return null
        }
        return NativeStepStats(
            candidatePairs = raw[0],
            resolvedPairs = raw[1],
            awakeBodies = raw[2],
            sleepingBodies = raw[3],
            islands = raw[4],
            usedSpatialHash = raw[5] != 0,
        )
    }

    public companion object {
        /** Floats per spawn record in [addSpheresBatch]. */
        public const val SPAWN_STRIDE: Int = 10

        /** Floats per body record in [bodyStates]. */
        public const val BODY_STATE_STRIDE: Int = 8
    }

    /** Deterministic state hash, bit-equal to the Kotlin world. */
    public fun stateHash(): Long = if (handle == 0L) 0L else NativeCore.nativePhysicsStateHash(handle)

    override fun close() {
        if (handle != 0L) {
            NativeCore.nativePhysicsDestroy(handle)
            handle = 0L
        }
    }
}

/**
 * Native archetype ECS world handle: same observable semantics as
 * `dev.ma3d.ecs.ArchetypeWorld` (swap-remove order, change ticks,
 * burned index on failed create). Register component types in
 * qualified-name order so archetype layout matches Kotlin.
 * Component values cross as fixed-size byte rows.
 */
public class NativeEcsWorld internal constructor(
    private var handle: Long,
) : AutoCloseable {
    /** Registers a component type; returns its id, or -1 on error. */
    public fun registerComponent(
        name: String,
        sizeBytes: Int,
    ): Int = if (handle == 0L) -1 else NativeCore.nativeEcsRegisterComponent(handle, name, sizeBytes)

    /** Creates an empty entity; returns its index, or -1 on error. */
    public fun createEntity(): Int = if (handle == 0L) -1 else NativeCore.nativeEcsCreateEntity(handle)

    /** Adds/replaces one component's bytes; false on error. */
    public fun setComponent(
        entity: Int,
        component: Int,
        data: ByteArray,
    ): Boolean = handle != 0L && NativeCore.nativeEcsSetComponent(handle, entity, component, data) == 0

    /** Component bytes, or null when absent/dead. */
    public fun getComponent(
        entity: Int,
        component: Int,
    ): ByteArray? = if (handle == 0L) null else NativeCore.nativeEcsGetComponent(handle, entity, component)

    /** Destroys an entity; true when it was alive. */
    public fun destroyEntity(entity: Int): Boolean = handle != 0L && NativeCore.nativeEcsDestroyEntity(handle, entity) == 1

    public fun entityCount(): Int = if (handle == 0L) -1 else NativeCore.nativeEcsEntityCount(handle)

    public fun advanceTick(): Boolean = handle != 0L && NativeCore.nativeEcsAdvanceTick(handle) == 0

    override fun close() {
        if (handle != 0L) {
            NativeCore.nativeEcsDestroy(handle)
            handle = 0L
        }
    }
}

/** Per-step physics diagnostics from the native world. */
public data class NativeStepStats(
    /** Candidate pairs the broadphase generated this step. */
    val candidatePairs: Int,
    /** Penetrating pairs resolved, summed over solver iterations. */
    val resolvedPairs: Int,
    val awakeBodies: Int,
    val sleepingBodies: Int,
    /** Contact islands found by the sleep update (0 when disabled). */
    val islands: Int,
    /** True when the spatial hash generated the pairs. */
    val usedSpatialHash: Boolean,
)

/**
 * Native 6DOF rigid-body world handle (wave 9). Dynamic oriented
 * boxes and spheres with rotation/torque collide with each other
 * and with static planes/boxes. Every hot operation is a batch:
 * spawn, step, read states and apply impulses each cross JNI
 * once, never per body.
 */
public class NativeWorld6 internal constructor(
    private var handle: Long,
) : AutoCloseable {
    /** Adds a static plane; returns its static index, or -1. */
    public fun addStaticPlane(
        normalX: Float,
        normalY: Float,
        normalZ: Float,
        distance: Float,
        restitution: Float = 0f,
        friction: Float = 0.8f,
    ): Int =
        if (handle == 0L) {
            -1
        } else {
            NativeCore.nativeWorld6AddStaticPlane(
                handle,
                normalX,
                normalY,
                normalZ,
                distance,
                restitution,
                friction,
            )
        }

    /**
     * Adds a static oriented box from a 12-float record
     * (`x, y, z, qx, qy, qz, qw, hx, hy, hz, restitution,
     * friction`); returns its static index, or -1.
     */
    public fun addStaticBox(record: FloatArray): Int =
        if (handle == 0L || record.size != 12) {
            -1
        } else {
            NativeCore.nativeWorld6AddStaticBox(handle, record)
        }

    /**
     * Batch spawn: [data] holds [SPAWN_STRIDE] floats per body
     * (`x, y, z, qx, qy, qz, qw, hx, hy, hz, vx, vy, vz, wx, wy,
     * wz, mass, restitution, friction, shapeKind`; kind 0 = box,
     * 1 = sphere with radius in `hx`). All-or-nothing; returns
     * the new body ids in spawn order.
     */
    public fun addBodiesBatch(data: FloatArray): NativeResult<IntArray> {
        if (handle == 0L) {
            return NativeResult.Failed("world6 is closed")
        }
        if (data.size % SPAWN_STRIDE != 0) {
            return NativeResult.Failed(
                "spawn data must hold $SPAWN_STRIDE floats per body, got ${data.size}",
            )
        }
        val ids = NativeCore.nativeWorld6AddBodiesBatch(handle, data)
        return if (ids != null) {
            NativeResult.Ok(ids)
        } else {
            NativeResult.Failed(NativeCore.nativeLastError())
        }
    }

    /**
     * Applies impulses at world points from [IMPULSE_STRIDE]-float
     * records (`bodyId, px, py, pz, ix, iy, iz`); off-centre hits
     * spin the body. Unknown ids are skipped.
     */
    public fun applyImpulsesBatch(data: FloatArray): Boolean =
        handle != 0L &&
            data.size % IMPULSE_STRIDE == 0 &&
            NativeCore.nativeWorld6ApplyImpulsesBatch(handle, data) == 0

    /** Advances [count] fixed steps in one crossing. */
    public fun step(count: Int = 1): Boolean = handle != 0L && count >= 0 && NativeCore.nativeWorld6StepN(handle, count) == 0

    /**
     * Reads every body state into [out] as [BODY_STATE_STRIDE]-float
     * records (`x, y, z, qx, qy, qz, qw, vx, vy, vz, wx, wy, wz,
     * flags, shapeKind, size`; flags bit0 grounded, bit1 sleeping,
     * bit2 removed) in id order. Returns the body count written,
     * or -1 when [out] is too small.
     */
    public fun bodyStates(out: FloatArray): Int = if (handle == 0L) -1 else NativeCore.nativeWorld6BodyStates(handle, out)

    /** Opt-in sleeping with linear + angular thresholds. */
    public fun setSleeping(
        enabled: Boolean,
        linearSpeedThreshold: Float = 0.08f,
        angularSpeedThreshold: Float = 0.15f,
        timeToSleep: Float = 0.5f,
        wakeImpactSpeed: Float = 1f,
    ): Boolean =
        handle != 0L &&
            NativeCore.nativeWorld6SetSleeping(
                handle,
                if (enabled) 1 else 0,
                linearSpeedThreshold,
                angularSpeedThreshold,
                timeToSleep,
                wakeImpactSpeed,
            ) == 0

    /** Wakes a body and its contact island. */
    public fun wakeBody(bodyId: Int): Boolean = handle != 0L && NativeCore.nativeWorld6WakeBody(handle, bodyId) == 1

    /** Removes a body (tombstone); true when it was alive. */
    public fun removeBody(bodyId: Int): Boolean = handle != 0L && NativeCore.nativeWorld6RemoveBody(handle, bodyId) == 1

    /** Diagnostics from the most recent step, or null after close. */
    public fun lastStepStats(): NativeWorld6Stats? {
        if (handle == 0L) {
            return null
        }
        val raw = NativeCore.nativeWorld6LastStepStats(handle) ?: return null
        if (raw.size < 6) {
            return null
        }
        return NativeWorld6Stats(
            candidatePairs = raw[0],
            manifolds = raw[1],
            contactPoints = raw[2],
            awakeBodies = raw[3],
            sleepingBodies = raw[4],
            islands = raw[5],
        )
    }

    /** Deterministic state hash for replay checks. */
    public fun stateHash(): Long = if (handle == 0L) 0L else NativeCore.nativeWorld6StateHash(handle)

    override fun close() {
        if (handle != 0L) {
            NativeCore.nativeWorld6Destroy(handle)
            handle = 0L
        }
    }

    public companion object {
        /** Floats per spawn record in [addBodiesBatch]. */
        public const val SPAWN_STRIDE: Int = 20

        /** Floats per body record in [bodyStates]. */
        public const val BODY_STATE_STRIDE: Int = 16

        /** Floats per impulse record in [applyImpulsesBatch]. */
        public const val IMPULSE_STRIDE: Int = 7
    }
}

/** Per-step 6DOF world diagnostics from the native solver. */
public data class NativeWorld6Stats(
    /** Candidate pairs the cascade broadphase generated. */
    val candidatePairs: Int,
    /** Non-empty contact manifolds built. */
    val manifolds: Int,
    /** Contact points solved. */
    val contactPoints: Int,
    val awakeBodies: Int,
    val sleepingBodies: Int,
    /** Contact islands (union-find over dynamic contacts). */
    val islands: Int,
)
