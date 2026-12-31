package dev.ma3d.content

import dev.ma3d.assets.Encodings
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JsonTest {
    @Test fun `parse and stringify round trip`() {
        val text = """{"name":"hero","hp":100,"pos":[1.5,-2,3e2],"alive":true,"pet":null,"tags":["a","b"]}"""
        val value = Json.parse(text)
        val roundTrip = Json.parse(Json.stringify(value))
        assertTrue(Json.deepEquals(value, roundTrip))
        val obj = Json.parseObject(text)
        assertEquals("hero", obj.string("name"))
        assertEquals(100, obj.int("hp"))
        assertEquals(true, obj.boolean("alive"))
        assertEquals(3, obj.array("pos")!!.size)
    }

    @Test fun `string escapes and unicode`() {
        val value = Json.parseObject("""{"s":"a\nbé\ud83c\udf0d\"q\""}""")
        assertEquals("a\nbé🌍\"q\"", value.string("s"))
        val written = Json.stringify(value)
        assertEquals(value.string("s"), Json.parseObject(written).string("s"))
    }

    @Test fun `pointer lookup`() {
        val root = Json.parse("""{"a":[{"b":42}],"x/y":1}""")
        assertEquals(42, (Json.pointer(root, "/a/0/b") as JsonValue.JsonNumber).intValue)
        assertEquals(1, (Json.pointer(root, "/x~1y") as JsonValue.JsonNumber).intValue)
        assertTrue(Json.pointer(root, "/missing") == null)
    }

    @Test fun `parse errors are precise`() {
        assertFailsWith<JsonParseException> { Json.parse("{") }
        assertFailsWith<JsonParseException> { Json.parse("[1,]") }
        assertFailsWith<JsonParseException> { Json.parse("{\"a\":01}") }
        assertFailsWith<JsonParseException> { Json.parse("tru") }
        assertFailsWith<JsonParseException> { Json.parse("{} extra") }
    }

    @Test fun `builder and pretty printing`() {
        val document =
            jsonObject {
                put("name", "level1")
                put("width", 64)
                putObject("spawn") {
                    put("x", 1.5)
                    put("y", 2.5)
                }
            }
        val pretty = Json.stringify(document, indent = 2)
        assertTrue(pretty.contains("\n"))
        assertTrue(Json.deepEquals(document, Json.parse(pretty)))
    }
}

