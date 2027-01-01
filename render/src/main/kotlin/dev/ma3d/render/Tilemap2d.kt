package dev.ma3d.render

import dev.ma3d.math.Vec2
import kotlin.math.abs
import kotlin.math.floor

/*
 * Tilemaps: sparse chunked layers, autotiling, per-tile collision shapes,
 * grid raycasts and flood fill. Layers are unbounded (negative coordinates
 * included); storage is 16x16 chunks allocated on first write, so a huge
 * mostly-empty world costs only its painted chunks. All queries are pure
 * functions of layer contents — deterministic and replay-safe.
 */

/** Tile identity. 0 is always empty; tileset-local ids start at 1. */
public data class TileId(
    public val value: Int,
) {
    init {
        require(value >= 0) { "TileId must be >= 0" }
    }

    public val isEmpty: Boolean get() = value == 0

    public companion object {
        public val EMPTY: TileId = TileId(0)
    }
}

/** Integer tile coordinate. */
public data class TileCoord(
    public val x: Int,
    public val y: Int,
) {
    public operator fun plus(other: TileCoord): TileCoord = TileCoord(x + other.x, y + other.y)

    public operator fun minus(other: TileCoord): TileCoord = TileCoord(x - other.x, y - other.y)

    public fun neighbors4(): List<TileCoord> =
        listOf(
            TileCoord(x, y - 1),
            TileCoord(x + 1, y),
            TileCoord(x, y + 1),
            TileCoord(x - 1, y),
        )

    public fun neighbors8(): List<TileCoord> =
        listOf(
            TileCoord(x - 1, y - 1),
            TileCoord(x, y - 1),
            TileCoord(x + 1, y - 1),
            TileCoord(x - 1, y),
            TileCoord(x + 1, y),
            TileCoord(x - 1, y + 1),
            TileCoord(x, y + 1),
            TileCoord(x + 1, y + 1),
        )
}

/** Collision shape of one tile, in tile-local units (0..1). */
public sealed interface TileCollision {
    public data object None : TileCollision

    public data object Full : TileCollision

    /** Axis-aligned sub-rectangle, e.g. a half-height platform. */
    public data class Box(
        public val rect: RectF,
    ) : TileCollision

    /** One-way platform: solid only when landing from above. */
    public data class OneWay(
        public val top: Float = 0f,
    ) : TileCollision

    /** Right triangle; [corner] is the filled right-angle corner. */
    public data class Slope(
        public val corner: SlopeCorner,
    ) : TileCollision
}

public enum class SlopeCorner { BOTTOM_LEFT, BOTTOM_RIGHT, TOP_LEFT, TOP_RIGHT }

/** Static per-tile metadata from the tileset. */
public data class TileDef(
    public val id: TileId,
    public val name: String = "",
    public val collision: TileCollision = TileCollision.None,
    public val group: Int = 0,
    public val properties: Map<String, String> = emptyMap(),
)

/**
 * A tileset: uniform grid sliced from one texture, plus tile definitions.
 * [regionFor] maps a tile id to its atlas region (row-major from id 1).
 */
public class Tileset(
    public val name: String,
    public val texture: TextureId,
    public val textureWidth: Int,
    public val textureHeight: Int,
    public val tileWidth: Int,
    public val tileHeight: Int,
    public val margin: Int = 0,
    public val spacing: Int = 0,
    definitions: List<TileDef> = emptyList(),
) {
    init {
        require(tileWidth > 0 && tileHeight > 0) { "tile size must be positive" }
        require(textureWidth > 0 && textureHeight > 0) { "texture size must be positive" }
    }

    private val defs: Map<Int, TileDef> = definitions.associateBy { it.id.value }

    public val columns: Int
        get() = (textureWidth - margin * 2 + spacing) / (tileWidth + spacing)
    public val rows: Int
        get() = (textureHeight - margin * 2 + spacing) / (tileHeight + spacing)
    public val tileCount: Int get() = columns * rows

    public fun definition(id: TileId): TileDef = defs[id.value] ?: TileDef(id)

    public fun regionFor(id: TileId): SpriteRegion? {
        if (id.isEmpty || id.value > tileCount) return null
        val index = id.value - 1
        val col = index % columns
        val row = index / columns
        val rect =
            RectI(
                margin + col * (tileWidth + spacing),
                margin + row * (tileHeight + spacing),
                tileWidth,
                tileHeight,
            )
        return SpriteRegion(texture, rect, textureWidth, textureHeight)
    }
}

