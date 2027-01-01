package dev.ma3d.sample.puzzle

import dev.ma3d.math.Vec2
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * 2D presentation for the flagship puzzle game: tilemaps with autotiling,
 * sprite atlas + animation clips, parallax, a follow camera, and tile
 * lighting with occlusion — all as a deterministic draw list.
 *
 * Why this lives in the sample: the engine has no tilemap/sprite/2D-light
 * API yet (render is mesh/PBR oriented; the Rotlang host draw list is
 * rect/circle/text/sprite-name). Per the wave-5 rule, the missing API is
 * documented in the lane report and resolved here as a model: every frame
 * becomes an ordered [DrawCommand2d] list that a GPU backend can render
 * and headless tests can assert on, exactly like the Rotlang draw list.
 *
 * Coordinates: world units are tiles (1 unit = 1 tile, y up, matching
 * [PuzzleLevel]); screen units are pixels (y down). [Camera2d] converts.
 * Nothing here reads a wall clock: animation and flicker are functions of
 * the tick, so a replay renders identically.
 */

/** One drawing instruction, layer-ordered by the renderer. */
public sealed interface DrawCommand2d {
    public val layer: Int

    public data class Rect(
        public val x: Float,
        public val y: Float,
        public val width: Float,
        public val height: Float,
        public val color: String,
        override val layer: Int,
    ) : DrawCommand2d

    public data class Sprite(
        public val name: String,
        public val x: Float,
        public val y: Float,
        public val width: Float,
        public val height: Float,
        public val flipX: Boolean,
        public val tint: String,
        override val layer: Int,
    ) : DrawCommand2d

    public data class Text(
        public val x: Float,
        public val y: Float,
        public val text: String,
        public val size: Float,
        public val color: String,
        override val layer: Int,
    ) : DrawCommand2d

    public data class Circle(
        public val x: Float,
        public val y: Float,
        public val radius: Float,
        public val color: String,
        override val layer: Int,
    ) : DrawCommand2d
}

/** A named rectangle inside a sprite atlas texture. */
public data class AtlasRegion(
    public val name: String,
    public val u: Int,
    public val v: Int,
    public val width: Int,
    public val height: Int,
)

/**
 * Sprite atlas model: regions by name plus animation clips. The sample
 * ships no textures; region coordinates are the contract a real atlas
 * baker would produce, and tests pin them.
 */
public class SpriteAtlas(
    public val textureName: String,
    regions: List<AtlasRegion>,
    clips: List<AnimationClip>,
) {
    private val regionsByName: Map<String, AtlasRegion> = regions.associateBy { it.name }
    private val clipsByName: Map<String, AnimationClip> = clips.associateBy { it.name }

    public fun region(name: String): AtlasRegion? = regionsByName[name]

    public fun clip(name: String): AnimationClip? = clipsByName[name]

    public fun regionNames(): List<String> = regionsByName.keys.sorted()

    /** Sprite name a clip shows at [tick] (frame names are region names). */
    public fun frameAt(
        clipName: String,
        tick: Long,
    ): String = clipsByName[clipName]?.frameAt(tick) ?: clipName

    public companion object {
        /** The flagship atlas: tiles, hero, pickups, props, particles. */
        public fun flagship(): SpriteAtlas {
            val names =
                listOf(
                    "tile-solid",
                    "tile-solid-top",
                    "tile-door",
                    "tile-door-open",
                    "tile-bridge",
                    "tile-spikes",
                    "tile-background",
                    "hero-idle-0",
                    "hero-idle-1",
                    "hero-run-0",
                    "hero-run-1",
                    "hero-run-2",
                    "hero-run-3",
                    "hero-jump",
                    "hero-fall",
                    "key",
                    "star",
                    "switch-off",
                    "switch-on",
                    "crate",
                    "checkpoint-off",
                    "checkpoint-on",
                    "goal",
                    "goal-glow",
                    "platform",
                    "torch",
                    "particle-star",
                    "particle-dust",
                )
            val regions =
                names.mapIndexed { index, name ->
                    AtlasRegion(
                        name = name,
                        u = (index % 8) * 32,
                        v = (index / 8) * 32,
                        width = 32,
                        height = 32,
                    )
                }
            val clips =
                listOf(
                    AnimationClip(
                        "hero-idle",
                        listOf("hero-idle-0", "hero-idle-1"),
                        ticksPerFrame = 24,
                    ),
                    AnimationClip(
                        "hero-run",
                        listOf("hero-run-0", "hero-run-1", "hero-run-2", "hero-run-3"),
                        ticksPerFrame = 7,
                    ),
                    AnimationClip("hero-jump", listOf("hero-jump"), ticksPerFrame = 60),
                    AnimationClip("hero-fall", listOf("hero-fall"), ticksPerFrame = 60),
                    AnimationClip("star", listOf("star"), ticksPerFrame = 60),
                    AnimationClip("goal", listOf("goal", "goal-glow"), ticksPerFrame = 18),
                )
            return SpriteAtlas("puzzle-atlas", regions, clips)
        }
    }
}