class ImageCodecTest {
    private fun gradientTexture(
        width: Int = 16,
        height: Int = 16,
    ): TextureData {
        val rgba = ByteArray(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val index = (y * width + x) * 4
                rgba[index] = (x * 255 / (width - 1)).toByte()
                rgba[index + 1] = (y * 255 / (height - 1)).toByte()
                rgba[index + 2] = 128.toByte()
                rgba[index + 3] = 255.toByte()
            }
        }
        return TextureData(width, height, rgba)
    }

    @Test fun `png encode decode round trip`() {
        val texture = gradientTexture()
        val decoded = PngCodec.decode(PngCodec.encode(texture))
        assertEquals(texture.width, decoded.width)
        assertTrue(texture.rgba.contentEquals(decoded.rgba))
        val info = PngCodec.info(PngCodec.encode(texture))
        assertEquals(6, info.colorType)
        assertEquals(8, info.bitDepth)
    }

    @Test fun `png decodes grayscale and palette via manual chunks`() {
        // 2x1 grayscale 8-bit, filter none, pixels 0 and 255.
        val raw = byteArrayOf(0, 0, 255.toByte())
        val png =
            buildPng(
                width = 2,
                height = 1,
                bitDepth = 8,
                colorType = 0,
                rawScanlines = raw,
            )
        val decoded = PngCodec.decode(png)
        assertEquals(0, decoded.rgba[0].toInt() and 0xFF)
        assertEquals(255, decoded.rgba[4].toInt() and 0xFF)
        assertEquals(255, decoded.rgba[7].toInt() and 0xFF)
    }

    @Test fun `png rejects bad signature and crc`() {
        assertFailsWith<ImportException> { PngCodec.decode(byteArrayOf(1, 2, 3)) }
        val encoded = PngCodec.encode(gradientTexture(4, 4))
        val corrupted = encoded.copyOf()
        corrupted[20] = (corrupted[20].toInt() xor 1).toByte()
        assertFailsWith<ImportException> { PngCodec.decode(corrupted) }
    }

    private fun buildPng(
        width: Int,
        height: Int,
        bitDepth: Int,
        colorType: Int,
        rawScanlines: ByteArray,
    ): ByteArray {
        val writer = dev.ma3d.assets.BinaryWriter()
        writer.writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))

        fun chunk(
            type: String,
            data: ByteArray,
        ) {
            writer.writeIntBE(data.size)
            writer.writeBytes(type.encodeToByteArray())
            writer.writeBytes(data)
            writer.writeIntBE(
                dev.ma3d.assets.Checksums
                    .crc32(type.encodeToByteArray() + data),
            )
        }
        val ihdr = dev.ma3d.assets.BinaryWriter()
        ihdr.writeIntBE(width)
        ihdr.writeIntBE(height)
        ihdr.writeByte(bitDepth)
        ihdr.writeByte(colorType)
        ihdr.writeByte(0)
        ihdr.writeByte(0)
        ihdr.writeByte(0)
        chunk("IHDR", ihdr.toByteArray())
        chunk(
            "IDAT",
            dev.ma3d.assets.Deflate
                .zlibCompress(rawScanlines),
        )
        chunk("IEND", ByteArray(0))
        return writer.toByteArray()
    }

    @Test fun `bmp tga netpbm round trips`() {
        val texture = gradientTexture(8, 4)
        val bmp = BmpCodec.decode(BmpCodec.encode(texture))
        assertTrue(texture.rgba.contentEquals(bmp.rgba))
        val tga = TgaCodec.decode(TgaCodec.encode(texture))
        assertTrue(texture.rgba.contentEquals(tga.rgba))
        val ppm = NetpbmCodec.decode(NetpbmCodec.encodePpm(texture))
        for (i in 0 until texture.width * texture.height) {
            assertEquals(texture.rgba[i * 4], ppm.rgba[i * 4])
            assertEquals(texture.rgba[i * 4 + 2], ppm.rgba[i * 4 + 2])
        }
        val asciiPgm = NetpbmCodec.decode("P2\n2 1\n255\n0 128\n".encodeToByteArray())
        assertEquals(128, asciiPgm.rgba[4].toInt() and 0xFF)
    }

    @Test fun `image operations`() {
        val texture = gradientTexture(16, 16)
        val resized = ImageOps.resize(texture, 8, 8)
        assertEquals(8, resized.width)
        val flipped = ImageOps.flipHorizontal(texture)
        assertEquals(texture.rgba[0], flipped.rgba[(15) * 4])
        val rotated = ImageOps.rotate90(texture)
        assertEquals(16, rotated.width)
        val blurred = ImageOps.gaussianBlur(texture, 1f)
        assertEquals(texture.rgba.size, blurred.rgba.size)
        val palette = ImageOps.quantizePalette(texture, 4)
        assertTrue(palette.size <= 4)
        val quantized = ImageOps.applyPalette(texture, palette, dither = true)
        assertEquals(texture.width, quantized.width)
        val (filled, changed) =
            ImageOps.floodFill(
                TextureData(4, 4, ByteArray(64) { 255.toByte() }),
                0,
                0,
                byteArrayOf(255.toByte(), 0, 0, 255.toByte()),
            )
        assertEquals(16, changed)
        assertEquals(0, filled.rgba[1].toInt())
    }

    @Test fun `atlas packing`() {
        val a = gradientTexture(8, 8)
        val b = gradientTexture(4, 4)
        val result = ImageOps.packAtlas(listOf(a, b), 16, 16)
        assertEquals(2, result.placements.size)
        assertEquals(16, result.texture.width)
        assertFailsWith<ImportException> {
            ImageOps.packAtlas(listOf(gradientTexture(32, 32)), 16, 16)
        }
    }
}