/**
 * One sparse tile layer. Chunks of [CHUNK_SIZE]x[CHUNK_SIZE] live in a hash
 * map keyed by chunk coordinate; reads outside painted chunks return
 * [TileId.EMPTY]. [version] increments on every mutation so renderers and
 * collision caches can invalidate cheaply.
 */
public class TileLayer(
    public val name: String,
    public val tileset: Tileset,
    public val tileSize: Vec2 = Vec2(tileset.tileWidth.toFloat(), tileset.tileHeight.toFloat()),
    public val parallax: Vec2 = Vec2.ONE,
    public val opacity: Float = 1f,
    public val visible: Boolean = true,
    public val zOrder: Int = 0,
) {
    private val chunks: HashMap<Long, IntArray> = hashMapOf()

    public var version: Long = 0L
        private set

    public val chunkCount: Int get() = chunks.size

    public fun tileAt(
        x: Int,
        y: Int,
    ): TileId {
        val chunk = chunks[chunkKey(chunkOf(x), chunkOf(y))] ?: return TileId.EMPTY
        return TileId(chunk[localIndex(x, y)])
    }

    public fun tileAt(coord: TileCoord): TileId = tileAt(coord.x, coord.y)

    public fun setTile(
        x: Int,
        y: Int,
        tile: TileId,
    ) {
        val key = chunkKey(chunkOf(x), chunkOf(y))
        val chunk = chunks.getOrPut(key) { IntArray(CHUNK_SIZE * CHUNK_SIZE) }
        val index = localIndex(x, y)
        if (chunk[index] != tile.value) {
            chunk[index] = tile.value
            version++
            if (tile.isEmpty && chunk.all { it == 0 }) chunks.remove(key)
        }
    }

    public fun setTile(
        coord: TileCoord,
        tile: TileId,
    ): Unit = setTile(coord.x, coord.y, tile)

    public fun fillRect(
        rect: RectI,
        tile: TileId,
    ) {
        for (y in rect.y until rect.bottom) {
            for (x in rect.x until rect.right) setTile(x, y, tile)
        }
    }

    public fun clear() {
        if (chunks.isNotEmpty()) {
            chunks.clear()
            version++
        }
    }

    /** Painted bounds, or null when the layer is empty. */
    public fun bounds(): RectI? {
        if (chunks.isEmpty()) return null
        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var maxY = Int.MIN_VALUE
        for ((key, chunk) in chunks) {
            val cx = (key shr 32).toInt() * CHUNK_SIZE
            val cy = key.toInt() * CHUNK_SIZE
            for (i in chunk.indices) {
                if (chunk[i] == 0) continue
                val x = cx + (i % CHUNK_SIZE)
                val y = cy + (i / CHUNK_SIZE)
                minX = minOf(minX, x)
                minY = minOf(minY, y)
                maxX = maxOf(maxX, x)
                maxY = maxOf(maxY, y)
            }
        }
        return RectI(minX, minY, maxX - minX + 1, maxY - minY + 1)
    }

    public fun countNonEmpty(): Int = chunks.values.sumOf { chunk -> chunk.count { it != 0 } }

    /** All painted cells in deterministic (y, x) order. */
    public fun paintedCells(): List<Pair<TileCoord, TileId>> {
        val result = mutableListOf<Pair<TileCoord, TileId>>()
        for ((key, chunk) in chunks) {
            val cx = (key shr 32).toInt() * CHUNK_SIZE
            val cy = key.toInt() * CHUNK_SIZE
            for (i in chunk.indices) {
                if (chunk[i] != 0) {
                    result.add(
                        TileCoord(cx + (i % CHUNK_SIZE), cy + (i / CHUNK_SIZE)) to TileId(chunk[i]),
                    )
                }
            }
        }
        return result.sortedWith(compareBy({ it.first.y }, { it.first.x }))
    }

    /** World position of a tile's top-left corner. */
    public fun tileToWorld(coord: TileCoord): Vec2 = Vec2(coord.x * tileSize.x, coord.y * tileSize.y)

    /** Tile containing a world position (floor semantics, negatives included). */
    public fun worldToTile(world: Vec2): TileCoord =
        TileCoord(
            floor(world.x / tileSize.x).toInt(),
            floor(world.y / tileSize.y).toInt(),
        )

    public fun tileWorldRect(coord: TileCoord): RectF {
        val origin = tileToWorld(coord)
        return RectF(origin.x, origin.y, tileSize.x, tileSize.y)
    }

    /**
     * Emits sprite draws for tiles intersecting [view] (world space, before
     * parallax). Parallax shifts the sampled area: a layer with parallax
     * 0.5 scrolls half as fast as the camera.
     */
    public fun emitDraws(
        view: RectF,
        cameraPosition: Vec2,
        builder: SpriteBatchBuilder,
        layer: Int = zOrder,
    ): Int {
        if (!visible || opacity <= 0f) return 0
        val offset =
            Vec2(
                cameraPosition.x * (1f - parallax.x),
                cameraPosition.y * (1f - parallax.y),
            )
        val sampled = view.translated(-offset)
        val minTile = worldToTile(Vec2(sampled.left, sampled.top))
        val maxTile = worldToTile(Vec2(sampled.right, sampled.bottom))
        var emitted = 0
        for (y in minTile.y..maxTile.y) {
            for (x in minTile.x..maxTile.x) {
                val tile = tileAt(x, y)
                if (tile.isEmpty) continue
                val region = tileset.regionFor(tile) ?: continue
                val origin = tileToWorld(TileCoord(x, y)) + offset
                builder.draw(
                    SpriteDraw(
                        region = region,
                        position = origin,
                        size = tileSize,
                        pivot = Vec2.ZERO,
                        tint = Color(1f, 1f, 1f, opacity),
                        layer = layer,
                    ),
                )
                emitted++
            }
        }
        return emitted
    }

    public companion object {
        public const val CHUNK_SIZE: Int = 16

        internal fun chunkOf(cell: Int): Int = Math.floorDiv(cell, CHUNK_SIZE)

        internal fun localIndex(
            x: Int,
            y: Int,
        ): Int {
            val lx = Math.floorMod(x, CHUNK_SIZE)
            val ly = Math.floorMod(y, CHUNK_SIZE)
            return ly * CHUNK_SIZE + lx
        }

        internal fun chunkKey(
            cx: Int,
            cy: Int,
        ): Long = (cx.toLong() shl 32) or (cy.toLong() and 0xFFFFFFFFL)
    }
}