/** Frame animation: deterministic in tick, loop or ping-pong. */
public data class AnimationClip(
    public val name: String,
    public val frames: List<String>,
    public val ticksPerFrame: Int,
    public val pingPong: Boolean = false,
) {
    init {
        require(frames.isNotEmpty()) { "clip $name needs frames" }
        require(ticksPerFrame > 0) { "ticksPerFrame must be > 0" }
    }

    public fun frameIndexAt(tick: Long): Int {
        if (frames.size == 1) return 0
        val step = (tick / ticksPerFrame).toInt()
        return if (pingPong) {
            val cycle = (frames.size - 1) * 2
            val phase = ((step % cycle) + cycle) % cycle
            if (phase < frames.size) phase else cycle - phase
        } else {
            ((step % frames.size) + frames.size) % frames.size
        }
    }

    public fun frameAt(tick: Long): String = frames[frameIndexAt(tick)]
}

/** Tilemap layers, back to front. */
public enum class TileLayer(
    public val drawLayer: Int,
) {
    BACKGROUND(1),
    DECOR(2),
    COLLISION(4),
    FOREGROUND(8),
}

/**
 * Tilemap view of a [LevelDef]: collision tiles from the definition,
 * background/decor derived deterministically (so levels stay one ASCII
 * grid), and autotile variants from the 8-neighbor mask.
 */
public class Tilemap2d(
    public val definition: LevelDef,
) {
    public val width: Int get() = definition.width
    public val height: Int get() = definition.height

    private val tiles: Array<Array<TileKind>> =
        Array(height) { Array(width) { TileKind.EMPTY } }
    private val decor: Array<Array<String>> = Array(height) { Array(width) { "" } }

    init {
        for ((rowIndex, row) in definition.rows.withIndex()) {
            val tileY = height - 1 - rowIndex
            for ((column, char) in row.withIndex()) {
                tiles[tileY][column] =
                    when (char) {
                        '#' -> TileKind.SOLID
                        'D' -> TileKind.DOOR
                        '=' -> TileKind.BRIDGE
                        '^' -> TileKind.SPIKES
                        else -> TileKind.EMPTY
                    }
                // Deterministic decor: hash of coordinates, no RNG state.
                if (tiles[tileY][column] == TileKind.EMPTY) {
                    val hash = (column * 31 + tileY * 57 + definition.name.length) % 11
                    decor[tileY][column] =
                        when (hash) {
                            0 -> "decor-vine"
                            3 -> "decor-crack"
                            7 -> "decor-rune"
                            else -> ""
                        }
                }
            }
        }
    }

    public fun tileAt(
        tileX: Int,
        tileY: Int,
    ): TileKind {
        if (tileX !in 0 until width || tileY !in 0 until height) return TileKind.EMPTY
        return tiles[tileY][tileX]
    }

    public fun decorAt(
        tileX: Int,
        tileY: Int,
    ): String {
        if (tileX !in 0 until width || tileY !in 0 until height) return ""
        return decor[tileY][tileX]
    }

    public fun isOpaque(
        tileX: Int,
        tileY: Int,
    ): Boolean =
        when (tileAt(tileX, tileY)) {
            TileKind.SOLID, TileKind.DOOR -> true
            TileKind.EMPTY, TileKind.BRIDGE, TileKind.SPIKES -> false
        }

    /**
     * 8-neighbor mask of same-kind tiles (bit order N, NE, E, SE, S, SW,
     * W, NW). The autotiler maps mask -> sprite variant so edges, corners
     * and pillars read correctly without hand-placed variants.
     */
    public fun neighborMask(
        tileX: Int,
        tileY: Int,
    ): Int {
        val kind = tileAt(tileX, tileY)
        if (kind == TileKind.EMPTY) return 0
        var mask = 0
        val offsets =
            listOf(
                0 to 1,
                1 to 1,
                1 to 0,
                1 to -1,
                0 to -1,
                -1 to -1,
                -1 to 0,
                -1 to 1,
            )
        for ((index, offset) in offsets.withIndex()) {
            if (tileAt(tileX + offset.first, tileY + offset.second) == kind) {
                mask = mask or (1 shl index)
            }
        }
        return mask
    }

    /** Autotile sprite name for a tile, given dynamic door/bridge state. */
    public fun spriteFor(
        tileX: Int,
        tileY: Int,
        doorsOpen: Boolean,
        bridgeActive: Boolean,
    ): String =
        when (tileAt(tileX, tileY)) {
            TileKind.EMPTY -> ""
            TileKind.DOOR -> if (doorsOpen) "tile-door-open" else "tile-door"
            TileKind.BRIDGE -> if (bridgeActive) "tile-bridge" else "tile-bridge-ghost"
            TileKind.SPIKES -> "tile-spikes"
            TileKind.SOLID -> {
                val mask = neighborMask(tileX, tileY)
                val exposedTop = mask and 0b0000_0001 == 0
                val exposedLeft = mask and 0b0100_0000 == 0
                val exposedRight = mask and 0b0000_0100 == 0
                when {
                    exposedTop && exposedLeft -> "tile-solid-corner-tl"
                    exposedTop && exposedRight -> "tile-solid-corner-tr"
                    exposedTop -> "tile-solid-top"
                    exposedLeft -> "tile-solid-left"
                    exposedRight -> "tile-solid-right"
                    mask == 0b1111_1111 -> "tile-solid-inner"
                    else -> "tile-solid"
                }
            }
        }
}

