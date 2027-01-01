package dev.ma3d.content

import dev.ma3d.assets.Encodings

/*
 * Importers for the open 2D authoring formats the pipeline was missing:
 * Tiled maps (JSON + TMX/XML, CSV and base64 layer data, flip flags),
 * Aseprite sprite-sheet JSON (frames + frame tags), TexturePacker JSON
 * (hash and array forms) and LDtk level JSON (tile layers, IntGrid,
 * entities). All produce the cooked-format data model so cooking is a
 * straight serialization step. Malformed input raises [ImportException].
 */

/** Tiled flip flags packed into the high bits of a global tile id. */
public object TiledGid {
    public const val FLIP_HORIZONTAL: Int = 0x80000000.toInt()
    public const val FLIP_VERTICAL: Int = 0x40000000
    public const val FLIP_DIAGONAL: Int = 0x20000000
    public const val ID_MASK: Int = 0x1FFFFFFF

    public fun tileId(gid: Int): Int = gid and ID_MASK

    public fun flipX(gid: Int): Boolean = gid and FLIP_HORIZONTAL != 0

    public fun flipY(gid: Int): Boolean = gid and FLIP_VERTICAL != 0

    public fun flipDiagonal(gid: Int): Boolean = gid and FLIP_DIAGONAL != 0
}

/** One tileset reference inside an imported Tiled map. */
public data class ImportedTilesetRef(
    public val firstGid: Int,
    public val name: String,
    public val tileWidth: Int,
    public val tileHeight: Int,
    public val tileCount: Int,
    public val columns: Int,
    public val image: String?,
)

/** Imported map: cooked tilemap plus tileset references and metadata. */
public class ImportedTilemap(
    public val map: CookedTilemap,
    public val tilesets: List<ImportedTilesetRef>,
    public val orientation: String,
    public val infinite: Boolean,
    public val properties: Map<String, String>,
) {
    /** Tileset owning [gid], by firstGid ranges. */
    public fun tilesetFor(gid: Int): ImportedTilesetRef? {
        val id = TiledGid.tileId(gid)
        return tilesets.filter { it.firstGid <= id }.maxByOrNull { it.firstGid }
    }

    /** Local tile id inside its tileset (1-based, 0 = empty). */
    public fun localId(gid: Int): Int {
        val id = TiledGid.tileId(gid)
        if (id == 0) return 0
        val tileset = tilesetFor(gid) ?: return id
        return id - tileset.firstGid + 1
    }
}

public object TiledImporter {
    /** Parses Tiled JSON (.tmj / .json export). */
    public fun parseJson(text: String): ImportedTilemap {
        val root = parseJsonRoot(text, "Tiled")
        val tileWidth = root.int("tilewidth") ?: throw ImportException("Tiled map missing tilewidth")
        val tileHeight = root.int("tileheight") ?: throw ImportException("Tiled map missing tileheight")
        val layers = mutableListOf<CookedTileLayer>()
        val objects = mutableListOf<CookedMapObject>()
        collectJsonLayers(root.array("layers") ?: emptyList(), layers, objects)
        return ImportedTilemap(
            CookedTilemap(tileWidth, tileHeight, layers, objects),
            parseJsonTilesets(root, tileWidth, tileHeight),
            root.string("orientation") ?: "orthogonal",
            root.boolean("infinite") ?: false,
            parseJsonProperties(root),
        )
    }

    private fun parseJsonTilesets(
        root: JsonValue.JsonObject,
        tileWidth: Int,
        tileHeight: Int,
    ): List<ImportedTilesetRef> =
        (root.array("tilesets") ?: emptyList()).map { value ->
            val obj =
                value as? JsonValue.JsonObject
                    ?: throw ImportException("tileset entry is not an object")
            ImportedTilesetRef(
                firstGid = obj.int("firstgid") ?: 1,
                name = obj.string("name") ?: obj.string("source") ?: "tileset",
                tileWidth = obj.int("tilewidth") ?: tileWidth,
                tileHeight = obj.int("tileheight") ?: tileHeight,
                tileCount = obj.int("tilecount") ?: 0,
                columns = obj.int("columns") ?: 0,
                image = obj.string("image"),
            )
        }