/**
 * Autotiling rules. A cell's 8-neighbor mask (bit order NW,N,NE,W,E,SW,S,SE)
 * maps to a variant index. [blob47] is the classic reduced blob set: corner
 * bits only count when both adjacent edge bits are set, yielding exactly 47
 * distinct variants. [wang16] uses the 4 edge bits (16 variants).
 */
public object Autotiler {
    public fun neighborMask(
        layer: TileLayer,
        coord: TileCoord,
        group: Int,
    ): Int {
        val offsets =
            listOf(
                TileCoord(-1, -1),
                TileCoord(0, -1),
                TileCoord(1, -1),
                TileCoord(-1, 0),
                TileCoord(1, 0),
                TileCoord(-1, 1),
                TileCoord(0, 1),
                TileCoord(1, 1),
            )
        var mask = 0
        for ((bit, offset) in offsets.withIndex()) {
            val neighbor = layer.tileAt(coord + offset)
            if (!neighbor.isEmpty && layer.tileset.definition(neighbor).group == group) {
                mask = mask or (1 shl bit)
            }
        }
        return mask
    }

    /** Reduces an 8-bit mask to its blob-canonical form. */
    public fun blobReduce(mask: Int): Int {
        val n = mask and 0b0000_0010
        val w = mask and 0b0000_1000
        val e = mask and 0b0001_0000
        val s = mask and 0b0100_0000
        var reduced = n or w or e or s
        if (n != 0 && w != 0) reduced = reduced or (mask and 0b0000_0001)
        if (n != 0 && e != 0) reduced = reduced or (mask and 0b0000_0100)
        if (s != 0 && w != 0) reduced = reduced or (mask and 0b0010_0000)
        if (s != 0 && e != 0) reduced = reduced or (mask and 0b1000_0000)
        return reduced
    }

    /** All 47 canonical blob masks, ascending; index = variant id. */
    public val blob47Masks: List<Int> =
        (0..255).map { blobReduce(it) }.distinct().sorted()

    public fun blob47Variant(mask: Int): Int = blob47Masks.indexOf(blobReduce(mask))

    /** Wang 4-edge variant: bits N=1, E=2, S=4, W=8. */
    public fun wang16Variant(mask: Int): Int {
        var variant = 0
        if (mask and 0b0000_0010 != 0) variant = variant or 1
        if (mask and 0b0001_0000 != 0) variant = variant or 2
        if (mask and 0b0100_0000 != 0) variant = variant or 4
        if (mask and 0b0000_1000 != 0) variant = variant or 8
        return variant
    }