/** A parallax background layer: repeats a sprite strip at a scroll factor. */
public data class ParallaxLayer(
    public val sprite: String,
    public val factor: Float,
    public val baselineY: Float,
    public val tileWidthPx: Float = 256f,
) {
    init {
        require(factor in 0f..1f) { "parallax factor must be in 0..1" }
    }

    /** Screen x of the first repeat for a camera at [cameraXPx]. */
    public fun offsetX(cameraXPx: Float): Float {
        val scrolled = cameraXPx * factor
        val wrapped = scrolled % tileWidthPx
        return if (wrapped < 0f) -wrapped - tileWidthPx else -wrapped
    }
}

/**
 * Follow camera with deadzone, lookahead, bounds clamping and shake.
 * Shake is a deterministic function of tick (no RNG), scaled by the
 * accessibility setting the shell passes in.
 */
public class Camera2d(
    public val viewportWidthPx: Float = 1280f,
    public val viewportHeightPx: Float = 720f,
    public val tileSizePx: Float = 48f,
) {
    public var center: Vec2 = Vec2(10f, 5f)
        private set
    public var shakeMagnitude: Float = 0f
        private set

    public val viewWidthTiles: Float get() = viewportWidthPx / tileSizePx
    public val viewHeightTiles: Float get() = viewportHeightPx / tileSizePx

    public fun snapTo(target: Vec2) {
        center = target
    }

    public fun addShake(magnitude: Float) {
        shakeMagnitude = min(1.2f, shakeMagnitude + magnitude)
    }

    /**
     * Advances the camera toward [target] (usually the player), honoring
     * the deadzone so small movements do not swim, then clamps to the
     * level bounds when the level is larger than the viewport.
     */
    public fun update(
        target: Vec2,
        facingRight: Boolean,
        levelWidth: Int,
        levelHeight: Int,
        dt: Float = 1f / 60f,
    ) {
        val lookahead = if (facingRight) LOOKAHEAD_TILES else -LOOKAHEAD_TILES
        val desired = Vec2(target.x + lookahead, target.y + 0.6f)
        val dx = desired.x - center.x
        val dy = desired.y - center.y
        val moveX =
            when {
                abs(dx) <= DEADZONE_X -> 0f
                dx > 0f -> (dx - DEADZONE_X) * FOLLOW_RATE * dt * 60f / 10f
                else -> (dx + DEADZONE_X) * FOLLOW_RATE * dt * 60f / 10f
            }
        val moveY =
            when {
                abs(dy) <= DEADZONE_Y -> 0f
                dy > 0f -> (dy - DEADZONE_Y) * FOLLOW_RATE * dt * 60f / 10f
                else -> (dy + DEADZONE_Y) * FOLLOW_RATE * dt * 60f / 10f
            }
        var newX = center.x + moveX
        var newY = center.y + moveY
        val halfW = viewWidthTiles / 2f
        val halfH = viewHeightTiles / 2f
        newX =
            if (levelWidth <= viewWidthTiles) {
                levelWidth / 2f
            } else {
                newX.coerceIn(halfW, levelWidth - halfW)
            }
        newY =
            if (levelHeight <= viewHeightTiles) {
                levelHeight / 2f
            } else {
                newY.coerceIn(halfH, levelHeight - halfH)
            }
        center = Vec2(newX, newY)
        shakeMagnitude = max(0f, shakeMagnitude - dt * 2.4f)
    }

    /** Deterministic shake offset in pixels for [tick]. */
    public fun shakeOffset(tick: Long): Vec2 {
        if (shakeMagnitude <= 0f) return Vec2.ZERO
        val phase = tick * 12.9898
        return Vec2(
            (kotlin.math.sin(phase) * shakeMagnitude * 10.0).toFloat(),
            (kotlin.math.cos(phase * 1.7) * shakeMagnitude * 8.0).toFloat(),
        )
    }

    /** World (tiles, y up) -> screen (pixels, y down), top-left origin. */
    public fun worldToScreen(
        world: Vec2,
        tick: Long = 0L,
    ): Vec2 {
        val shake = shakeOffset(tick)
        return Vec2(
            (world.x - center.x) * tileSizePx + viewportWidthPx / 2f + shake.x,
            viewportHeightPx / 2f - (world.y - center.y) * tileSizePx + shake.y,
        )
    }

    /** Visible tile range (inclusive) for culling. */
    public fun visibleTileRange(
        levelWidth: Int,
        levelHeight: Int,
    ): IntRange2 {
        val halfW = viewWidthTiles / 2f + 1f
        val halfH = viewHeightTiles / 2f + 1f
        return IntRange2(
            minX = max(0, floor(center.x - halfW).toInt()),
            maxX = min(levelWidth - 1, floor(center.x + halfW).toInt()),
            minY = max(0, floor(center.y - halfH).toInt()),
            maxY = min(levelHeight - 1, floor(center.y + halfH).toInt()),
        )
    }

    private companion object {
        const val DEADZONE_X: Float = 2.2f
        const val DEADZONE_Y: Float = 1.4f
        const val LOOKAHEAD_TILES: Float = 1.6f
        const val FOLLOW_RATE: Float = 0.55f
    }
}