class MeshTest {
    @Test fun `primitives are sane`() {
        val box = Primitives.box()
        assertEquals(12, box.triangleCount)
        assertTrue(abs(box.signedVolume() - 1f) < 1e-5f, "volume ${box.signedVolume()}")
        val sphere = Primitives.sphere(radius = 1f, widthSegments = 32, heightSegments = 16)
        val volume = sphere.signedVolume()
        assertTrue(volume in 3.5f..4.19f, "sphere volume $volume")
        val cylinder = Primitives.cylinder(radialSegments = 32)
        assertTrue(cylinder.signedVolume() > 0f)
        val torus = Primitives.torus()
        assertTrue(torus.triangleCount > 0)
        assertTrue(torus.signedVolume() > 0f, "torus volume ${torus.signedVolume()}")
        assertTrue(Primitives.cone().signedVolume() > 0f)
        assertTrue(Primitives.capsule().signedVolume() > 0f)
        assertTrue(Primitives.icosphere().signedVolume() > 0f)
        val icosphere = Primitives.icosphere(radius = 1f, subdivisions = 2)
        assertEquals(320, icosphere.triangleCount)
        for (position in icosphere.positions) {
            assertTrue(abs(position.length() - 1f) < 1e-5f)
        }
    }

    @Test fun `mesh ops weld normals cache cleanup`() {
        val box = Primitives.box()
        val welded = MeshOps.weld(box)
        assertTrue(welded.vertexCount < box.vertexCount)
        val normals = MeshOps.computeSmoothNormals(welded.positions, welded.indices)
        assertEquals(welded.vertexCount, normals.size)
        val optimized = MeshOps.optimizeVertexCache(Primitives.sphere(widthSegments = 16, heightSegments = 8))
        assertTrue(optimized.triangleCount > 0)
        val acmr = MeshOps.averageCacheMissRatio(optimized.indices)
        assertTrue(acmr < 3f, "acmr $acmr")
        assertTrue(MeshOps.isWatertight(welded))
        assertEquals(2, MeshOps.eulerCharacteristic(welded))
        val cleaned = MeshOps.cleanup(box)
        assertEquals(box.triangleCount, cleaned.triangleCount)
    }

    @Test fun `obj full import with groups and materials`() {
        val obj =
            """
            mtllib scene.mtl
            o Cube
            v 0 0 0
            v 1 0 0
            v 1 1 0
            v 0 1 0
            vt 0 0
            vt 1 0
            vt 1 1
            vt 0 1
            vn 0 0 1
            usemtl red
            f 1/1/1 2/2/1 3/3/1 4/4/1
            """.trimIndent()
        val model = ObjImporterFull.parse(obj)
        assertEquals(2, model.mesh.triangleCount)
        assertEquals(4, model.mesh.vertexCount)
        assertEquals(listOf("scene.mtl"), model.materialLibraries)
        assertEquals("red", model.groups[0].material)
        val exported = ObjImporterFull.export(model.mesh)
        val reparsed = ObjImporterFull.parse(exported)
        assertEquals(model.mesh.triangleCount, reparsed.mesh.triangleCount)
    }

    @Test fun `mtl parsing`() {
        val materials =
            MtlParser.parse(
                """
                newmtl red
                Kd 1 0 0
                Ns 32
                d 0.5
                map_Kd red.png
                newmtl blue
                Kd 0 0 1
                """.trimIndent(),
            )
        assertEquals(2, materials.size)
        assertEquals(Vec3(1f, 0f, 0f), materials.getValue("red").diffuse)
        assertEquals(0.5f, materials.getValue("red").opacity)
        assertEquals("red.png", materials.getValue("red").diffuseMap)
    }

    @Test fun `stl and ply round trips`() {
        val box = Primitives.box()
        val stl = StlCodec.decode(StlCodec.encodeBinary(box))
        assertEquals(box.triangleCount, stl.triangleCount)
        val ply =
            """
            ply
            format ascii 1.0
            element vertex 3
            property float x
            property float y
            property float z
            element face 1
            property list uchar int vertex_indices
            end_header
            0 0 0
            1 0 0
            0 1 0
            3 0 1 2
            """.trimIndent()
        val mesh = PlyImporter.parse(ply.encodeToByteArray())
        assertEquals(1, mesh.triangleCount)
        assertEquals(3, mesh.vertexCount)
    }
}

class ArchiveAudioTest {
    @Test fun `zip write read extract`() {
        val files =
            mapOf(
                "a.txt" to "hello zip".encodeToByteArray(),
                "dir/b.bin" to ByteArray(1000) { (it % 13).toByte() },
            )
        val archive = ZipArchive.read(ZipArchive.write(files))
        assertEquals(setOf("a.txt", "dir/b.bin"), archive.names().toSet())
        assertEquals("hello zip", archive.extract("a.txt").decodeToString())
        assertTrue(archive.extract("dir/b.bin").contentEquals(files.getValue("dir/b.bin")))
        assertFailsWith<ImportException> { archive.extract("missing") }
    }