    /**
     * Rewrites every cell of [group] in [rect] to `baseTile + variant`,
     * where variant comes from the blob-47 table. Painting logic tiles and
     * autotiling them is the standard editor workflow.
     */
    public fun applyBlob47(
        layer: TileLayer,
        rect: RectI,
        group: Int,
        baseTile: TileId,
    ): Int {
        // Snapshot first: rewriting in place would corrupt neighbor masks.
        val masks = HashMap<TileCoord, Int>()
        for (y in rect.y until rect.bottom) {
            for (x in rect.x until rect.right) {
                val coord = TileCoord(x, y)
                val tile = layer.tileAt(coord)
                if (!tile.isEmpty && layer.tileset.definition(tile).group == group) {
                    masks[coord] = neighborMask(layer, coord, group)
                }
            }
        }
        for ((coord, mask) in masks) {
            layer.setTile(coord, TileId(baseTile.value + blob47Variant(mask)))
        }
        return masks.size
    }
}

/** Result of a grid raycast (Amanatides & Woo DDA). */
public data class TileRayHit(
    public val coord: TileCoord,
    public val tile: TileId,
    public val distance: Float,
    public val normal: Vec2,
    public val point: Vec2,
)

/** Collision and spatial queries against a [TileLayer]. */
public object TileCollisionQueries {
    /** World-space solid rects overlapping [area] (Full/Box shapes only). */
    public fun solidRects(
        layer: TileLayer,
        area: RectF,
    ): List<RectF> {
        val minTile = layer.worldToTile(Vec2(area.left, area.top))
        val maxTile = layer.worldToTile(Vec2(area.right, area.bottom))
        val result = mutableListOf<RectF>()
        for (y in minTile.y..maxTile.y) {
            for (x in minTile.x..maxTile.x) {
                val coord = TileCoord(x, y)
                val tile = layer.tileAt(coord)
                if (tile.isEmpty) continue
                val rect = solidRectOf(layer, coord, tile) ?: continue
                if (rect.intersects(area)) result.add(rect)
            }
        }
        return result
    }

    public fun solidRectOf(
        layer: TileLayer,
        coord: TileCoord,
        tile: TileId,
    ): RectF? {
        val origin = layer.tileToWorld(coord)
        return when (val shape = layer.tileset.definition(tile).collision) {
            is TileCollision.None -> null
            is TileCollision.Full ->
                RectF(origin.x, origin.y, layer.tileSize.x, layer.tileSize.y)
            is TileCollision.Box ->
                RectF(
                    origin.x + shape.rect.x * layer.tileSize.x,
                    origin.y + shape.rect.y * layer.tileSize.y,
                    shape.rect.width * layer.tileSize.x,
                    shape.rect.height * layer.tileSize.y,
                )
            is TileCollision.OneWay -> null
            is TileCollision.Slope -> null
        }
    }

    /** True when [point] is inside any solid shape (slopes included). */
    public fun isSolidAt(
        layer: TileLayer,
        point: Vec2,
    ): Boolean {
        val coord = layer.worldToTile(point)
        val tile = layer.tileAt(coord)
        if (tile.isEmpty) return false
        val origin = layer.tileToWorld(coord)
        val local =
            Vec2(
                (point.x - origin.x) / layer.tileSize.x,
                (point.y - origin.y) / layer.tileSize.y,
            )
        return when (val shape = layer.tileset.definition(tile).collision) {
            is TileCollision.None -> false
            is TileCollision.Full -> true
            is TileCollision.Box -> shape.rect.contains(local)
            is TileCollision.OneWay -> false
            is TileCollision.Slope -> slopeContains(shape.corner, local)
        }
    }

    public fun slopeContains(
        corner: SlopeCorner,
        local: Vec2,
    ): Boolean =
        when (corner) {
            SlopeCorner.BOTTOM_LEFT -> local.y >= local.x
            SlopeCorner.BOTTOM_RIGHT -> local.y >= 1f - local.x
            SlopeCorner.TOP_LEFT -> local.y <= 1f - local.x
            SlopeCorner.TOP_RIGHT -> local.y <= local.x
        }

