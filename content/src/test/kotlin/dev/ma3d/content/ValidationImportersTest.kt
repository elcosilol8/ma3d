package dev.ma3d.content

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class ValidationImportersTest {
    // ----- mesh validation -----

    private fun tetraMesh(): AttributedMesh {
        val positions =
            listOf(
                Vec3(0f, 0f, 0f),
                Vec3(1f, 0f, 0f),
                Vec3(0f, 1f, 0f),
                Vec3(0f, 0f, 1f),
            )
        val indices = listOf(0, 2, 1, 0, 1, 3, 0, 3, 2, 1, 2, 3)
        val normals = MeshOps.computeSmoothNormals(positions, indices)
        val uvs = listOf(Vec2(0f, 0f), Vec2(1f, 0f), Vec2(0f, 1f), Vec2(1f, 1f))
        return AttributedMesh(positions, indices, normals, uvs)
    }

    @Test
    public fun cleanMeshValidates() {
        val report = MeshValidator.validate("mesh/tetra", tetraMesh())
        assertTrue(report.isCookable, report.describe())
        assertTrue(report.errors.isEmpty(), report.describe())
    }

    @Test
    public fun degenerateAndDuplicateDetection() {
        val positions =
            listOf(
                Vec3(0f, 0f, 0f),
                Vec3(1f, 0f, 0f),
                Vec3(2f, 0f, 0f),
                Vec3(0f, 0f, 0f),
            )
        val mesh = AttributedMesh(positions, listOf(0, 1, 2, 0, 1, 1))
        assertEquals(2, MeshValidator.countDegenerateTriangles(mesh))
        assertEquals(1, MeshValidator.countDuplicateVertices(mesh))
        val report = MeshValidator.validate("mesh/bad", mesh)
        assertTrue(report.issues.any { it.code == "degenerate-triangles" })
        assertTrue(report.issues.any { it.code == "missing-normals" })
        assertTrue(report.issues.any { it.code == "missing-uvs" })
    }

    @Test
    public fun edgeStatisticsClassifyTopology() {
        val stats = MeshValidator.edgeStatistics(tetraMesh())
        assertEquals(6, stats.totalEdges)
        assertEquals(0, stats.boundaryEdges)
        assertEquals(0, stats.nonManifoldEdges)
        // Open quad: 4 boundary edges.
        val quad =
            AttributedMesh(
                listOf(Vec3(0f, 0f, 0f), Vec3(1f, 0f, 0f), Vec3(1f, 1f, 0f), Vec3(0f, 1f, 0f)),
                listOf(0, 1, 2, 0, 2, 3),
            )
        val quadStats = MeshValidator.edgeStatistics(quad)
        assertEquals(4, quadStats.boundaryEdges)
        // Same winding twice on the shared edge.
        val flipped =
            AttributedMesh(
                quad.positions,
                listOf(0, 1, 2, 0, 3, 2),
            )
        assertTrue(MeshValidator.edgeStatistics(flipped).inconsistentWinding > 0)
    }

    @Test
    public fun meshBudgetEnforced() {
        val report =
            MeshValidator.validate(
                "mesh/tetra",
                tetraMesh(),
                AssetBudgets(maxTriangles = 2),
            )
        assertFalse(report.isCookable)
        assertTrue(report.errors.any { it.code == "triangle-budget" })
    }

    // ----- texture / audio / path validation -----

    private fun texture(
        width: Int,
        height: Int,
        pixel: (Int, Int) -> IntArray,
    ): TextureData {
        val rgba = ByteArray(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val channels = pixel(x, y)
                val offset = (y * width + x) * 4
                for (channel in 0 until 4) {
                    rgba[offset + channel] = channels[channel].toByte()
                }
            }
        }
        return TextureData(width, height, rgba)
    }

    @Test
    public fun textureValidation() {
        val good = texture(64, 64) { x, y -> intArrayOf(x * 4, y * 4, 128, 255) }
        assertTrue(TextureValidator.validate("tex/good", good).isCookable)
        val transparent = texture(16, 16) { _, _ -> intArrayOf(255, 0, 0, 0) }
        val report = TextureValidator.validate("tex/bad", transparent)
        assertTrue(report.errors.any { it.code == "fully-transparent" })
        val odd = texture(100, 50) { x, y -> intArrayOf(x, y, 0, 255) }
        assertTrue(
            TextureValidator.validate("tex/odd", odd).issues.any {
                it.code == "non-power-of-two"
            },
        )
        val flat = texture(32, 32) { _, _ -> intArrayOf(10, 20, 30, 255) }
        assertTrue(TextureValidator.isSingleColour(flat))
        assertEquals(
            64L * 64 * 4 + 32L * 32 * 4 + 16L * 16 * 4 + 8L * 8 * 4 +
                4L * 4 * 4 + 2L * 2 * 4 + 4L,
            TextureValidator.mipChainBytes(64, 64),
        )
    }

    @Test
    public fun audioValidation() {
        val silent = WavData(44100, 1, FloatArray(4410))
        val silentReport = AudioValidator.validate("audio/silent", silent)
        assertTrue(silentReport.errors.any { it.code == "silent-audio" })
        val clipped =
            WavData(44100, 1, FloatArray(4410) { if (it % 2 == 0) 1f else -1f })
        assertTrue(
            AudioValidator.validate("audio/clipped", clipped).issues.any {
                it.code == "clipping"
            },
        )
        val good =
            WavData(
                48000,
                2,
                FloatArray(9600) { kotlin.math.sin(it * 0.05).toFloat() * 0.5f },
            )
        assertTrue(AudioValidator.validate("audio/good", good).isCookable)
    }

    @Test
    public fun pathRules() {
        assertTrue(AssetPathRules.validate("assets/textures/ground_albedo.png").issues.isEmpty())
        assertTrue(
            AssetPathRules.validate("../escape.png").errors.any { it.code == "path-traversal" },
        )
        assertTrue(
            AssetPathRules.validate("assets/My Texture.PNG").issues.any {
                it.code == "spaces-in-name"
            },
        )
        val collisions =
            AssetPathRules.validateAll(listOf("a/Ground.png", "a/ground.png", "a/ground.png"))
        assertTrue(collisions.errors.any { it.code == "case-collision" })
        assertTrue(collisions.errors.any { it.code == "duplicate-path" })
    }

    // ----- QOI -----

    @Test
    public fun qoiRoundTrip() {
        val source =
            texture(37, 23) { x, y ->
                intArrayOf((x * 7 + y) % 256, (y * 11) % 256, (x * x + y) % 256, if (x < 5) 128 else 255)
            }
        val encoded = QoiCodec.encode(source)
        val decoded = QoiCodec.decode(encoded)
        assertEquals(37, decoded.texture.width)
        assertEquals(23, decoded.texture.height)
        assertTrue(source.rgba.contentEquals(decoded.texture.rgba))
        // Deterministic encoding.
        assertTrue(encoded.contentEquals(QoiCodec.encode(source)))
        // Runs compress: a flat image is tiny.
        val flat = texture(128, 128) { _, _ -> intArrayOf(200, 100, 50, 255) }
        assertTrue(QoiCodec.encode(flat).size < 600)
        assertFailsWith<ImportException> { QoiCodec.decode(byteArrayOf(1, 2, 3)) }
    }

    // ----- Radiance HDR -----

    @Test
    public fun radianceHdrFlatDecode() {
        val header = "#?RADIANCE\nFORMAT=32-bit_rle_rgbe\n\n-Y 2 +X 4\n"
        val pixels =
            byteArrayOf(
                // Row 0: red, green, blue, white at exponent 128 (scale 2^-8 * 256 = 1)
                255.toByte(),
                0,
                0,
                128.toByte(),
                0,
                255.toByte(),
                0,
                128.toByte(),
                0,
                0,
                255.toByte(),
                128.toByte(),
                128.toByte(),
                128.toByte(),
                128.toByte(),
                129.toByte(),
                // Row 1: black + bright (exponent 136 => scale 1 per unit)
                0,
                0,
                0,
                0,
                10,
                20,
                30,
                136.toByte(),
                1,
                2,
                3,
                120.toByte(),
                255.toByte(),
                255.toByte(),
                255.toByte(),
                140.toByte(),
            )
        val image = RadianceHdrImporter.decode(header.encodeToByteArray() + pixels)
        assertEquals(4, image.width)
        assertEquals(2, image.height)
        val red = image.texel(0, 0)
        assertEquals(255f / 256f, red.x, 0.001f)
        assertEquals(0f, red.y, 0.001f)
        val bright = image.texel(1, 1)
        assertEquals(10f, bright.x, 0.001f)
        assertTrue(image.maxLuminance() > 100f)
        val preview = image.toneMapped()
        assertEquals(4, preview.width)
        assertFailsWith<ImportException> {
            RadianceHdrImporter.decode("not hdr".encodeToByteArray())
        }
    }

    @Test
    public fun radianceHdrRleDecode() {
        val width = 16
        val header = "#?HDR\nFORMAT=32-bit_rle_rgbe\n\n-Y 1 +X $width\n"
        // RLE scanline: marker 2,2,widthHi,widthLo then per-channel runs.
        val scanline = mutableListOf<Byte>()
        scanline += listOf(2, 2, 0, width).map { it.toByte() }
        // R channel: run of 16 value 200; G: literal 1..16; B: run 16 of 50; E: run 16 of 128.
        scanline += (128 + 16).toByte()
        scanline += 200.toByte()
        scanline += 16.toByte()
        for (i in 1..16) scanline += i.toByte()
        scanline += (128 + 16).toByte()
        scanline += 50.toByte()
        scanline += (128 + 16).toByte()
        scanline += 128.toByte()
        val image =
            RadianceHdrImporter.decode(
                header.encodeToByteArray() + scanline.toByteArray(),
            )
        assertEquals(200f / 256f, image.texel(0, 0).x, 0.001f)
        assertEquals(16f / 256f, image.texel(15, 0).y, 0.001f)
        assertEquals(50f / 256f, image.texel(7, 0).z, 0.001f)
    }

    // ----- OFF / LUT / subtitles / DDS -----

    @Test
    public fun offImporter() {
        val mesh =
            OffImporter.parse(
                """
                OFF
                # a quad and a triangle
                5 2 0
                0 0 0
                1 0 0
                1 1 0
                0 1 0
                0.5 0.5 1
                4 0 1 2 3
                3 0 1 4
                """.trimIndent(),
            )
        assertEquals(5, mesh.positions.size)
        assertEquals(3, mesh.triangleCount)
        assertEquals(5, mesh.normals.size)
        assertFailsWith<ImportException> { OffImporter.parse("NOPE\n1 1 0\n0 0 0\n3 0 0 0") }
        assertFailsWith<ImportException> {
            OffImporter.parse("OFF\n3 1 0\n0 0 0\n1 0 0\n0 1 0\n3 0 1 9")
        }
    }

    @Test
    public fun cubeLutIdentityAndSampling() {
        val size = 4
        val builder = StringBuilder("TITLE \"identity\"\nLUT_3D_SIZE $size\n")
        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    builder.append(
                        "${r / (size - 1f)} ${g / (size - 1f)} ${b / (size - 1f)}\n",
                    )
                }
            }
        }
        val lut = CubeLutImporter.parse(builder.toString())
        assertEquals("identity", lut.title)
        assertTrue(lut.isIdentity())
        val sampled = lut.sample(0.25f, 0.5f, 0.75f)
        assertEquals(0.25f, sampled.x, 0.001f)
        assertEquals(0.5f, sampled.y, 0.001f)
        assertEquals(0.75f, sampled.z, 0.001f)
        assertFailsWith<ImportException> {
            CubeLutImporter.parse("LUT_1D_SIZE 16\n0 0 0\n")
        }
    }

    @Test
    public fun subtitleParsers() {
        val srt =
            SubtitleImporter.parseSrt(
                """
                1
                00:00:01,000 --> 00:00:03,500
                Hello <i>world</i>

                2
                00:00:04,000 --> 00:00:05,000
                Second line
                """.trimIndent(),
            )
        assertEquals(2, srt.cues.size)
        assertEquals("Hello world", srt.cues[0].text)
        assertEquals(1.0, srt.cues[0].startSeconds, 0.001)
        assertEquals("Hello world", srt.cueAt(2.0)?.text)
        assertEquals(null, srt.cueAt(3.7))
        val vtt =
            SubtitleImporter.parseVtt(
                """
                WEBVTT

                NOTE a comment

                00:01.000 --> 00:03.000
                <v Emanuel>Hola</v>

                00:04.000 --> 00:05.500
                Chau
                """.trimIndent(),
            )
        assertEquals(2, vtt.cues.size)
        assertEquals("Emanuel", vtt.cues[0].speaker)
        assertEquals("Hola", vtt.cues[0].text)
        assertFailsWith<ImportException> { SubtitleImporter.parseVtt("no header") }
    }

    @Test
    public fun ddsHeaderParser() {
        val bytes = ByteArray(128 + 64)

        fun putU32(
            offset: Int,
            value: Int,
        ) {
            bytes[offset] = value.toByte()
            bytes[offset + 1] = (value shr 8).toByte()
            bytes[offset + 2] = (value shr 16).toByte()
            bytes[offset + 3] = (value shr 24).toByte()
        }
        bytes[0] = 'D'.code.toByte()
        bytes[1] = 'D'.code.toByte()
        bytes[2] = 'S'.code.toByte()
        bytes[3] = ' '.code.toByte()
        putU32(4, 124)
        putU32(12, 256) // height
        putU32(16, 512) // width
        putU32(28, 10) // mips
        putU32(76, 32) // pixel format size
        val fourCc = "DXT5"
        for (i in fourCc.indices) bytes[84 + i] = fourCc[i].code.toByte()
        val info = DdsHeaderParser.parse(bytes)
        assertEquals(512, info.width)
        assertEquals(256, info.height)
        assertEquals(10, info.mipCount)
        assertEquals("BC3", info.formatName)
        assertFalse(info.isCubeMap)
        assertTrue((info.expectedBlockBytes() ?: 0) > 512 * 256 / 2)
        assertFailsWith<ImportException> { DdsHeaderParser.parse(ByteArray(200)) }
    }
}