    private fun collectJsonLayers(
        values: List<JsonValue>,
        layers: MutableList<CookedTileLayer>,
        objects: MutableList<CookedMapObject>,
    ) {
        var z = layers.size
        for (value in values) {
            val layer = value as? JsonValue.JsonObject ?: continue
            when (layer.string("type")) {
                "tilelayer" -> layers.add(parseJsonTileLayer(layer, z))
                "objectgroup" -> objects.addAll(parseJsonObjects(layer))
                "group" -> collectJsonLayers(layer.array("layers") ?: emptyList(), layers, objects)
            }
            z++
        }
    }

    private fun parseJsonTileLayer(
        layer: JsonValue.JsonObject,
        zOrder: Int,
    ): CookedTileLayer {
        val width = (layer.int("width") ?: 0).coerceIn(0, 65536)
        val height = (layer.int("height") ?: 0).coerceIn(0, 65536)
        val cells =
            when (val data = layer["data"]) {
                is JsonValue.JsonArray ->
                    IntArray(data.elements.size) { i ->
                        (data.elements[i] as? JsonValue.JsonNumber)?.intValue ?: 0
                    }
                is JsonValue.JsonString -> decodeBase64Cells(data.value, width * height)
                else -> {
                    // Infinite maps store chunks instead of a flat array.
                    val chunks = layer.array("chunks")
                    if (chunks != null) {
                        return parseJsonChunks(layer, chunks, zOrder)
                    }
                    IntArray(width * height)
                }
            }
        if (cells.size != width * height) {
            throw ImportException(
                "Tiled layer ${layer.string("name")} has ${cells.size} cells, expected ${width * height}",
            )
        }
        return CookedTileLayer(
            name = layer.string("name") ?: "layer",
            tilesetName = "",
            originX = layer.int("x") ?: 0,
            originY = layer.int("y") ?: 0,
            width = width,
            height = height,
            cells = cells,
            style =
                CookedLayerStyle(
                    parallaxX = (layer.double("parallaxx") ?: 1.0).toFloat(),
                    parallaxY = (layer.double("parallaxy") ?: 1.0).toFloat(),
                    opacity = (layer.double("opacity") ?: 1.0).toFloat(),
                    zOrder = zOrder,
                ),
            properties = parseJsonProperties(layer),
        )
    }

    private fun parseJsonChunks(
        layer: JsonValue.JsonObject,
        chunks: List<JsonValue>,
        zOrder: Int,
    ): CookedTileLayer {
        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var maxY = Int.MIN_VALUE
        val parsed = mutableListOf<Triple<Int, Int, Pair<IntArray, Int>>>()
        for (value in chunks) {
            val chunk = value as? JsonValue.JsonObject ?: continue
            val cx = chunk.int("x") ?: 0
            val cy = chunk.int("y") ?: 0
            val cw = chunk.int("width") ?: 0
            val ch = chunk.int("height") ?: 0
            val data =
                when (val raw = chunk["data"]) {
                    is JsonValue.JsonArray ->
                        IntArray(raw.elements.size) { i ->
                            (raw.elements[i] as? JsonValue.JsonNumber)?.intValue ?: 0
                        }
                    is JsonValue.JsonString -> decodeBase64Cells(raw.value, cw * ch)
                    else -> IntArray(cw * ch)
                }
            parsed.add(Triple(cx, cy, data to cw))
            minX = minOf(minX, cx)
            minY = minOf(minY, cy)
            maxX = maxOf(maxX, cx + cw)
            maxY = maxOf(maxY, cy + ch)
            if (ch == 0) continue
        }
        if (parsed.isEmpty()) {
            return CookedTileLayer(layer.string("name") ?: "layer", "", 0, 0, 0, 0, IntArray(0))
        }
        val width = maxX - minX
        val height = maxY - minY
        val cells = IntArray(width * height)
        for ((cx, cy, dataAndWidth) in parsed) {
            val (data, cw) = dataAndWidth
            for (i in data.indices) {
                val x = cx - minX + (i % cw)
                val y = cy - minY + (i / cw)
                if (x in 0 until width && y in 0 until height) {
                    cells[y * width + x] = data[i]
                }
            }
        }
        return CookedTileLayer(
            name = layer.string("name") ?: "layer",
            tilesetName = "",
            originX = minX,
            originY = minY,
            width = width,
            height = height,
            cells = cells,
            style =
                CookedLayerStyle(
                    parallaxX = (layer.double("parallaxx") ?: 1.0).toFloat(),
                    parallaxY = (layer.double("parallaxy") ?: 1.0).toFloat(),
                    opacity = (layer.double("opacity") ?: 1.0).toFloat(),
                    zOrder = zOrder,
                ),
            properties = parseJsonProperties(layer),
        )
    }