/** Inclusive tile rectangle. */
public data class IntRange2(
    public val minX: Int,
    public val maxX: Int,
    public val minY: Int,
    public val maxY: Int,
) {
    public val tileCount: Int get() = (maxX - minX + 1) * (maxY - minY + 1)
}

/** A 2D point light in tile coordinates. */
public data class Light2d(
    public val position: Vec2,
    public val radiusTiles: Float,
    public val intensity: Float = 1f,
    public val color: String = "#ffb347",
) {
    init {
        require(radiusTiles > 0f) { "light radius must be > 0" }
        require(intensity >= 0f) { "light intensity must be >= 0" }
    }
}

/**
 * Per-tile lighting with occlusion: light floods outward from each source
 * with distance falloff and is blocked by opaque tiles (BFS over the
 * tile grid, cost 1 per step, diagonal cost sqrt(2)). Ambient light is
 * the floor. The renderer turns low light into darkness overlay rects;
 * gameplay never reads lighting, so it cannot affect determinism of the
 * simulation — only of the draw list, which is also tick-deterministic.
 */
public class LightGrid2d(
    public val tilemap: Tilemap2d,
    public val ambient: Float,
) {
    private val values: Array<FloatArray> =
        Array(tilemap.height) { FloatArray(tilemap.width) { ambient } }

    public fun lightAt(
        tileX: Int,
        tileY: Int,
    ): Float {
        if (tileX !in 0 until tilemap.width || tileY !in 0 until tilemap.height) {
            return ambient
        }
        return values[tileY][tileX]
    }

    /** Bilinear sample at a world position, for sprite tinting. */
    public fun sample(world: Vec2): Float {
        val x = floor(world.x).toInt()
        val y = floor(world.y).toInt()
        val fx = world.x - x
        val fy = world.y - y
        val a = lightAt(x, y)
        val b = lightAt(x + 1, y)
        val c = lightAt(x, y + 1)
        val d = lightAt(x + 1, y + 1)
        return (a * (1f - fx) + b * fx) * (1f - fy) +
            (c * (1f - fx) + d * fx) * fy
    }

    /** Recomputes the grid from [lights]. Cheap enough per frame at 40x10. */
    public fun compute(lights: List<Light2d>) {
        for (row in values) row.fill(ambient)
        for (light in lights) {
            flood(light)
        }
    }

    private fun flood(light: Light2d) {
        val startX = floor(light.position.x).toInt()
        val startY = floor(light.position.y).toInt()
        if (startX !in 0 until tilemap.width || startY !in 0 until tilemap.height) return
        // Dijkstra over the small grid; distance = light travel cost.
        val distance =
            Array(tilemap.height) { FloatArray(tilemap.width) { Float.MAX_VALUE } }
        val queue = ArrayDeque<Pair<Int, Int>>()
        distance[startY][startX] = 0f
        queue.addLast(startX to startY)
        val steps =
            listOf(
                Triple(1, 0, 1f),
                Triple(-1, 0, 1f),
                Triple(0, 1, 1f),
                Triple(0, -1, 1f),
                Triple(1, 1, 1.4142f),
                Triple(1, -1, 1.4142f),
                Triple(-1, 1, 1.4142f),
                Triple(-1, -1, 1.4142f),
            )
        while (queue.isNotEmpty()) {
            val (x, y) = queue.removeFirst()
            val current = distance[y][x]
            if (current > light.radiusTiles) continue
            val falloff = 1f - current / light.radiusTiles
            val contribution = ambient + (1f - ambient) * falloff * falloff * light.intensity
            if (contribution > values[y][x]) values[y][x] = min(1f, contribution)
            if (tilemap.isOpaque(x, y) && !(x == startX && y == startY)) continue
            for ((dx, dy, cost) in steps) {
                val nx = x + dx
                val ny = y + dy
                if (nx !in 0 until tilemap.width || ny !in 0 until tilemap.height) continue
                val next = current + cost
                if (next < distance[ny][nx] && next <= light.radiusTiles) {
                    distance[ny][nx] = next
                    queue.addLast(nx to ny)
                }
            }
        }
    }

    /** Mean light over the level; tests use it to pin theme brightness. */
    public fun averageLight(): Float {
        var total = 0f
        var count = 0
        for (row in values) {
            for (value in row) {
                total += value
                count++
            }
        }
        return if (count == 0) ambient else total / count
    }
}