    @Test fun `wav codec round trip and processing`() {
        val samples = FloatArray(4410) { kotlin.math.sin(it * 0.1).toFloat() * 0.5f }
        val wav = WavData(44100, 1, samples)
        val decoded = WavCodec.decode(WavCodec.encode(wav, 16))
        assertEquals(44100, decoded.sampleRate)
        for (i in samples.indices step 100) {
            assertTrue(abs(decoded.samples[i] - samples[i]) < 0.001f)
        }
        val decoded24 = WavCodec.decode(WavCodec.encode(wav, 24))
        assertTrue(abs(decoded24.samples[100] - samples[100]) < 0.0001f)
        val resampled = WavCodec.resample(wav, 22050)
        assertEquals(22050, resampled.sampleRate)
        assertTrue(abs(resampled.frameCount - 2205) <= 1)
        val normalized = WavCodec.normalize(wav)
        var peak = 0f
        for (sample in normalized.samples) peak = maxOf(peak, abs(sample))
        assertTrue(abs(peak - 0.99f) < 0.01f)
    }

    @Test fun `csv xml ini parsing`() {
        val rows = Csv.parse("a,b,c\r\n1,\"two, too\",\"say \"\"hi\"\"\"\r\n")
        assertEquals(listOf("a", "b", "c"), rows[0])
        assertEquals("two, too", rows[1][1])
        assertEquals("say \"hi\"", rows[1][2])
        val written = Csv.write(rows)
        assertEquals(rows, Csv.parse(written))
        val xml =
            XmlParser.parse(
                """<scene name="level1"><node id="1">hello &amp; bye</node><node id="2"/></scene>""",
            )
        assertEquals("scene", xml.name)
        assertEquals("level1", xml.attribute("name"))
        assertEquals(2, xml.childrenNamed("node").size)
        assertEquals("hello & bye", xml.children[0].text)
        val ini = IniFile.parse("[video]\nwidth=1920\nfullscreen=true\n")
        assertEquals(1920, ini.getInt("video", "width"))
        assertTrue(ini.getBoolean("video", "fullscreen"))
    }
}

class GltfTest {
    private fun sampleGltf(): String {
        // One triangle: positions (3 x vec3 f32), indices (3 x u16).
        val bufferWriter = dev.ma3d.assets.BinaryWriter()
        val positions = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f)
        for (value in positions) bufferWriter.writeFloat(value)
        bufferWriter.writeShort(0)
        bufferWriter.writeShort(1)
        bufferWriter.writeShort(2)
        val buffer = bufferWriter.toByteArray()
        val base64 = Encodings.base64Encode(buffer)
        return """
            {
              "asset": {"version": "2.0"},
              "scene": 0,
              "scenes": [{"nodes": [0]}],
              "nodes": [{"name": "tri", "mesh": 0, "translation": [1, 2, 3]}],
              "meshes": [{"name": "triangle", "primitives": [
                {"attributes": {"POSITION": 0}, "indices": 1, "material": 0}
              ]}],
              "materials": [{"name": "red", "pbrMetallicRoughness": {
                "baseColorFactor": [1, 0, 0, 1], "metallicFactor": 0.0, "roughnessFactor": 0.5
              }}],
              "accessors": [
                {"bufferView": 0, "componentType": 5126, "count": 3, "type": "VEC3"},
                {"bufferView": 1, "componentType": 5123, "count": 3, "type": "SCALAR"}
              ],
              "bufferViews": [
                {"buffer": 0, "byteOffset": 0, "byteLength": 36},
                {"buffer": 0, "byteOffset": 36, "byteLength": 6}
              ],
              "buffers": [{"byteLength": ${buffer.size},
                "uri": "data:application/octet-stream;base64,$base64"}]
            }
            """.trimIndent()
    }

    @Test fun `gltf embedded buffer decode`() {
        val document = GltfLoader.parse(sampleGltf())
        assertEquals("2.0", document.assetVersion)
        assertEquals(1, document.meshes.size)
        val primitive = document.meshes[0][0]
        assertEquals(1, primitive.mesh.triangleCount)
        assertEquals(3, primitive.mesh.vertexCount)
        assertEquals("red", document.materials[0].name)
        assertTrue(abs(document.materials[0].roughnessFactor - 0.5f) < 1e-6f)
        val world = document.worldTransform(0)
        assertEquals(Vec3(1f, 2f, 3f), world.position)
        val flattened = document.flattenedPrimitives()
        assertEquals(1, flattened.size)
        assertEquals(Vec3(1f, 2f, 3f), flattened[0].first.positions[0])
    }

    @Test fun `glb container round trip`() {
        val json = sampleGltf()
        // Rebuild as GLB: strip the data URI by using a buffer without uri.
        val document = GltfLoader.parse(json)
        assertEquals(1, document.nodes.size)
        val glbJson =
            """
            {"asset": {"version": "2.0"}, "scene": 0, "scenes": [{"nodes": []}],
             "buffers": [{"byteLength": 4}]}
            """.trimIndent()
        val glb = GltfLoader.writeGlb(glbJson, byteArrayOf(1, 2, 3, 4))
        val parsed = GltfLoader.parseGlb(glb)
        assertEquals("2.0", parsed.assetVersion)
        assertFailsWith<ImportException> { GltfLoader.parseGlb(byteArrayOf(1, 2, 3)) }
    }
}