    private fun parseJsonObjects(layer: JsonValue.JsonObject): List<CookedMapObject> =
        (layer.array("objects") ?: emptyList()).mapNotNull { value ->
            val obj = value as? JsonValue.JsonObject ?: return@mapNotNull null
            CookedMapObject(
                name = obj.string("name") ?: "",
                type = obj.string("type") ?: obj.string("class") ?: "",
                x = (obj.double("x") ?: 0.0).toFloat(),
                y = (obj.double("y") ?: 0.0).toFloat(),
                width = (obj.double("width") ?: 0.0).toFloat(),
                height = (obj.double("height") ?: 0.0).toFloat(),
                properties = parseJsonProperties(obj),
            )
        }

    private fun parseJsonProperties(obj: JsonValue.JsonObject): Map<String, String> {
        val properties = linkedMapOf<String, String>()
        for (value in obj.array("properties") ?: emptyList()) {
            val property = value as? JsonValue.JsonObject ?: continue
            val name = property.string("name") ?: continue
            val raw = property["value"]
            properties[name] =
                when (raw) {
                    is JsonValue.JsonString -> raw.value
                    is JsonValue.JsonNumber -> raw.raw
                    is JsonValue.JsonBoolean -> raw.value.toString()
                    else -> ""
                }
        }
        return properties
    }

    /** Base64 little-endian uint32 cells (Tiled "base64" encoding). */
    public fun decodeBase64Cells(
        text: String,
        expectedCells: Int,
    ): IntArray {
        val bytes =
            try {
                Encodings.base64Decode(text.trim())
            } catch (e: Exception) {
                throw ImportException("invalid base64 tile data: ${e.message}")
            }
        if (bytes.size < expectedCells * 4) {
            throw ImportException("base64 tile data too short: ${bytes.size} bytes")
        }
        return IntArray(expectedCells) { i ->
            val o = i * 4
            (bytes[o].toInt() and 0xFF) or
                ((bytes[o + 1].toInt() and 0xFF) shl 8) or
                ((bytes[o + 2].toInt() and 0xFF) shl 16) or
                ((bytes[o + 3].toInt() and 0xFF) shl 24)
        }
    }

    /** Parses Tiled TMX (XML) with CSV or base64 layer data. */
    public fun parseTmx(text: String): ImportedTilemap {
        val root = XmlParser.parse(text)
        if (root.name != "map") throw ImportException("TMX root must be <map>, got <${root.name}>")
        val tileWidth =
            root.attribute("tilewidth")?.toIntOrNull()
                ?: throw ImportException("TMX missing tilewidth")
        val tileHeight =
            root.attribute("tileheight")?.toIntOrNull()
                ?: throw ImportException("TMX missing tileheight")
        val tilesets =
            root.childrenNamed("tileset").map { element ->
                ImportedTilesetRef(
                    firstGid = element.attribute("firstgid")?.toIntOrNull() ?: 1,
                    name = element.attribute("name") ?: element.attribute("source") ?: "tileset",
                    tileWidth = element.attribute("tilewidth")?.toIntOrNull() ?: tileWidth,
                    tileHeight = element.attribute("tileheight")?.toIntOrNull() ?: tileHeight,
                    tileCount = element.attribute("tilecount")?.toIntOrNull() ?: 0,
                    columns = element.attribute("columns")?.toIntOrNull() ?: 0,
                    image = element.child("image")?.attribute("source"),
                )
            }
        val layers = mutableListOf<CookedTileLayer>()
        val objects = mutableListOf<CookedMapObject>()
        var z = 0
        for (child in root.children) {
            when (child.name) {
                "layer" -> layers.add(parseTmxLayer(child, z))
                "objectgroup" -> objects.addAll(parseTmxObjects(child))
            }
            z++
        }
        return ImportedTilemap(
            CookedTilemap(tileWidth, tileHeight, layers, objects),
            tilesets,
            root.attribute("orientation") ?: "orthogonal",
            root.attribute("infinite") == "1",
            parseTmxProperties(root),
        )
    }

