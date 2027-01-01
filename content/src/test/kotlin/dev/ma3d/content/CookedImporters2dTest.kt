package dev.ma3d.content

import dev.ma3d.assets.BinaryWriter
import dev.ma3d.assets.Encodings
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CookedImporters2dTest {
    private fun texture(
        w: Int,
        h: Int,
    ): TextureData {
        val rgba = ByteArray(w * h * 4)
        for (i in rgba.indices) rgba[i] = (i * 37 % 256).toByte()
        return TextureData(w, h, rgba)
    }

    @Test
    fun `cooked texture round trips with mips and premultiply`() {
        val source = texture(16, 8)
        val cooked = CookedTexture.cook(source, premultiply = true)
        val read = CookedTexture.read(cooked)
        assertEquals(16, read.width)
        assertEquals(8, read.height)
        assertTrue(read.premultiplied)
        assertEquals(5, read.mips.size)
        assertEquals(16 * 8 * 4, read.mips[0].size)
        assertEquals(CookedKind.TEXTURE, CookedEnvelope.peekHeader(cooked).kind)
    }

    @Test
    fun `cooked texture v1 migrates forward`() {
        val source = texture(4, 4)
        val writer = BinaryWriter()
        writer.writeInt(4)
        writer.writeInt(4)
        writer.writeByteArray(source.rgba)
        val v1 = CookedEnvelope.wrap(CookedKind.TEXTURE, 1, writer.toByteArray())
        val read = CookedTexture.read(v1)
        assertEquals(4, read.width)
        assertTrue(read.mips.size > 1)
        assertTrue(read.mips[0].contentEquals(source.rgba))
    }

    @Test
    fun `cooked atlas tilemap and font round trip`() {
        val atlas =
            CookedAtlas(
                256,
                256,
                listOf(
                    CookedAtlasRegion("hero_0", 0, 0, 32, 32),
                    CookedAtlasRegion("hero_1", 32, 0, 32, 32, 2, 3, 36, 38),
                ),
                listOf(
                    CookedAtlasClip("walk", listOf("hero_0", "hero_1"), listOf(0.1f, 0.2f)),
                ),
            )
        val readAtlas = CookedAtlas.read(CookedAtlas.cook(atlas))
        assertEquals(2, readAtlas.regions.size)
        assertEquals(36, assertNotNull(readAtlas.region("hero_1")).sourceWidth)
        assertEquals(0.2f, assertNotNull(readAtlas.clip("walk")).frameDurations[1])

        val cells = intArrayOf(0, 0, 1, 1, 1, 2, 2, 2, 0, 0, 0, 3)
        val map =
            CookedTilemap(
                16,
                16,
                listOf(
                    CookedTileLayer(
                        "ground",
                        "tiles",
                        -2,
                        3,
                        4,
                        3,
                        cells,
                        properties = mapOf("music" to "cave"),
                    ),
                ),
                listOf(CookedMapObject("spawn", "player", 32f, 48f, 16f, 16f)),
            )
        val readMap = CookedTilemap.read(CookedTilemap.cook(map))
        val layer = assertNotNull(readMap.layer("ground"))
        assertTrue(layer.cells.contentEquals(cells))
        assertEquals(1, layer.tileAt(0, 3))
        assertEquals("cave", layer.properties["music"])
        assertEquals("spawn", readMap.objects[0].name)

        val font =
            CookedFontSdf(
                256,
                256,
                48,
                6f,
                40f,
                -10f,
                listOf(CookedGlyph(65, 0, 0, 30, 40, 32f, 1f, 38f)),
                mapOf(CookedFontSdf.kerningKey(65, 86) to -3f),
            )
        val readFont = CookedFontSdf.read(CookedFontSdf.cook(font))
        assertEquals(32f, assertNotNull(readFont.glyph(65)).advance)
        assertEquals(-3f, readFont.kern(65, 86))
        assertEquals(0f, readFont.kern(65, 66))
    }

    @Test
    fun `cooked readers reject corruption with typed errors`() {
        val cooked = CookedTexture.cook(texture(8, 8))
        val corrupted = cooked.copyOf()
        corrupted[20] = (corrupted[20] + 1).toByte()
        assertFailsWith<CookedFormatException> { CookedTexture.read(corrupted) }
        assertFailsWith<CookedFormatException> {
            CookedTexture.read(cooked.copyOf(10))
        }
        assertFailsWith<CookedFormatException> {
            CookedAtlas.read(cooked)
        }
        val future =
            CookedEnvelope.wrap(CookedKind.TEXTURE, 99, byteArrayOf(1, 2, 3))
        assertFailsWith<CookedFormatException> { CookedTexture.read(future) }
    }

    @Test
    fun `fuzz cooked readers never throw untyped errors`() {
        val random = Random(1234)
        repeat(400) {
            val bytes = ByteArray(random.nextInt(0, 200)) { random.nextInt(256).toByte() }
            for (reader in listOf<(ByteArray) -> Any>(
                { CookedTexture.read(it) },
                { CookedAtlas.read(it) },
                { CookedTilemap.read(it) },
                { CookedFontSdf.read(it) },
            )) {
                try {
                    reader(bytes)
                } catch (e: CookedFormatException) {
                    // Expected typed failure.
                }
            }
        }
        // Mutations of valid files: same contract.
        val valid =
            CookedTilemap.cook(
                CookedTilemap(
                    16,
                    16,
                    listOf(CookedTileLayer("l", "t", 0, 0, 2, 2, intArrayOf(1, 2, 3, 4))),
                ),
            )
        repeat(400) {
            val mutated = valid.copyOf()
            repeat(random.nextInt(1, 6)) {
                val index = random.nextInt(mutated.size)
                mutated[index] = random.nextInt(256).toByte()
            }
            try {
                CookedTilemap.read(mutated)
            } catch (e: CookedFormatException) {
                // Expected typed failure.
            }
        }
    }

    @Test
    fun `tiled json import with objects properties and flips`() {
        val json =
            """
            {
              "tilewidth": 16, "tileheight": 16, "orientation": "orthogonal",
              "infinite": false,
              "tilesets": [{"firstgid": 1, "name": "base", "tilewidth": 16,
                "tileheight": 16, "tilecount": 64, "columns": 8, "image": "base.png"}],
              "layers": [
                {"type": "tilelayer", "name": "ground", "width": 3, "height": 2,
                 "opacity": 0.9, "parallaxx": 0.5,
                 "data": [1, 2, 2147483651, 0, 3, 4],
                 "properties": [{"name": "music", "type": "string", "value": "cave"}]},
                {"type": "objectgroup", "name": "spawns", "objects": [
                  {"name": "hero", "type": "player", "x": 32, "y": 48,
                   "width": 16, "height": 24,
                   "properties": [{"name": "hp", "type": "int", "value": 10}]}
                ]}
              ]
            }
            """.trimIndent()
        val imported = TiledImporter.parseJson(json)
        val layer = assertNotNull(imported.map.layer("ground"))
        assertEquals(3, layer.width)
        assertEquals(0.5f, layer.parallaxX)
        assertEquals("cave", layer.properties["music"])
        val flipped = layer.cells[2]
        assertTrue(TiledGid.flipX(flipped))
        assertEquals(3, TiledGid.tileId(flipped))
        assertEquals(3, imported.localId(flipped))
        assertEquals("base", assertNotNull(imported.tilesetFor(5)).name)
        assertEquals("hero", imported.map.objects[0].name)
        assertEquals("10", imported.map.objects[0].properties["hp"])
    }

    @Test
    fun `tiled base64 and infinite chunks`() {
        val cells = intArrayOf(1, 2, 3, 4)
        val bytes = ByteArray(16)
        for ((i, cell) in cells.withIndex()) {
            bytes[i * 4] = cell.toByte()
        }
        val encoded = Encodings.base64Encode(bytes)
        val json =
            """
            {"tilewidth": 8, "tileheight": 8, "infinite": true, "tilesets": [],
             "layers": [{"type": "tilelayer", "name": "inf",
               "chunks": [{"x": -2, "y": 0, "width": 2, "height": 2,
                           "data": "$encoded"}]}]}
            """.trimIndent()
        val imported = TiledImporter.parseJson(json)
        val layer = assertNotNull(imported.map.layer("inf"))
        assertEquals(-2, layer.originX)
        assertTrue(layer.cells.contentEquals(cells))
        assertTrue(imported.infinite)
    }

    @Test
    fun `tiled tmx csv import`() {
        val tmx =
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <map orientation="orthogonal" tilewidth="16" tileheight="16">
              <tileset firstgid="1" name="base" tilewidth="16" tileheight="16"
                       tilecount="16" columns="4">
                <image source="base.png" width="64" height="64"/>
              </tileset>
              <layer name="ground" width="3" height="2" opacity="0.8">
                <properties><property name="zone" value="forest"/></properties>
                <data encoding="csv">1,2,3,4,0,6</data>
              </layer>
              <objectgroup name="spawns">
                <object name="door" type="exit" x="16" y="32" width="16" height="32"/>
              </objectgroup>
            </map>
            """.trimIndent()
        val imported = TiledImporter.parseTmx(tmx)
        val layer = assertNotNull(imported.map.layer("ground"))
        assertTrue(layer.cells.contentEquals(intArrayOf(1, 2, 3, 4, 0, 6)))
        assertEquals("forest", layer.properties["zone"])
        assertEquals("door", imported.map.objects[0].name)
        assertEquals("base.png", imported.tilesets[0].image)
    }

    @Test
    fun `aseprite and texturepacker atlas import`() {
        val aseprite =
            """
            {"frames": {
               "hero 0": {"frame": {"x":0,"y":0,"w":16,"h":16},
                 "spriteSourceSize": {"x":1,"y":2,"w":16,"h":16},
                 "sourceSize": {"w":18,"h":20}, "duration": 100},
               "hero 1": {"frame": {"x":16,"y":0,"w":16,"h":16},
                 "spriteSourceSize": {"x":0,"y":0,"w":16,"h":16},
                 "sourceSize": {"w":16,"h":16}, "duration": 200}
             },
             "meta": {"size": {"w":64,"h":64},
               "frameTags": [{"name":"walk","from":0,"to":1,"direction":"pingpong"}]}}
            """.trimIndent()
        val atlas = AsepriteImporter.parseJson(aseprite)
        assertEquals(64, atlas.pageWidth)
        assertEquals(2, atlas.regions.size)
        assertEquals(18, assertNotNull(atlas.region("hero 0")).sourceWidth)
        val walk = assertNotNull(atlas.clip("walk"))
        assertEquals(listOf("hero 0", "hero 1"), walk.frameRegions)
        assertEquals(0.1f, walk.frameDurations[0])

        val packer =
            """
            {"frames": [{"filename": "coin.png",
               "frame": {"x":4,"y":4,"w":12,"h":12},
               "spriteSourceSize": {"x":2,"y":2,"w":12,"h":12},
               "sourceSize": {"w":16,"h":16},
               "pivot": {"x":0.5,"y":1.0}}],
             "meta": {"size": {"w":128,"h":128}}}
            """.trimIndent()
        val packed = TexturePackerImporter.parseJson(packer)
        val coin = assertNotNull(packed.region("coin.png"))
        assertEquals(1f, coin.pivotY)
        assertEquals(16, coin.sourceWidth)
    }

    @Test
    fun `ldtk level import tiles intgrid entities`() {
        val json =
            """
            {"levels": [{"identifier": "Level_0", "layerInstances": [
              {"__identifier": "Entities", "__type": "Entities", "__gridSize": 16,
               "__cWid": 4, "__cHei": 3, "__opacity": 1,
               "entityInstances": [{"__identifier": "Player", "px": [32, 16],
                 "width": 16, "height": 16,
                 "fieldInstances": [{"__identifier": "hp", "__value": 5}]}]},
              {"__identifier": "Collision", "__type": "IntGrid", "__gridSize": 16,
               "__cWid": 4, "__cHei": 3, "__opacity": 1,
               "intGridCsv": [0,0,0,0, 0,1,1,0, 1,1,1,1]},
              {"__identifier": "Tiles", "__type": "Tiles", "__gridSize": 16,
               "__cWid": 4, "__cHei": 3, "__opacity": 1,
               "__tilesetRelPath": "tiles.png",
               "gridTiles": [{"px": [0, 32], "src": [0, 0], "t": 4, "f": 1}]}
            ]}]}
            """.trimIndent()
        val imported = LdtkImporter.parseLevelJson(json)
        assertEquals(16, imported.map.tileWidth)
        val collision = assertNotNull(imported.map.layer("Collision"))
        assertEquals("true", collision.properties["intgrid"])
        assertEquals(1, collision.cells[5])
        val tiles = assertNotNull(imported.map.layer("Tiles"))
        assertTrue(TiledGid.flipX(tiles.cells[8]))
        assertEquals(5, TiledGid.tileId(tiles.cells[8]))
        assertEquals("Player", imported.map.objects[0].name)
        assertEquals("5", imported.map.objects[0].properties["hp"])
        // Bottom layer (Tiles in file order last) paints first.
        assertTrue(tiles.zOrder < collision.zOrder)
    }

    @Test
    fun `fuzz importers fail with ImportException only`() {
        val random = Random(99)
        val alphabet = "{}[]\",:0123456789truefalsn.x "
        repeat(300) {
            val text =
                buildString {
                    repeat(random.nextInt(0, 120)) {
                        append(alphabet[random.nextInt(alphabet.length)])
                    }
                }
            for (parser in listOf<(String) -> Any>(
                { TiledImporter.parseJson(it) },
                { AsepriteImporter.parseJson(it) },
                { TexturePackerImporter.parseJson(it) },
                { LdtkImporter.parseLevelJson(it) },
            )) {
                try {
                    parser(text)
                } catch (e: ImportException) {
                    // Expected typed failure.
                }
            }
        }
    }

    @Test
    fun `cook cache hits eviction and manifest round trip`() {
        val cache = CookCacheStore(MemoryBlobStore(), maxBytes = 64)
        val cooked = ByteArray(40) { 1 }
        cache.store("a", inputHash = 10L, cookerVersion = 1, cooked = cooked)
        assertNotNull(cache.lookup("a", 10L, 1))
        assertEquals(1, cache.hits)
        assertEquals(null, cache.lookup("a", 11L, 1))
        assertEquals(null, cache.lookup("a", 10L, 2))
        cache.store("b", inputHash = 20L, cookerVersion = 1, cooked = ByteArray(40) { 2 })
        assertTrue(cache.evictions >= 1)
        val text = cache.manifestText()
        val restored = CookCacheStore(MemoryBlobStore())
        restored.loadManifestText(text)
        assertEquals(cache.manifestSize, restored.manifestSize)
    }

    @Test
    fun `cook executor levels cache and failure isolation`() {
        val cache = CookCacheStore(MemoryBlobStore())
        val jobs =
            listOf(
                CookJob("tex", 1L, 1) { byteArrayOf(1, 2, 3) },
                CookJob("mat", 2L, 1, dependencies = listOf("tex")) { byteArrayOf(4) },
                CookJob("broken", 3L, 1) { throw IllegalStateException("boom") },
                CookJob("child", 4L, 1, dependencies = listOf("broken")) { byteArrayOf(5) },
                CookJob("level", 5L, 1, dependencies = listOf("mat")) { byteArrayOf(6) },
            )
        val report = CookExecutor(cache, workers = 4).run(jobs)
        assertEquals(3, report.cookedCount)
        assertEquals(1, report.failedCount)
        assertTrue(!report.succeeded)
        val outcomes = report.results.associate { it.assetId to it.outcome }
        assertEquals(CookOutcome.SKIPPED_DEPENDENCY_FAILED, outcomes["child"])

        val second =
            CookExecutor(cache, workers = 1).run(
                jobs.filter { it.assetId != "broken" && it.assetId != "child" },
            )
        assertEquals(3, second.cacheHitCount)
        assertTrue(second.succeeded)
        // Report text is worker-count independent.
        val parallel =
            CookExecutor(CookCacheStore(MemoryBlobStore()), workers = 4)
                .run(jobs.filter { it.assetId != "broken" && it.assetId != "child" })
        val serial =
            CookExecutor(CookCacheStore(MemoryBlobStore()), workers = 1)
                .run(jobs.filter { it.assetId != "broken" && it.assetId != "child" })
        assertEquals(serial.toText(), parallel.toText())
    }

    @Test
    fun `invalidation walks transitive dependents in topo order`() {
        val dependencies =
            mapOf(
                "mat" to listOf("tex"),
                "level" to listOf("mat", "script"),
                "script" to emptyList(),
                "tex" to emptyList(),
                "other" to emptyList(),
            )
        val affected = CookInvalidation.affected(setOf("tex"), dependencies)
        assertEquals(listOf("tex", "mat", "level"), affected)
    }
}
