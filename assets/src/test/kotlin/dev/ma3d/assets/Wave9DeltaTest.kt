package dev.ma3d.assets

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Wave 9 byte/package deltas. */
public class Wave9DeltaTest {
    @Test
    public fun byteDeltaRoundTrips() {
        val random = Random(1234)
        val base = ByteArray(100_000) { (it / 64 % 251).toByte() }
        val target = base.copyOf()
        for (index in 10_000 until 10_500) target[index] = random.nextInt(256).toByte()
        for (index in 60_000 until 60_100) target[index] = 0
        val delta = ByteDelta.encode(base, target)
        assertContentEquals(target, ByteDelta.apply(base, delta))
        val stats = ByteDelta.stats(base, target, delta)
        assertTrue(stats.deltaSize < target.size / 4, "delta ${stats.deltaSize}")
        assertTrue(stats.copiedBytes > 90_000, "copied ${stats.copiedBytes}")
        assertTrue(stats.savingsFraction > 0.75)
    }

    @Test
    public fun byteDeltaEdgeCases() {
        assertContentEquals(ByteArray(0), ByteDelta.apply(ByteArray(0), ByteDelta.encode(ByteArray(0), ByteArray(0))))
        val small = "hello".encodeToByteArray()
        assertContentEquals(small, ByteDelta.apply(ByteArray(0), ByteDelta.encode(ByteArray(0), small)))
        val grown = ByteArray(5000) { (it % 13).toByte() }
        assertContentEquals(grown, ByteDelta.apply(small, ByteDelta.encode(small, grown)))
        val identical = ByteArray(4096) { (it % 7).toByte() }
        val delta = ByteDelta.encode(identical, identical)
        assertContentEquals(identical, ByteDelta.apply(identical, delta))
        assertTrue(delta.size < 200, "identical delta ${delta.size}")
    }

    @Test
    public fun byteDeltaRejectsWrongBase() {
        val base = ByteArray(1000) { it.toByte() }
        val target = ByteArray(1000) { (it + 1).toByte() }
        val delta = ByteDelta.encode(base, target)
        val wrongBase = ByteArray(1000) { (it + 2).toByte() }
        val failure = assertFailsWith<BinaryFormatException> { ByteDelta.apply(wrongBase, delta) }
        assertTrue(failure.message!!.contains("base mismatch"), failure.message)
    }

    private fun packageOf(entries: Map<String, ByteArray>): ByteArray {
        val builder = PackageBuilder()
        for ((path, data) in entries) builder.add(path, "data", data)
        return builder.build()
    }

    @Test
    public fun packageDeltaRoundTrips() {
        val random = Random(5)
        val texture = ByteArray(50_000) { (it / 128 % 253).toByte() }
        val textureV2 = texture.copyOf()
        for (index in 20_000 until 20_300) textureV2[index] = random.nextInt(256).toByte()
        val base =
            packageOf(
                mapOf(
                    "textures/hero.ktx2" to texture,
                    "meshes/hero.mesh" to ByteArray(8000) { (it % 17).toByte() },
                    "audio/theme.ogg" to ByteArray(9000) { (it % 19).toByte() },
                    "levels/old.level" to "old".encodeToByteArray(),
                ),
            )
        val target =
            packageOf(
                mapOf(
                    "textures/hero.ktx2" to textureV2,
                    "meshes/hero.mesh" to ByteArray(8000) { (it % 17).toByte() },
                    "audio/theme.ogg" to ByteArray(9000) { (it % 19).toByte() },
                    "levels/new.level" to "new level data".encodeToByteArray(),
                ),
            )
        val delta = PackagePatchDelta.encode(base, target)
        assertTrue(PackagePatchDelta.isDelta(delta))
        val applied = PackagePatchDelta.apply(base, delta)
        val appliedPackage = AssetPackage.read(applied)
        val targetPackage = AssetPackage.read(target)
        assertEquals(targetPackage.paths().sorted(), appliedPackage.paths().sorted())
        for (path in targetPackage.paths()) {
            assertContentEquals(targetPackage.extract(path), appliedPackage.extract(path), path)
        }
        assertTrue(appliedPackage.verify().isEmpty())
        val stats = PackagePatchDelta.stats(base, target, delta)
        assertEquals(1, stats.addedEntries)
        assertEquals(1, stats.removedEntries)
        assertEquals(2, stats.keptEntries)
        assertEquals(1, stats.replacedEntries)
        assertTrue(stats.deltaBytes < stats.targetPackageBytes / 2, stats.describe())
    }

    @Test
    public fun packageDeltaRejectsWrongBase() {
        val base = packageOf(mapOf("a.bin" to ByteArray(100) { 1 }))
        val target = packageOf(mapOf("a.bin" to ByteArray(100) { 2 }))
        val other = packageOf(mapOf("a.bin" to ByteArray(100) { 3 }))
        val delta = PackagePatchDelta.encode(base, target)
        assertFailsWith<BinaryFormatException> { PackagePatchDelta.apply(other, delta) }
        assertTrue(!PackagePatchDelta.isDelta(base))
    }
}