    private fun parseTmxLayer(
        element: XmlElement,
        zOrder: Int,
    ): CookedTileLayer {
        val width = (element.attribute("width")?.toIntOrNull() ?: 0).coerceIn(0, 65536)
        val height = (element.attribute("height")?.toIntOrNull() ?: 0).coerceIn(0, 65536)
        val data =
            element.child("data")
                ?: throw ImportException("TMX layer missing <data>")
        val cells =
            when (data.attribute("encoding")) {
                "csv" ->
                    data.text
                        .split(',')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .map {
                            it.toLongOrNull()?.toInt()
                                ?: throw ImportException("bad CSV tile value '$it'")
                        }.toIntArray()
                "base64" -> decodeBase64Cells(data.text.trim(), width * height)
                null ->
                    data
                        .childrenNamed("tile")
                        .map { it.attribute("gid")?.toLongOrNull()?.toInt() ?: 0 }
                        .toIntArray()
                else -> throw ImportException(
                    "unsupported TMX encoding ${data.attribute("encoding")}",
                )
            }
        if (cells.size != width * height) {
            throw ImportException("TMX layer cell count ${cells.size} != ${width * height}")
        }
        return CookedTileLayer(
            name = element.attribute("name") ?: "layer",
            tilesetName = "",
            originX = 0,
            originY = 0,
            width = width,
            height = height,
            cells = cells,
            style =
                CookedLayerStyle(
                    parallaxX = element.attribute("parallaxx")?.toFloatOrNull() ?: 1f,
                    parallaxY = element.attribute("parallaxy")?.toFloatOrNull() ?: 1f,
                    opacity = element.attribute("opacity")?.toFloatOrNull() ?: 1f,
                    zOrder = zOrder,
                ),
            properties = parseTmxProperties(element),
        )
    }

    private fun parseTmxObjects(element: XmlElement): List<CookedMapObject> =
        element.childrenNamed("object").map { obj ->
            CookedMapObject(
                name = obj.attribute("name") ?: "",
                type = obj.attribute("type") ?: obj.attribute("class") ?: "",
                x = obj.attribute("x")?.toFloatOrNull() ?: 0f,
                y = obj.attribute("y")?.toFloatOrNull() ?: 0f,
                width = obj.attribute("width")?.toFloatOrNull() ?: 0f,
                height = obj.attribute("height")?.toFloatOrNull() ?: 0f,
                properties = parseTmxProperties(obj),
            )
        }

    private fun parseTmxProperties(element: XmlElement): Map<String, String> {
        val properties = linkedMapOf<String, String>()
        val container = element.child("properties") ?: return properties
        for (property in container.childrenNamed("property")) {
            val name = property.attribute("name") ?: continue
            properties[name] = property.attribute("value") ?: property.text.trim()
        }
        return properties
    }
}

/** Aseprite sheet import: frames become atlas regions, tags become clips. */
public object AsepriteImporter {
    public fun parseJson(text: String): CookedAtlas {
        val root = parseJsonRoot(text, "Aseprite")
        val meta = root.obj("meta") ?: throw ImportException("Aseprite JSON missing meta")
        val size = meta.obj("size") ?: throw ImportException("Aseprite meta missing size")
        val pageWidth = size.int("w") ?: throw ImportException("Aseprite size missing w")
        val pageHeight = size.int("h") ?: throw ImportException("Aseprite size missing h")
        val (regions, durations) = parseFrames(root)
        val clips = parseTags(meta, regions, durations)
        return CookedAtlas(pageWidth, pageHeight, regions, clips)
    }

