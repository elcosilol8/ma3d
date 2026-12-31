package dev.ma3d.content

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class ContentTest {
    @Test
    public fun objImporterTriangulatesQuadsAndNegativeIndices() {
        val mesh =
            ObjImporter.parse(
                """
                # quad
                v 0 0 0
                v 1 0 0
                v 1 1 0
                v 0 1 0
                f 1 2 3 4
                f -4 -2 -1
                """.trimIndent(),
            )
        assertEquals(4, mesh.positions.size)
        assertEquals(3, mesh.triangleCount)
        val (min, max) = mesh.bounds()
        assertEquals(0f, min.x)
        assertEquals(1f, max.y)
    }

    @Test
    public fun objImporterRejectsGarbage() {
        assertFailsWith<ImportException> { ObjImporter.parse("v a b c") }
        assertFailsWith<ImportException> { ObjImporter.parse("# nothing") }
    }

    @Test
    public fun gltfSummaryCountsArrays() {
        val json =
            """
            {"asset":{"version":"2.0"},"meshes":[{"name":"a"},{"name":"b"}],
             "nodes":[{"mesh":0}],"materials":[{"name":"m"}],"animations":[]}
            """.trimIndent()
        val summary = GltfReader.summarize(json)
        assertEquals("2.0", summary.assetVersion)
        assertEquals(2, summary.meshCount)
        assertEquals(1, summary.nodeCount)
        assertEquals(1, summary.materialCount)
        assertEquals(0, summary.animationCount)
    }

    @Test
    public fun textureMipChainHalvesToOnePixel() {
        val texture = TextureData(8, 4, ByteArray(8 * 4 * 4) { 200.toByte() })
        val chain = texture.mipChain()
        assertEquals(listOf(8, 4, 2, 1), chain.map { it.width })
        assertTrue(chain.last().rgba.all { it == 200.toByte() })
    }
}
