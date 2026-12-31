package dev.ma3d.assets

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AssetsTest {
    @Test fun `asset id is stable across path spellings`() {
        val a = AssetId.of("mesh", "models/hero.glb")
        val b = AssetId.of("mesh", "./models//hero.glb")
        val c = AssetId.of("mesh", "models\\hero.glb")
        assertEquals(a, b)
        assertEquals(a, c)
        assertEquals("mesh", a.kind)
        assertTrue(a != AssetId.of("mesh", "models/villain.glb"))
        assertTrue(a != AssetId.of("texture", "models/hero.glb"))
    }

    @Test fun `asset path rejects escapes and bad kinds`() {
        assertFailsWith<IllegalArgumentException> { AssetId.of("mesh", "../secret.glb") }
        assertFailsWith<IllegalArgumentException> { AssetId.of("Mesh", "a.glb") }
        assertFailsWith<IllegalArgumentException> { AssetId.of("mesh", "") }
    }

    @Test fun `content hash changes with bytes but id does not`() {
        val importer = TextAssetImporter()
        val first = importer.import(SourceAsset("scripts/main.rot", "fn main() {}".encodeToByteArray()))
        val second = importer.import(SourceAsset("scripts/main.rot", "fn main() { }".encodeToByteArray()))
        assertTrue(first is ImportResult.Success)
        assertTrue(second is ImportResult.Success)
        first as ImportResult.Success
        second as ImportResult.Success
        assertEquals(first.asset.id, second.asset.id)
        assertTrue(first.asset.contentHash != second.asset.contentHash)
        assertEquals("fn main() {}", first.asset.payload)
    }

    @Test fun `importer failures are data`() {
        val importer = TextAssetImporter()
        val badExt = importer.import(SourceAsset("model.glb", byteArrayOf(1, 2, 3)))
        assertTrue(badExt is ImportResult.Failure)
        val badUtf8 = importer.import(SourceAsset("a.txt", byteArrayOf(0xC3.toByte(), 0x28)))
        assertTrue(badUtf8 is ImportResult.Failure)
    }

    @Test fun `catalog reports content changes`() {
        val importer = TextAssetImporter()
        val catalog = AssetCatalog()
        val v1 =
            (
                importer.import(SourceAsset("a.txt", "one".encodeToByteArray()))
                    as ImportResult.Success
            ).asset
        val v1Again =
            (
                importer.import(SourceAsset("a.txt", "one".encodeToByteArray()))
                    as ImportResult.Success
            ).asset
        val v2 =
            (
                importer.import(SourceAsset("a.txt", "two".encodeToByteArray()))
                    as ImportResult.Success
            ).asset
        assertTrue(catalog.put(v1))
        assertFalse(catalog.put(v1Again))
        assertTrue(catalog.put(v2))
        assertEquals(1, catalog.size)
        assertEquals(listOf(v1.id), catalog.ids())
        assertTrue(catalog.remove(v1.id))
        assertEquals(0, catalog.size)
    }
}