    private fun parseFrames(root: JsonValue.JsonObject): Pair<List<CookedAtlasRegion>, List<Float>> {
        val regions = mutableListOf<CookedAtlasRegion>()
        val durations = mutableListOf<Float>()

        fun addFrame(
            name: String,
            frame: JsonValue.JsonObject,
        ) {
            regions.add(regionFromAseprite(name, frame))
            durations.add((frame.double("duration") ?: 100.0).toFloat() / 1000f)
        }
        when (val frames = root["frames"]) {
            is JsonValue.JsonObject -> {
                for ((name, value) in frames.members.entries.sortedBy { it.key }) {
                    val frame = value as? JsonValue.JsonObject ?: continue
                    addFrame(name, frame)
                }
            }
            is JsonValue.JsonArray -> {
                for (value in frames.elements) {
                    val frame = value as? JsonValue.JsonObject ?: continue
                    addFrame(frame.string("filename") ?: "frame${regions.size}", frame)
                }
            }
            else -> throw ImportException("Aseprite JSON missing frames")
        }
        return regions to durations
    }

    private fun parseTags(
        meta: JsonValue.JsonObject,
        regions: List<CookedAtlasRegion>,
        durations: List<Float>,
    ): List<CookedAtlasClip> {
        val clips = mutableListOf<CookedAtlasClip>()
        for (value in meta.array("frameTags") ?: emptyList()) {
            val tag = value as? JsonValue.JsonObject ?: continue
            val from = tag.int("from") ?: 0
            val to = tag.int("to") ?: from
            val direction = tag.string("direction") ?: "forward"
            val indices =
                when (direction) {
                    "reverse" -> (to downTo from).toList()
                    "pingpong" -> (from..to).toList() + (to - 1 downTo from + 1).toList()
                    else -> (from..to).toList()
                }
            val valid = indices.filter { it in regions.indices }
            if (valid.isEmpty()) continue
            clips.add(
                CookedAtlasClip(
                    name = tag.string("name") ?: "clip",
                    frameRegions = valid.map { regions[it].name },
                    frameDurations = valid.map { durations[it] },
                    loopMode = if (direction == "pingpong") 2 else 1,
                ),
            )
        }
        if (clips.isEmpty() && regions.isNotEmpty()) {
            clips.add(
                CookedAtlasClip("default", regions.map { it.name }, durations.toList(), 1),
            )
        }
        return clips
    }

    private fun regionFromAseprite(
        name: String,
        frame: JsonValue.JsonObject,
    ): CookedAtlasRegion {
        val rect = frame.obj("frame") ?: throw ImportException("Aseprite frame $name missing rect")
        val source = frame.obj("sourceSize")
        val offset = frame.obj("spriteSourceSize")
        return CookedAtlasRegion(
            name = name,
            x = rect.int("x") ?: 0,
            y = rect.int("y") ?: 0,
            width = rect.int("w") ?: 0,
            height = rect.int("h") ?: 0,
            trimOffsetX = offset?.int("x") ?: 0,
            trimOffsetY = offset?.int("y") ?: 0,
            sourceWidth = source?.int("w") ?: (rect.int("w") ?: 0),
            sourceHeight = source?.int("h") ?: (rect.int("h") ?: 0),
        )
    }
}