    /** Surface height (world Y) of a slope tile at world X, for grounding. */
    public fun slopeSurfaceY(
        layer: TileLayer,
        coord: TileCoord,
        worldX: Float,
    ): Float? {
        val tile = layer.tileAt(coord)
        val shape = layer.tileset.definition(tile).collision
        if (shape !is TileCollision.Slope) return null
        val origin = layer.tileToWorld(coord)
        val localX = ((worldX - origin.x) / layer.tileSize.x).coerceIn(0f, 1f)
        val localY =
            when (shape.corner) {
                SlopeCorner.BOTTOM_LEFT -> localX
                SlopeCorner.BOTTOM_RIGHT -> 1f - localX
                SlopeCorner.TOP_LEFT -> 1f - localX
                SlopeCorner.TOP_RIGHT -> localX
            }
        return origin.y + localY * layer.tileSize.y
    }

    /**
     * Moves an AABB by [delta], resolving axis-by-axis against solid rects.
     * Returns the resolved position and which sides collided. One-way
     * platforms collide only when falling onto them from above.
     */
    public fun moveAndCollide(
        layer: TileLayer,
        box: RectF,
        delta: Vec2,
    ): MoveResult {
        var current = box
        var hitLeft = false
        var hitRight = false
        var hitTop = false
        var hitBottom = false
        // X axis, swept: clamp against the nearest wall face crossed.
        if (delta.x != 0f) {
            val swept = current.union(current.translated(Vec2(delta.x, 0f)))
            var targetX = current.x + delta.x
            for (solid in solidRects(layer, swept)) {
                if (solid.bottom <= current.top || solid.top >= current.bottom) continue
                if (delta.x > 0f) {
                    if (solid.left >= current.right - EPS && solid.left - current.width < targetX) {
                        targetX = solid.left - current.width
                        hitRight = true
                    }
                } else {
                    if (solid.right <= current.left + EPS && solid.right > targetX) {
                        targetX = solid.right
                        hitLeft = true
                    }
                }
            }
            current = RectF(targetX, current.y, current.width, current.height)
        }
        // Y axis, swept the same way.
        if (delta.y != 0f) {
            val previousBottom = current.bottom
            val swept = current.union(current.translated(Vec2(0f, delta.y)))
            var targetY = current.y + delta.y
            for (solid in solidRects(layer, swept)) {
                if (solid.right <= current.left || solid.left >= current.right) continue
                if (delta.y > 0f) {
                    if (solid.top >= current.bottom - EPS && solid.top - current.height < targetY) {
                        targetY = solid.top - current.height
                        hitBottom = true
                    }
                } else {
                    if (solid.bottom <= current.top + EPS && solid.bottom > targetY) {
                        targetY = solid.bottom
                        hitTop = true
                    }
                }
            }
            current = RectF(current.x, targetY, current.width, current.height)
            if (delta.y > 0f && !hitBottom) {
                val landed = landOnOneWay(layer, current, previousBottom)
                if (landed != null) {
                    current = landed
                    hitBottom = true
                }
            }
        }
        return MoveResult(current, hitLeft, hitRight, hitTop, hitBottom)
    }

    private const val EPS: Float = 0.001f

    private fun landOnOneWay(
        layer: TileLayer,
        box: RectF,
        previousBottom: Float,
    ): RectF? {
        val minTile = layer.worldToTile(Vec2(box.left, box.top))
        val maxTile = layer.worldToTile(Vec2(box.right, box.bottom))
        var best: Float? = null
        for (y in minTile.y..maxTile.y) {
            for (x in minTile.x..maxTile.x) {
                val coord = TileCoord(x, y)
                val shape = layer.tileset.definition(layer.tileAt(coord)).collision
                if (shape !is TileCollision.OneWay) continue
                val surfaceY = layer.tileToWorld(coord).y + shape.top * layer.tileSize.y
                if (previousBottom <= surfaceY + 0.001f && box.bottom >= surfaceY) {
                    if (best == null || surfaceY < best) best = surfaceY
                }
            }
        }
        val surface = best ?: return null
        return RectF(box.x, surface - box.height, box.width, box.height)
    }