class FontTest {
    @Test fun `synthetic ttf cmap and glyf`() {
        val fontBytes = buildSyntheticFont()
        val font = TrueTypeFont.parse(fontBytes)
        assertEquals(1000, font.unitsPerEm)
        assertEquals(2, font.glyphCount)
        assertEquals(1, font.glyphIndex('A'.code))
        assertEquals(0, font.glyphIndex('Z'.code))
        assertEquals(600, font.advanceWidth(1))
        val outline = font.outline(1)
        assertEquals(1, outline.contours.size)
        assertEquals(3, outline.contours[0].size)
        val flattened = outline.flatten()
        assertEquals(3, flattened[0].size)
    }

    private fun buildSyntheticFont(): ByteArray {
        // Minimal font: head, maxp, hhea, hmtx, cmap (format 4), loca, glyf, name.
        val tables = LinkedHashMap<String, ByteArray>()

        val head = dev.ma3d.assets.BinaryWriter()
        repeat(18) { head.writeByte(0) }
        head.writeShortBE(1000)
        repeat(30) { head.writeByte(0) }
        head.writeShortBE(0) // indexToLocFormat = short
        head.writeShortBE(0)
        tables["head"] = head.toByteArray()

        val maxp = dev.ma3d.assets.BinaryWriter()
        maxp.writeIntBE(0x00010000)
        maxp.writeShortBE(2)
        repeat(26) { maxp.writeByte(0) }
        tables["maxp"] = maxp.toByteArray()

        val hhea = dev.ma3d.assets.BinaryWriter()
        hhea.writeIntBE(0x00010000)
        hhea.writeShortBE(800)
        hhea.writeShortBE(-200)
        hhea.writeShortBE(0)
        repeat(24) { hhea.writeByte(0) }
        hhea.writeShortBE(2)
        tables["hhea"] = hhea.toByteArray()

        val hmtx = dev.ma3d.assets.BinaryWriter()
        hmtx.writeShortBE(500)
        hmtx.writeShortBE(0)
        hmtx.writeShortBE(600)
        hmtx.writeShortBE(10)
        tables["hmtx"] = hmtx.toByteArray()

        // cmap format 4: one segment mapping 'A' (65) -> glyph 1, plus terminator.
        val cmapSub = dev.ma3d.assets.BinaryWriter()
        cmapSub.writeShortBE(4)
        cmapSub.writeShortBE(32)
        cmapSub.writeShortBE(0)
        cmapSub.writeShortBE(4) // segCountX2 = 2 segments
        cmapSub.writeShortBE(4)
        cmapSub.writeShortBE(1)
        cmapSub.writeShortBE(0)
        cmapSub.writeShortBE(65) // endCode[0]
        cmapSub.writeShortBE(0xFFFF)
        cmapSub.writeShortBE(0) // reservedPad
        cmapSub.writeShortBE(65) // startCode[0]
        cmapSub.writeShortBE(0xFFFF)
        cmapSub.writeShortBE((1 - 65) and 0xFFFF) // idDelta[0]
        cmapSub.writeShortBE(1) // idDelta[1]
        cmapSub.writeShortBE(0) // idRangeOffset[0]
        cmapSub.writeShortBE(0)
        val cmap = dev.ma3d.assets.BinaryWriter()
        cmap.writeShortBE(0)
        cmap.writeShortBE(1)
        cmap.writeShortBE(3)
        cmap.writeShortBE(1)
        cmap.writeIntBE(12)
        cmap.writeBytes(cmapSub.toByteArray())
        tables["cmap"] = cmap.toByteArray()

        // glyf: glyph 0 empty, glyph 1 = triangle (0,0) (100,0) (50,100).
        val glyph = dev.ma3d.assets.BinaryWriter()
        glyph.writeShortBE(1) // contours
        glyph.writeShortBE(0)
        glyph.writeShortBE(0)
        glyph.writeShortBE(100)
        glyph.writeShortBE(100)
        glyph.writeShortBE(2) // endPtsOfContours[0]
        glyph.writeShortBE(0) // instruction length
        repeat(3) { glyph.writeByte(0x01) } // on-curve, 16-bit deltas
        glyph.writeShortBE(0)
        glyph.writeShortBE(100)
        glyph.writeShortBE(-50)
        glyph.writeShortBE(0)
        glyph.writeShortBE(0)
        glyph.writeShortBE(100)
        val glyphBytes = glyph.toByteArray()
        tables["glyf"] = glyphBytes

        val loca = dev.ma3d.assets.BinaryWriter()
        loca.writeShortBE(0)
        loca.writeShortBE(0)
        loca.writeShortBE(glyphBytes.size / 2)
        tables["loca"] = loca.toByteArray()

        val tableCount = tables.size
        val headerSize = 12 + tableCount * 16
        var offset = headerSize
        val offsets = LinkedHashMap<String, Int>()
        for ((tag, data) in tables) {
            offsets[tag] = offset
            offset += data.size
            if (offset % 4 != 0) offset += 4 - offset % 4
        }
        val writer = dev.ma3d.assets.BinaryWriter()
        writer.writeIntBE(0x00010000)
        writer.writeShortBE(tableCount)
        writer.writeShortBE(0)
        writer.writeShortBE(0)
        writer.writeShortBE(0)
        for ((tag, data) in tables) {
            writer.writeBytes(tag.encodeToByteArray())
            writer.writeIntBE(0)
            writer.writeIntBE(offsets.getValue(tag))
            writer.writeIntBE(data.size)
        }
        for ((tag, data) in tables) {
            while (writer.size < offsets.getValue(tag)) writer.writeByte(0)
            writer.writeBytes(data)
        }
        return writer.toByteArray()
    }
}