/** TexturePacker JSON import (hash and array layouts). */
public object TexturePackerImporter {
    public fun parseJson(text: String): CookedAtlas {
        val root = parseJsonRoot(text, "TexturePacker")
        val meta = root.obj("meta")
        val size = meta?.obj("size")
        val pageWidth = size?.int("w") ?: 0
        val pageHeight = size?.int("h") ?: 0
        val regions = mutableListOf<CookedAtlasRegion>()
        when (val frames = root["frames"]) {
            is JsonValue.JsonObject -> {
                for ((name, value) in frames.members.entries.sortedBy { it.key }) {
                    val frame = value as? JsonValue.JsonObject ?: continue
                    regions.add(regionFromPacker(name, frame))
                }
            }
            is JsonValue.JsonArray -> {
                for (value in frames.elements) {
                    val frame = value as? JsonValue.JsonObject ?: continue
                    regions.add(
                        regionFromPacker(frame.string("filename") ?: "frame", frame),
                    )
                }
            }
            else -> throw ImportException("TexturePacker JSON missing frames")
        }
        val width =
            if (pageWidth > 0) pageWidth else regions.maxOfOrNull { it.x + it.width } ?: 0
        val height =
            if (pageHeight > 0) pageHeight else regions.maxOfOrNull { it.y + it.height } ?: 0
        return CookedAtlas(width, height, regions, emptyList())
    }

    private fun regionFromPacker(
        name: String,
        frame: JsonValue.JsonObject,
    ): CookedAtlasRegion {
        val rect = frame.obj("frame") ?: throw ImportException("TexturePacker frame $name missing rect")
        val source = frame.obj("sourceSize")
        val offset = frame.obj("spriteSourceSize")
        val pivot = frame.obj("pivot")
        return CookedAtlasRegion(
            name = name,
            x = rect.int("x") ?: 0,
            y = rect.int("y") ?: 0,
            width = rect.int("w") ?: 0,
            height = rect.int("h") ?: 0,
            trimOffsetX = offset?.int("x") ?: 0,
            trimOffsetY = offset?.int("y") ?: 0,
            sourceWidth = source?.int("w") ?: (rect.int("w") ?: 0),
            sourceHeight = source?.int("h") ?: (rect.int("h") ?: 0),
            pivotX = (pivot?.double("x") ?: 0.5).toFloat(),
            pivotY = (pivot?.double("y") ?: 0.5).toFloat(),
        )
    }
}

/**
 * LDtk level import: tile layers (gridTiles/autoLayerTiles), IntGrid
 * collision layers and entity instances become cooked layers/objects.
 */
public object LdtkImporter {
    public fun parseLevelJson(text: String): ImportedTilemap {
        val root = parseJsonRoot(text, "LDtk")
        val levels = root.array("levels")
        val level =
            if (levels != null) {
                levels.firstOrNull() as? JsonValue.JsonObject
                    ?: throw ImportException("LDtk project has no levels")
            } else {
                root
            }
        return parseLevel(level)
    }

    public fun parseLevel(level: JsonValue.JsonObject): ImportedTilemap {
        val layers = mutableListOf<CookedTileLayer>()
        val objects = mutableListOf<CookedMapObject>()
        var tileSize = 16
        val layerInstances = level.array("layerInstances") ?: emptyList()
        // LDtk lists layers top-first; reverse so zOrder paints bottom-first.
        for ((index, value) in layerInstances.reversed().withIndex()) {
            val layer = value as? JsonValue.JsonObject ?: continue
            tileSize = layer.int("__gridSize") ?: 16
            when (layer.string("__type")) {
                "Tiles", "AutoLayer" -> layers.add(parseTileLayer(layer, index))
                "IntGrid" -> layers.add(parseIntGridLayer(layer, index))
                "Entities" -> objects.addAll(parseEntities(layer))
            }
        }
        return ImportedTilemap(
            CookedTilemap(tileSize, tileSize, layers, objects),
            emptyList(),
            "orthogonal",
            false,
            mapOf("identifier" to (level.string("identifier") ?: "")),
        )
    }

    private class LayerDims(
        val identifier: String,
        val gridSize: Int,
        val width: Int,
        val height: Int,
        val style: CookedLayerStyle,
    )

    private fun dimsOf(
        layer: JsonValue.JsonObject,
        index: Int,
    ): LayerDims =
        LayerDims(
            identifier = layer.string("__identifier") ?: "layer$index",
            gridSize = (layer.int("__gridSize") ?: 16).coerceAtLeast(1),
            width = (layer.int("__cWid") ?: 0).coerceIn(0, 65536),
            height = (layer.int("__cHei") ?: 0).coerceIn(0, 65536),
            style =
                CookedLayerStyle(
                    opacity = (layer.double("__opacity") ?: 1.0).toFloat(),
                    zOrder = index,
                ),
        )

