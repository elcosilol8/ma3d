package dev.ma3d.content

import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

public class ImportersCookTest {
    private val fbxText: String =
        """
        ; FBX 7.4.0 project file
        FBXHeaderExtension:  {
            FBXVersion: 7400
            Creator: "Ma3d Test"
        }
        Objects:  {
            Geometry: 123, "Geometry::Cube", "Mesh" {
                Vertices: *12 {
                    a: 0,0,0, 1,0,0, 1,1,0, 0,1,0
                }
                PolygonVertexIndex: *6 {
                    a: 0,1,-3, 0,2,-4
                }
            }
            Model: 456, "Model::Cube", "Mesh" {
                Properties70:  {
                    P: "Lcl Translation", "Lcl Translation", "", "A",1,2,3
                    P: "Lcl Scaling", "Lcl Scaling", "", "A",2,2,2
                }
            }
            Material: 789, "Material::Steel", "" {
            }
            Texture: 101, "Texture::Albedo", "" {
                FileName: "textures/steel.png"
            }
        }
        """.trimIndent()

    @Test
    public fun fbxAsciiImport() {
        val doc = FbxAsciiImporter.parse(fbxText)
        assertEquals(7400, doc.version)
        assertEquals("Ma3d Test", doc.creator)
        assertEquals(1, doc.meshes.size)
        assertEquals(4, doc.meshes[0].positions.size)
        assertEquals(2, doc.meshes[0].triangleCount)
        assertEquals(listOf(0, 1, 2, 0, 2, 3), doc.meshes[0].indices)
        assertEquals(1, doc.models.size)
        assertEquals("Cube", doc.models[0].name)
        assertEquals(1f, doc.models[0].translation.x)
        assertEquals(2f, doc.models[0].scaling.x)
        assertEquals(listOf("Steel"), doc.materialNames)
        assertEquals(listOf("textures/steel.png"), doc.textureFileNames)
        assertFailsWith<IllegalArgumentException> { FbxAsciiImporter.parse("") }
    }

    private val usdText: String =
        """
        #usda 1.0
        (
            defaultPrim = "World"
            upAxis = "Z"
            metersPerUnit = 0.01
        )

        def Xform "World"
        {
            def Mesh "Cube"
            {
                point3f[] points = [(0, 0, 0), (1, 0, 0), (1, 1, 0), (0, 1, 0)]
                int[] faceVertexCounts = [4]
                int[] faceVertexIndices = [0, 1, 2, 3]
                uniform token subdivisionScheme = "none"
            }

            def Sphere "Ball"
            {
                double radius = 2.5
                double3 xformOp:translate = (1, 2, 3)
            }
        }
        """.trimIndent()

    @Test
    public fun usdAsciiImport() {
        val stage = UsdAsciiImporter.parse(usdText)
        assertEquals("World", stage.defaultPrim)
        assertEquals("Z", stage.upAxis)
        assertEquals(0.01, stage.metersPerUnit, 1e-9)
        val cube = stage.primAt("/World/Cube")
        assertNotNull(cube)
        assertEquals("Mesh", cube.typeName)
        val mesh = stage.meshAt("/World/Cube")
        assertEquals(4, mesh.positions.size)
        assertEquals(2, mesh.triangleCount)
        val ball = stage.primAt("/World/Ball")
        assertNotNull(ball)
        assertEquals(3f, ball.double3Attribute("xformOp:translate")?.z)
        assertEquals(1, stage.primsOfType("Sphere").size)
    }

    @Test
    public fun svgImportPathsShapesAndTransforms() {
        val svg =
            """
            <svg xmlns="http://www.w3.org/2000/svg" width="100" height="80" viewBox="0 0 100 80">
              <g transform="translate(10,5)" fill="#ff0000">
                <rect id="box" x="0" y="0" width="20" height="10"/>
                <circle id="dot" cx="50" cy="40" r="5"/>
              </g>
              <path id="curve" d="M 0 0 C 10 0, 10 10, 20 10 L 30 10 Z" fill="none" stroke="#000"/>
              <path id="arc" d="M 0 20 A 10 10 0 0 1 20 20"/>
              <polygon id="tri" points="0,0 10,0 5,10"/>
            </svg>
            """.trimIndent()
        val doc = SvgImporter.parse(svg)
        assertEquals(100f, doc.width)
        assertEquals(5, doc.shapes.size)
        val box = doc.shapeById("box")
        assertNotNull(box)
        assertEquals("#ff0000", box.fill)
        assertEquals(10f, box.bounds().first.x, 1e-6f)
        assertEquals(200f, abs(box.signedArea()), 1e-4f)
        val curve = doc.shapeById("curve")
        assertNotNull(curve)
        assertTrue(curve.closed)
        assertTrue(curve.pathLength() > 30f)
        val arc = doc.shapeById("arc")
        assertNotNull(arc)
        assertTrue(arc.polylines[0].size > 4)
        assertEquals(20f, arc.polylines[0].last().x, 0.01f)
        // Relative commands and implicit lineto.
        val rel = SvgPathFlattener.flatten("m 5 5 10 0 0 10 z")
        assertEquals(1, rel.size)
        assertTrue(rel[0].closed)
        assertEquals(15f, rel[0].points[1].x)
        assertFailsWith<Exception> { SvgPathFlattener.flatten("M 0") }
    }