/**
 * Builds one frame's draw list from simulation state. Pure: same level
 * state + tick + camera => same commands, in stable layer order.
 */
public class PuzzleRenderer2d(
    public val theme: PuzzleTheme,
    public val atlas: SpriteAtlas = SpriteAtlas.flagship(),
) {
    public val parallax: List<ParallaxLayer> =
        listOf(
            ParallaxLayer("bg-far", factor = 0.15f, baselineY = 120f),
            ParallaxLayer("bg-mid", factor = 0.4f, baselineY = 220f),
            ParallaxLayer("bg-near", factor = 0.7f, baselineY = 340f),
        )

    public fun buildFrame(
        level: PuzzleLevel,
        camera: Camera2d,
        tick: Long,
        extraLights: List<Light2d> = emptyList(),
    ): List<DrawCommand2d> {
        val tilemap = Tilemap2d(level.definition)
        val commands = mutableListOf<DrawCommand2d>()
        buildSky(camera, commands)
        buildParallax(camera, commands)
        val range = camera.visibleTileRange(level.width, level.height)
        buildTiles(level, tilemap, camera, range, tick, commands)
        buildProps(level, camera, tick, commands)
        buildParticles(level, camera, commands)
        buildLighting(level, tilemap, camera, range, tick, extraLights, commands)
        return commands.sortedBy { it.layer }
    }

    private fun buildSky(
        camera: Camera2d,
        commands: MutableList<DrawCommand2d>,
    ) {
        // Vertical gradient as stacked bands (draw list has no gradient).
        val bands = 12
        val bandHeight = camera.viewportHeightPx / bands
        for (band in 0 until bands) {
            val color = if (band < bands / 2) theme.skyTop else theme.skyBottom
            commands +=
                DrawCommand2d.Rect(
                    x = 0f,
                    y = band * bandHeight,
                    width = camera.viewportWidthPx,
                    height = bandHeight + 1f,
                    color = color,
                    layer = 0,
                )
        }
    }

    private fun buildParallax(
        camera: Camera2d,
        commands: MutableList<DrawCommand2d>,
    ) {
        val cameraXPx = camera.center.x * camera.tileSizePx
        for ((index, layer) in parallax.withIndex()) {
            var x = layer.offsetX(cameraXPx)
            while (x < camera.viewportWidthPx) {
                commands +=
                    DrawCommand2d.Sprite(
                        name = layer.sprite,
                        x = x,
                        y = layer.baselineY,
                        width = layer.tileWidthPx,
                        height = layer.tileWidthPx,
                        flipX = false,
                        tint = theme.tileColor,
                        layer = index + 1,
                    )
                x += layer.tileWidthPx
            }
        }
    }

    private fun buildTiles(
        level: PuzzleLevel,
        tilemap: Tilemap2d,
        camera: Camera2d,
        range: IntRange2,
        tick: Long,
        commands: MutableList<DrawCommand2d>,
    ) {
        val size = camera.tileSizePx
        for (tileY in range.minY..range.maxY) {
            for (tileX in range.minX..range.maxX) {
                val screen = camera.worldToScreen(Vec2(tileX.toFloat(), tileY + 1f), tick)
                commands +=
                    DrawCommand2d.Sprite(
                        name = "tile-background",
                        x = screen.x,
                        y = screen.y,
                        width = size,
                        height = size,
                        flipX = false,
                        tint = theme.skyBottom,
                        layer = TileLayer.BACKGROUND.drawLayer,
                    )
                val decor = tilemap.decorAt(tileX, tileY)
                if (decor.isNotEmpty()) {
                    commands +=
                        DrawCommand2d.Sprite(
                            name = decor,
                            x = screen.x,
                            y = screen.y,
                            width = size,
                            height = size,
                            flipX = (tileX + tileY) % 2 == 0,
                            tint = theme.accentColor,
                            layer = TileLayer.DECOR.drawLayer,
                        )
                }
                val sprite =
                    tilemap.spriteFor(tileX, tileY, level.doorsOpen, level.bridgeActive)
                if (sprite.isNotEmpty()) {
                    commands +=
                        DrawCommand2d.Sprite(
                            name = sprite,
                            x = screen.x,
                            y = screen.y,
                            width = size,
                            height = size,
                            flipX = false,
                            tint = theme.tileColor,
                            layer = TileLayer.COLLISION.drawLayer,
                        )
                }
            }
        }
    }

    private fun buildProps(
        level: PuzzleLevel,
        camera: Camera2d,
        tick: Long,
        commands: MutableList<DrawCommand2d>,
    ) {
        val size = camera.tileSizePx

        fun prop(
            name: String,
            world: Vec2,
            layer: Int = 5,
            flipX: Boolean = false,
            tint: String = "#ffffff",
        ) {
            val screen = camera.worldToScreen(Vec2(world.x - 0.5f, world.y + 0.5f), tick)
            commands +=
                DrawCommand2d.Sprite(name, screen.x, screen.y, size, size, flipX, tint, layer)
        }
        for (key in level.uncollectedKeys()) prop("key", key)
        for (star in level.uncollectedStars()) {
            val bob = kotlin.math.sin(tick * 0.08 + star.x) * 0.08
            prop(
                atlas.frameAt("star", tick),
                Vec2(star.x, star.y + bob.toFloat()),
                tint = theme.accentColor,
            )
        }
        prop(
            if (level.bridgeActive) "switch-on" else "switch-off",
            switchPosition(level),
        )
        prop(atlas.frameAt("goal", tick), level.goal(), tint = theme.accentColor)
        for (crate in level.crates) prop("crate", crate.position)
        level.platform?.let { platform ->
            val screen =
                camera.worldToScreen(
                    Vec2(platform.position.x - platform.halfWidth, platform.position.y + 0.3f),
                    tick,
                )
            commands +=
                DrawCommand2d.Sprite(
                    name = "platform",
                    x = screen.x,
                    y = screen.y,
                    width = platform.halfWidth * 2f * size,
                    height = size * 0.4f,
                    flipX = false,
                    tint = theme.tileColor,
                    layer = 5,
                )
        }
        // Hero with state-driven clip selection.
        val clip =
            when {
                !level.grounded && level.playerVelocity.y > 0.5f -> "hero-jump"
                !level.grounded -> "hero-fall"
                abs(level.playerVelocity.x) > 0.4f -> "hero-run"
                else -> "hero-idle"
            }
        prop(
            atlas.frameAt(clip, tick),
            level.playerPosition,
            layer = 6,
            flipX = !level.facingRight,
        )
    }

    private fun switchPosition(level: PuzzleLevel): Vec2 {
        for ((rowIndex, row) in level.definition.rows.withIndex()) {
            val column = row.indexOf('S')
            if (column >= 0) {
                val tileY = level.height - 1 - rowIndex
                return Vec2(column + 0.5f, tileY + 0.5f)
            }
        }
        return Vec2(-10f, -10f)
    }

    private fun buildParticles(
        level: PuzzleLevel,
        camera: Camera2d,
        commands: MutableList<DrawCommand2d>,
    ) {
        for (particle in level.particles) {
            val screen = camera.worldToScreen(particle)
            commands +=
                DrawCommand2d.Circle(
                    x = screen.x,
                    y = screen.y,
                    radius = 3f,
                    color = theme.accentColor,
                    layer = 7,
                )
        }
    }

    private fun buildLighting(
        level: PuzzleLevel,
        tilemap: Tilemap2d,
        camera: Camera2d,
        range: IntRange2,
        tick: Long,
        extraLights: List<Light2d>,
        commands: MutableList<DrawCommand2d>,
    ) {
        val lights = mutableListOf<Light2d>()
        // The hero carries a lantern; the goal and keys glow.
        lights += Light2d(level.playerPosition, radiusTiles = 6.5f, intensity = 1f)
        lights += Light2d(level.goal(), radiusTiles = 4f, intensity = 0.9f)
        for (key in level.uncollectedKeys()) {
            lights += Light2d(key, radiusTiles = 3f, intensity = 0.8f)
        }
        lights += extraLights
        val grid = LightGrid2d(tilemap, ambient = theme.ambientLight)
        grid.compute(lights)
        val size = camera.tileSizePx
        for (tileY in range.minY..range.maxY) {
            for (tileX in range.minX..range.maxX) {
                val light = grid.lightAt(tileX, tileY)
                if (light >= 0.98f) continue
                val darkness = ((1f - light) * 255f).toInt().coerceIn(0, 235)
                val alpha = darkness.toString(16).padStart(2, '0')
                val screen = camera.worldToScreen(Vec2(tileX.toFloat(), tileY + 1f), tick)
                commands +=
                    DrawCommand2d.Rect(
                        x = screen.x,
                        y = screen.y,
                        width = size,
                        height = size,
                        color = "#${alpha}000000",
                        layer = TileLayer.FOREGROUND.drawLayer,
                    )
            }
        }
        // Warm glow around the hero, above the darkness.
        val heroScreen = camera.worldToScreen(level.playerPosition, tick)
        val flicker = 1f + 0.05f * kotlin.math.sin(tick * 0.35).toFloat()
        commands +=
            DrawCommand2d.Circle(
                x = heroScreen.x,
                y = heroScreen.y,
                radius = 90f * flicker,
                color = "#22ffb347",
                layer = TileLayer.FOREGROUND.drawLayer + 1,
            )
    }

    /** Distance helper kept for shells that cull by radius. */
    public fun distanceTiles(
        a: Vec2,
        b: Vec2,
    ): Float {
        val dx = a.x - b.x
        val dy = a.y - b.y
        return sqrt(dx * dx + dy * dy)
    }
}