    private fun parseTileLayer(
        layer: JsonValue.JsonObject,
        index: Int,
    ): CookedTileLayer {
        val dims = dimsOf(layer, index)
        val cells = IntArray(dims.width * dims.height)
        val tiles = layer.array("gridTiles") ?: layer.array("autoLayerTiles") ?: emptyList()
        for (tileValue in tiles) {
            val tile = tileValue as? JsonValue.JsonObject ?: continue
            val px = tile.array("px") ?: continue
            val tx = ((px.getOrNull(0) as? JsonValue.JsonNumber)?.intValue ?: 0) / dims.gridSize
            val ty = ((px.getOrNull(1) as? JsonValue.JsonNumber)?.intValue ?: 0) / dims.gridSize
            var gid = (tile.int("t") ?: 0) + 1
            val flip = tile.int("f") ?: 0
            if (flip and 1 != 0) gid = gid or TiledGid.FLIP_HORIZONTAL
            if (flip and 2 != 0) gid = gid or TiledGid.FLIP_VERTICAL
            if (tx in 0 until dims.width && ty in 0 until dims.height) {
                cells[ty * dims.width + tx] = gid
            }
        }
        return CookedTileLayer(
            dims.identifier,
            layer.string("__tilesetRelPath") ?: "",
            0,
            0,
            dims.width,
            dims.height,
            cells,
            style = dims.style,
        )
    }

    private fun parseIntGridLayer(
        layer: JsonValue.JsonObject,
        index: Int,
    ): CookedTileLayer {
        val dims = dimsOf(layer, index)
        val csv = layer.array("intGridCsv") ?: emptyList()
        val cells =
            IntArray(dims.width * dims.height) { i ->
                (csv.getOrNull(i) as? JsonValue.JsonNumber)?.intValue ?: 0
            }
        return CookedTileLayer(
            dims.identifier,
            "",
            0,
            0,
            dims.width,
            dims.height,
            cells,
            style = dims.style,
            properties = mapOf("intgrid" to "true"),
        )
    }

    private fun parseEntities(layer: JsonValue.JsonObject): List<CookedMapObject> {
        val objects = mutableListOf<CookedMapObject>()
        for (entityValue in layer.array("entityInstances") ?: emptyList()) {
            val entity = entityValue as? JsonValue.JsonObject ?: continue
            val px = entity.array("px") ?: emptyList()
            val properties = linkedMapOf<String, String>()
            for (fieldValue in entity.array("fieldInstances") ?: emptyList()) {
                val field = fieldValue as? JsonValue.JsonObject ?: continue
                val name = field.string("__identifier") ?: continue
                properties[name] = field["__value"]?.let { jsonScalar(it) } ?: ""
            }
            objects.add(
                CookedMapObject(
                    name = entity.string("__identifier") ?: "entity",
                    type = entity.string("__identifier") ?: "",
                    x = pxNumber(px, 0),
                    y = pxNumber(px, 1),
                    width = (entity.double("width") ?: 0.0).toFloat(),
                    height = (entity.double("height") ?: 0.0).toFloat(),
                    properties = properties,
                ),
            )
        }
        return objects
    }

    private fun pxNumber(
        px: List<JsonValue>,
        index: Int,
    ): Float = ((px.getOrNull(index) as? JsonValue.JsonNumber)?.doubleValue ?: 0.0).toFloat()

    private fun jsonScalar(value: JsonValue): String =
        when (value) {
            is JsonValue.JsonString -> value.value
            is JsonValue.JsonNumber -> value.raw
            is JsonValue.JsonBoolean -> value.value.toString()
            else -> ""
        }
}

private fun List<Int>.toIntArray(): IntArray = IntArray(size) { this[it] }

private fun parseJsonRoot(
    text: String,
    format: String,
): JsonValue.JsonObject =
    try {
        Json.parseObject(text)
    } catch (e: Exception) {
        throw ImportException("invalid $format JSON: ${e.message}")
    }