    @Test
    public fun bitmapFontLayoutWrapAndKerning() {
        val fnt =
            """
            info face="Test" size=16
            common lineHeight=18 base=14 scaleW=128 scaleH=128 pages=1
            page id=0 file="test.png"
            chars count=4
            char id=32 x=0 y=0 width=0 height=0 xoffset=0 yoffset=0 xadvance=4 page=0
            char id=65 x=0 y=0 width=10 height=12 xoffset=1 yoffset=2 xadvance=11 page=0
            char id=86 x=16 y=0 width=10 height=12 xoffset=0 yoffset=2 xadvance=11 page=0
            char id=63 x=32 y=0 width=8 height=12 xoffset=0 yoffset=2 xadvance=9 page=0
            kerning first=65 second=86 amount=-3
            """.trimIndent()
        val font = BitmapFont.parse(fnt)
        assertEquals("Test", font.face)
        assertEquals(4, font.glyphCount)
        assertEquals(-3, font.kerningBetween(65, 86))
        assertEquals(19f, font.measure("AV"), 1e-6f)
        val layout = font.layout("AV AV", maxWidth = 25f)
        assertEquals(2, layout.lineCount)
        assertTrue(layout.glyphs.isNotEmpty())
        assertTrue(layout.glyphs.all { it.u0 in 0f..1f && it.u1 in 0f..1f })
        val centred = font.layout("A", maxWidth = 100f, align = 0.5f)
        assertTrue(centred.glyphs[0].x > 40f)
    }

    @Test
    public fun atlasPackingNoOverlapAndCompose() {
        val random = Random(1234)
        val rects = (0 until 60).map { AtlasRect("sprite$it", random.nextInt(8, 120), random.nextInt(8, 120)) }
        val packer = AtlasPacker(pageWidth = 512, pageHeight = 512, padding = 2, allowRotation = true)
        val result = packer.pack(rects)
        assertEquals(60, result.placements.size)
        for (a in result.placements) {
            assertTrue(a.x + a.width <= 512 && a.y + a.height <= 512)
            for (b in result.placements) {
                if (a === b || a.page != b.page) continue
                val overlap =
                    a.x < b.x + b.width &&
                        b.x < a.x + a.width &&
                        a.y < b.y + b.height &&
                        b.y < a.y + a.height
                assertTrue(!overlap, "${a.name} overlaps ${b.name}")
            }
        }
        assertTrue(result.occupancy() > 0.3f)
        val sprites =
            rects.associate { rect ->
                rect.name to TextureData(rect.width, rect.height, ByteArray(rect.width * rect.height * 4) { 0x7F })
            }
        val pages = packer.compose(result, sprites)
        assertEquals(result.pageCount, pages.size)
        val first = result.placements.first()
        val page = pages[first.page]
        assertEquals(0x7F.toByte(), page.rgba[(first.y * 512 + first.x) * 4])
        assertFailsWith<IllegalArgumentException> { packer.pack(listOf(AtlasRect("huge", 9999, 10))) }
    }

    private fun gradientTexture(size: Int = 64): TextureData {
        val rgba = ByteArray(size * size * 4)
        for (y in 0 until size) {
            for (x in 0 until size) {
                val i = (y * size + x) * 4
                rgba[i] = (x * 255 / (size - 1)).toByte()
                rgba[i + 1] = (y * 255 / (size - 1)).toByte()
                rgba[i + 2] = 128.toByte()
                rgba[i + 3] = (200 + x % 56).toByte()
            }
        }
        return TextureData(size, size, rgba)
    }

