package dev.ma3d.nativecore

import java.io.File
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Loader contract tests. The full JNI round-trip runs where the
 * native library was built (CI native jobs / local cargo build) via
 * the `ma3d.native.lib` system property; without it, loading must
 * fail as a typed result, never throw (fallback to Kotlin core).
 */
public class NativeCoreLoadTest {
    @Test
    public fun missingLibraryIsTypedFailure() {
        val result = NativeCore.load("/nonexistent/libma3d_native.so")
        val failed = assertIs<NativeLoadResult.Failed>(result)
        assertTrue(failed.reason.contains("not found"), failed.reason)
    }

    @Test
    public fun builtLibraryLoadsAndAnswers() {
        val path = System.getProperty("ma3d.native.lib") ?: return
        assertTrue(File(path).isFile, path)
        val ok = assertIs<NativeLoadResult.Ok>(NativeCore.load(path))
        assertTrue(ok.core.abiVersion > 0)
    }

    @Test
    public fun batchPhysicsAndLz4RoundTrip() {
        val path = System.getProperty("ma3d.native.lib") ?: return
        val core = assertIs<NativeLoadResult.Ok>(NativeCore.load(path)).core
        // LZ4 round-trip through JNI.
        val payload = "Ma3d native batch ".repeat(200).encodeToByteArray()
        val packed = assertIs<NativeResult.Ok<ByteArray>>(core.lz4Compress(payload)).value
        assertTrue(packed.size < payload.size, "lz4 did not shrink: ${packed.size}")
        val restored = assertIs<NativeResult.Ok<ByteArray>>(core.lz4Decompress(packed)).value
        assertTrue(restored.contentEquals(payload))
        // Batch spawn + step + flat state readback in 3 crossings.
        val world = assertIs<NativeResult.Ok<NativePhysicsWorld>>(core.createPhysicsWorld()).value
        world.use {
            assertTrue(it.addStaticPlane(0f, 1f, 0f, 0f) >= 0)
            val count = 200
            val data = FloatArray(count * NativePhysicsWorld.SPAWN_STRIDE)
            for (i in 0 until count) {
                val base = i * NativePhysicsWorld.SPAWN_STRIDE
                data[base] = (i % 20) * 1.05f
                data[base + 1] = 1f + (i / 20) * 1.05f
                data[base + 6] = 0.5f
                data[base + 7] = 1f
                data[base + 9] = 0.5f
            }
            val ids = assertIs<NativeResult.Ok<IntArray>>(it.addSpheresBatch(data)).value
            assertTrue(ids.size == count && ids[0] == 0 && ids[count - 1] == count - 1)
            assertTrue(it.setSleeping(enabled = true))
            assertTrue(it.step(180))
            val states = FloatArray(count * NativePhysicsWorld.BODY_STATE_STRIDE)
            assertTrue(it.bodyStates(states) == count)
            assertTrue(states[1] >= 0.4f, "body 0 sank: y=${states[1]}")
            val stats = it.lastStepStats()
            assertTrue(stats != null && stats.sleepingBodies > 0, "stats: $stats")
            assertTrue(it.wakeBody(0))
        }
    }
}