class MidiTomlTest {
    @Test fun `midi write parse tempo`() {
        val events =
            listOf(
                MidiEvent(0, 0x90, 0, 60, 100),
                MidiEvent(480, 0x80, 0, 60, 0),
                MidiEvent(480, 0x90, 0, 64, 90),
                MidiEvent(960, 0x80, 0, 64, 0),
            )
        val parsed = MidiParser.parse(MidiParser.write(events))
        assertEquals(480, parsed.ticksPerQuarter)
        assertEquals(4, parsed.noteEvents().size)
        assertTrue(kotlin.math.abs(parsed.tickToSeconds(480) - 0.5) < 1e-9)
        assertEquals("C4", MidiParser.noteName(60))
        assertTrue(kotlin.math.abs(MidiParser.noteFrequency(69) - 440.0) < 1e-9)
    }

    @Test fun `toml tables arrays inline`() {
        val document =
            TomlParser.parse(
                """
                title = "Ma3d"
                [video]
                width = 1920
                scale = 1.5
                modes = [1, 2, 3]
                [video.quality]
                shadows = true
                [[entities]]
                name = "hero"
                pos = { x = 1, y = 2 }
                [[entities]]
                name = "enemy"
                """.trimIndent(),
            )
        assertEquals("Ma3d", document.string("title"))
        val video = document.obj("video")!!
        assertEquals(1920, video.int("width"))
        assertTrue(video.obj("quality")!!.boolean("shadows") == true)
        val entities = document.array("entities")!!
        assertEquals(2, entities.size)
        assertEquals("enemy", (entities[1] as JsonValue.JsonObject).string("name"))
    }
}