    @Test
    public fun blockCompressionRoundTrips() {
        val texture = gradientTexture()
        for (format in listOf(BlockFormat.BC1, BlockFormat.BC3, BlockFormat.BC4, BlockFormat.BC5)) {
            val compressed = BcCodec.encode(texture, format)
            assertEquals(format.blockBytes * 16 * 16, compressed.data.size)
            val decoded = BcCodec.decode(compressed)
            if (format == BlockFormat.BC4 || format == BlockFormat.BC5) {
                // Single/dual-channel formats: only stored channels compare.
                var channelError = 0
                val channels = if (format == BlockFormat.BC4) listOf(0) else listOf(0, 1)
                for (i in 0 until 64 * 64) {
                    for (c in channels) {
                        channelError +=
                            abs(
                                (texture.rgba[i * 4 + c].toInt() and 0xFF) - (decoded.rgba[i * 4 + c].toInt() and 0xFF),
                            )
                    }
                }
                assertTrue(channelError / (64 * 64 * channels.size) < 16, "$format channel error too high")
            } else {
                val error = BcCodec.meanAbsoluteError(texture, decoded)
                assertTrue(error < 24.0, "$format MAE too high: $error")
            }
        }
        // BC3 alpha should track closely.
        val bc3 = BcCodec.decode(BcCodec.encode(texture, BlockFormat.BC3))
        var alphaError = 0
        for (i in 0 until 64 * 64) {
            alphaError += abs((texture.rgba[i * 4 + 3].toInt() and 0xFF) - (bc3.rgba[i * 4 + 3].toInt() and 0xFF))
        }
        assertTrue(alphaError / (64 * 64) < 16)
        // Solid colour compresses (nearly) losslessly.
        val solid = TextureData(16, 16, ByteArray(16 * 16 * 4) { index -> if (index % 4 == 3) 0xFF.toByte() else 0x40 })
        val solidDecoded = BcCodec.decode(BcCodec.encode(solid, BlockFormat.BC1))
        assertTrue(BcCodec.meanAbsoluteError(solid, solidDecoded) < 4.0)
        // ASTC-style codec.
        val astc = AstcStyleCodec.encode(texture)
        assertEquals(16 * 16 * 16, astc.data.size)
        val astcDecoded = AstcStyleCodec.decode(astc)
        assertTrue(BcCodec.meanAbsoluteError(texture, astcDecoded) < 24.0)
        assertTrue(CookPipeline.psnrDb(texture, astcDecoded) > 20.0)
        assertTrue(CookPipeline.estimateMipChainBytes(64, 64, BlockFormat.BC3) > astc.data.size)
    }

    @Test
    public fun incrementalCookOnlyRecooksDependents() {
        val pipeline = CookPipeline()
        pipeline.addNode(CookNode("texture"))
        pipeline.addNode(CookNode("material", listOf("texture")))
        pipeline.addNode(CookNode("scene", listOf("material")))
        pipeline.addNode(CookNode("audio"))
        val sources =
            mutableMapOf(
                "texture" to "pixels-v1".toByteArray(),
                "material" to "rough=0.5".toByteArray(),
                "scene" to "nodes".toByteArray(),
                "audio" to "wav".toByteArray(),
            )
        var cookCalls = 0
        val cook: (CookNode, ByteArray, Map<String, ByteArray>) -> ByteArray = { node, source, deps ->
            cookCalls++
            CookPipeline.stampOutput(node, source, deps)
        }
        val first = pipeline.cook({ sources[it]!! }, cook)
        assertEquals(4, first.cooked.size)
        assertEquals(listOf(listOf("audio", "texture"), listOf("material"), listOf("scene")), first.levels)
        val second = pipeline.cook({ sources[it]!! }, cook)
        assertEquals(0, second.cooked.size)
        assertEquals(4, second.skippedClean.size)
        // Editing the texture recooks texture -> material -> scene, not audio.
        sources["texture"] = "pixels-v2".toByteArray()
        assertEquals(setOf("texture", "material", "scene"), pipeline.dirtyNodes { sources[it]!! }.toSet())
        val third = pipeline.cook({ sources[it]!! }, cook)
        assertEquals(listOf("texture", "material", "scene"), third.cooked)
        assertEquals(listOf("audio"), third.skippedClean)
        assertEquals(setOf("material", "scene"), pipeline.transitiveDependents("texture"))
        // Manifest round-trip.
        val manifest = pipeline.exportManifest()
        val restored = CookPipeline()
        restored.addNode(CookNode("texture"))
        assertEquals(4, restored.importManifest(manifest))
        assertNotNull(restored.cacheEntry("scene"))
        // Cycle detection.
        val cyclic = CookPipeline()
        cyclic.addNode(CookNode("a", listOf("b")))
        cyclic.addNode(CookNode("b", listOf("a")))
        assertFailsWith<IllegalArgumentException> { cyclic.levels() }
    }
}
