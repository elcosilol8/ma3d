package dev.ma3d.assets

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class StreamingAssetsTest {
    @Test
    fun `priority order and byte budget`() {
        val source =
            MemoryAssetSource(
                mapOf(
                    "low" to ByteArray(100),
                    "crit" to ByteArray(100),
                    "mid" to ByteArray(100),
                ),
            )
        val streamer = AssetStreamer(source)
        streamer.request("low", LoadPriority.LOW)
        streamer.request("crit", LoadPriority.CRITICAL)
        streamer.request("mid", LoadPriority.NORMAL)
        val finished = streamer.pump(byteBudget = 150)
        assertEquals(2, finished)
        assertEquals(AssetLoadState.READY, streamer.stateOf("crit"))
        assertEquals(AssetLoadState.READY, streamer.stateOf("mid"))
        assertEquals(AssetLoadState.QUEUED, streamer.stateOf("low"))
        streamer.pump()
        assertEquals(AssetLoadState.READY, streamer.stateOf("low"))
    }

    @Test
    fun `refcount grace unload and re-request`() {
        val source = MemoryAssetSource(mapOf("a" to ByteArray(10) { 7 }))
        val streamer = AssetStreamer(source, unloadGracePumps = 2)
        val handle = streamer.request("a")
        streamer.pump()
        assertTrue(handle.isReady)
        assertEquals(7, handle.bytes()!![0].toInt())
        handle.release()
        handle.release()
        assertEquals(0, streamer.refCountOf("a"))
        repeat(2) { streamer.pump() }
        assertEquals(AssetLoadState.READY, streamer.stateOf("a"))
        streamer.pump()
        assertEquals(AssetLoadState.UNLOADED, streamer.stateOf("a"))
        val again = streamer.request("a")
        streamer.pump()
        assertTrue(again.isReady)
    }

    @Test
    fun `missing asset fails and can retry after source fix`() {
        val source = MemoryAssetSource()
        val streamer = AssetStreamer(source)
        val handle = streamer.request("ghost")
        streamer.pump()
        assertEquals(AssetLoadState.FAILED, handle.state)
        assertTrue(streamer.errorOf("ghost")!!.contains("ghost"))
        handle.release()
        source.put("ghost", byteArrayOf(1))
        val retry = streamer.request("ghost")
        streamer.pump()
        assertTrue(retry.isReady)
    }

    @Test
    fun `resident budget evicts unreferenced first`() {
        val source =
            MemoryAssetSource(
                mapOf("keep" to ByteArray(60), "drop" to ByteArray(60)),
            )
        val streamer = AssetStreamer(source, maxResidentBytes = 100)
        val keep = streamer.request("keep")
        val drop = streamer.request("drop")
        streamer.pump()
        drop.release()
        streamer.pump()
        assertEquals(AssetLoadState.READY, streamer.stateOf("keep"))
        assertEquals(AssetLoadState.UNLOADED, streamer.stateOf("drop"))
        assertTrue(keep.isReady)
    }

    @Test
    fun `manifest diff and text round trip`() {
        val old = AssetManifests.build(mapOf("a" to byteArrayOf(1), "b" to byteArrayOf(2)))
        val new = AssetManifests.build(mapOf("b" to byteArrayOf(3), "c" to byteArrayOf(4)))
        val delta = AssetManifests.diff(old, new)
        assertEquals(listOf("c"), delta.added)
        assertEquals(listOf("a"), delta.removed)
        assertEquals(listOf("b"), delta.changed)
        val parsed = AssetManifests.parseText(AssetManifests.toText(new))
        assertEquals(new, parsed)
    }

    @Test
    fun `delta patch round trips and compresses shared content`() {
        val random = Random(5)
        val old = ByteArray(4096) { random.nextInt(256).toByte() }
        val new = old.copyOf()
        for (i in 1000 until 1100) new[i] = 42
        val patch = DeltaPatch.create(old, new)
        assertTrue(patch.size < new.size / 2, "patch=${patch.size}")
        assertTrue(DeltaPatch.apply(old, patch).contentEquals(new))

        val grown = old + ByteArray(500) { 9 }
        assertTrue(DeltaPatch.apply(old, DeltaPatch.create(old, grown)).contentEquals(grown))
        val shrunk = old.copyOf(1000)
        assertTrue(DeltaPatch.apply(old, DeltaPatch.create(old, shrunk)).contentEquals(shrunk))
        val empty = ByteArray(0)
        assertTrue(DeltaPatch.apply(empty, DeltaPatch.create(empty, new)).contentEquals(new))
        assertTrue(DeltaPatch.apply(old, DeltaPatch.create(old, empty)).isEmpty())
    }

    @Test
    fun `delta patch rejects wrong source and fuzzed patches`() {
        val old = ByteArray(512) { it.toByte() }
        val new = ByteArray(512) { (it + 1).toByte() }
        val patch = DeltaPatch.create(old, new)
        assertFailsWith<BinaryFormatException> {
            DeltaPatch.apply(ByteArray(512) { 0 }, patch)
        }
        val random = Random(77)
        repeat(300) {
            val mutated = patch.copyOf()
            repeat(random.nextInt(1, 5)) {
                mutated[random.nextInt(mutated.size)] = random.nextInt(256).toByte()
            }
            try {
                DeltaPatch.apply(old, mutated)
            } catch (e: BinaryFormatException) {
                // Expected typed failure.
            } catch (e: IndexOutOfBoundsException) {
                throw AssertionError("untyped failure from fuzzed patch", e)
            }
        }
        repeat(200) {
            val garbage = ByteArray(random.nextInt(0, 128)) { random.nextInt(256).toByte() }
            try {
                DeltaPatch.apply(old, garbage)
            } catch (e: BinaryFormatException) {
                // Expected typed failure.
            } catch (e: IndexOutOfBoundsException) {
                throw AssertionError("untyped failure from garbage patch", e)
            }
        }
    }

    @Test
    fun `version negotiation verdicts`() {
        val supported =
            mapOf(
                "texture" to VersionRange(1, 2),
                "tilemap" to VersionRange(1, 1),
            )
        assertEquals(
            VersionNegotiation.Verdict.CURRENT,
            VersionNegotiation.verdict("texture", 2, supported),
        )
        assertEquals(
            VersionNegotiation.Verdict.MIGRATABLE,
            VersionNegotiation.verdict("texture", 1, supported),
        )
        assertEquals(
            VersionNegotiation.Verdict.TOO_NEW,
            VersionNegotiation.verdict("texture", 3, supported),
        )
        assertEquals(
            VersionNegotiation.Verdict.UNKNOWN_KIND,
            VersionNegotiation.verdict("mesh", 1, supported),
        )
        val bundle =
            VersionNegotiation.checkBundle(
                mapOf("texture" to 1, "tilemap" to 1),
                supported,
            )
        assertTrue(VersionNegotiation.isLoadable(bundle))
    }
}