    /** DDA raycast against tiles whose collision is not [TileCollision.None]. */
    public fun raycast(
        layer: TileLayer,
        origin: Vec2,
        direction: Vec2,
        maxDistance: Float,
    ): TileRayHit? {
        require(direction.lengthSquared() > 0f) { "ray direction must be non-zero" }
        require(maxDistance > 0f) { "maxDistance must be positive" }
        val dir = direction.normalized()
        var coord = layer.worldToTile(origin)
        val stepX = if (dir.x > 0f) 1 else -1
        val stepY = if (dir.y > 0f) 1 else -1
        val deltaX = if (dir.x == 0f) Float.POSITIVE_INFINITY else abs(layer.tileSize.x / dir.x)
        val deltaY = if (dir.y == 0f) Float.POSITIVE_INFINITY else abs(layer.tileSize.y / dir.y)
        val tileOrigin = layer.tileToWorld(coord)
        var sideX =
            if (dir.x == 0f) {
                Float.POSITIVE_INFINITY
            } else if (dir.x > 0f) {
                (tileOrigin.x + layer.tileSize.x - origin.x) / dir.x
            } else {
                (origin.x - tileOrigin.x) / -dir.x
            }
        var sideY =
            if (dir.y == 0f) {
                Float.POSITIVE_INFINITY
            } else if (dir.y > 0f) {
                (tileOrigin.y + layer.tileSize.y - origin.y) / dir.y
            } else {
                (origin.y - tileOrigin.y) / -dir.y
            }
        var distance = 0f
        var normal = Vec2.ZERO
        while (distance <= maxDistance) {
            val tile = layer.tileAt(coord)
            if (!tile.isEmpty &&
                layer.tileset.definition(tile).collision !is TileCollision.None &&
                distance > 0f
            ) {
                return TileRayHit(coord, tile, distance, normal, origin + dir * distance)
            }
            if (sideX < sideY) {
                distance = sideX
                sideX += deltaX
                coord = TileCoord(coord.x + stepX, coord.y)
                normal = Vec2(-stepX.toFloat(), 0f)
            } else {
                distance = sideY
                sideY += deltaY
                coord = TileCoord(coord.x, coord.y + stepY)
                normal = Vec2(0f, -stepY.toFloat())
            }
        }
        return null
    }

    /** Flood fill of connected cells sharing the start cell's tile. */
    public fun floodRegion(
        layer: TileLayer,
        start: TileCoord,
        maxCells: Int = 100_000,
    ): Set<TileCoord> {
        val target = layer.tileAt(start)
        val visited = linkedSetOf(start)
        val queue = ArrayDeque<TileCoord>()
        queue.add(start)
        while (queue.isNotEmpty() && visited.size < maxCells) {
            val current = queue.removeFirst()
            for (neighbor in current.neighbors4()) {
                if (neighbor !in visited && layer.tileAt(neighbor) == target) {
                    visited.add(neighbor)
                    queue.add(neighbor)
                }
            }
        }
        return visited
    }

    /** Replaces the connected region at [start] with [replacement]. */
    public fun floodFill(
        layer: TileLayer,
        start: TileCoord,
        replacement: TileId,
    ): Int {
        if (layer.tileAt(start) == replacement) return 0
        val region = floodRegion(layer, start)
        for (coord in region) layer.setTile(coord, replacement)
        return region.size
    }
}

/** Outcome of [TileCollisionQueries.moveAndCollide]. */
public data class MoveResult(
    public val box: RectF,
    public val hitLeft: Boolean,
    public val hitRight: Boolean,
    public val hitTop: Boolean,
    public val hitBottom: Boolean,
) {
    public val collided: Boolean get() = hitLeft || hitRight || hitTop || hitBottom
}

/** A multi-layer tilemap: ordered layers sharing one tile size. */
public class Tilemap(
    public val name: String,
    public val tileSize: Vec2,
    layers: List<TileLayer> = emptyList(),
) {
    private val mutableLayers: MutableList<TileLayer> = layers.toMutableList()

    public val layers: List<TileLayer> get() = mutableLayers.toList()

    public fun addLayer(layer: TileLayer): TileLayer {
        require(mutableLayers.none { it.name == layer.name }) { "duplicate layer ${layer.name}" }
        mutableLayers.add(layer)
        return layer
    }

    public fun layer(name: String): TileLayer? = mutableLayers.firstOrNull { it.name == name }

    /** Emits all visible layers back-to-front into [builder]. */
    public fun emitDraws(
        view: RectF,
        cameraPosition: Vec2,
        builder: SpriteBatchBuilder,
    ): Int =
        mutableLayers
            .sortedBy { it.zOrder }
            .sumOf { it.emitDraws(view, cameraPosition, builder) }

    /** First solid hit across layers, nearest wins. */
    public fun raycast(
        origin: Vec2,
        direction: Vec2,
        maxDistance: Float,
    ): TileRayHit? =
        mutableLayers
            .mapNotNull { TileCollisionQueries.raycast(it, origin, direction, maxDistance) }
            .minByOrNull { it.distance }
}
