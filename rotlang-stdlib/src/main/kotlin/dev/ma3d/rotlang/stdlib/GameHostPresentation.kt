package dev.ma3d.rotlang.stdlib

import kotlin.math.cos
import kotlin.math.sin

/**
 * Draw-list rendering model: the script emits [DrawCommand]s every tick
 * (rects, circles, lines, text, bars, sprites) and the Kotlin shell
 * renders them with whatever backend it has (GPU, Compose, terminal).
 * Keeping rendering as data is what lets HUD/menu logic live in Rotlang
 * and still be unit-tested headlessly, tick by tick.
 *
 * The list is cleared at the start of each tick by [RotGameHost.beginTick]
 * and read afterwards via [commands] (sorted by layer, stable within a
 * layer, so script emission order is the tie-breaker).
 */
public class GameRender {
    private val commands: MutableList<DrawCommand> = mutableListOf()

    public var camera: GameCamera = GameCamera()
        private set

    /** Commands emitted this tick, in render order. */
    public fun commands(): List<DrawCommand> = commands.sortedBy { it.layer }

    public fun commandCount(): Int = commands.size

    /** Adds a pre-built command (UI rendering, tooling overlays). */
    public fun addCommand(command: DrawCommand) {
        commands += command
    }

    public fun clear() {
        commands.clear()
    }

    public fun rect(
        x: Double,
        y: Double,
        width: Double,
        height: Double,
        color: String,
        layer: Int = 0,
    ) {
        commands += DrawCommand.Rect(x, y, width, height, normalizeColor(color), layer)
    }

    public fun circle(
        x: Double,
        y: Double,
        radius: Double,
        color: String,
        layer: Int = 0,
    ) {
        commands += DrawCommand.Circle(x, y, radius.coerceAtLeast(0.0), normalizeColor(color), layer)
    }

    public fun line(
        x1: Double,
        y1: Double,
        x2: Double,
        y2: Double,
        color: String,
        layer: Int = 0,
    ) {
        commands += DrawCommand.Line(x1, y1, x2, y2, normalizeColor(color), layer)
    }

    public fun text(
        x: Double,
        y: Double,
        text: String,
        size: Double,
        color: String,
        layer: Int = 0,
    ) {
        commands += DrawCommand.Text(x, y, text, size.coerceAtLeast(1.0), normalizeColor(color), layer)
    }

    /** Health/XP style bar; [fraction] is clamped to 0..1. */
    public fun bar(
        x: Double,
        y: Double,
        width: Double,
        height: Double,
        fraction: Double,
        fillColor: String,
        backgroundColor: String,
        layer: Int = 0,
    ) {
        commands +=
            DrawCommand.Bar(
                x = x,
                y = y,
                width = width,
                height = height,
                fraction = fraction.coerceIn(0.0, 1.0),
                fillColor = normalizeColor(fillColor),
                backgroundColor = normalizeColor(backgroundColor),
                layer = layer,
            )
    }

    public fun sprite(
        name: String,
        x: Double,
        y: Double,
        width: Double,
        height: Double,
        flipX: Boolean,
        layer: Int = 0,
    ) {
        commands += DrawCommand.Sprite(name, x, y, width, height, flipX, layer)
    }

    /** Convenience: draws every entity as its sprite (or a kind-colored rect). */
    public fun drawEntities(
        entities: List<EntitySnapshot>,
        layer: Int = 0,
    ) {
        for (entity in entities) {
            if (entity.sprite.isNotEmpty()) {
                sprite(
                    name = entity.sprite,
                    x = entity.x - entity.width / 2.0,
                    y = entity.y - entity.height / 2.0,
                    width = entity.width,
                    height = entity.height,
                    flipX = entity.facing < 0,
                    layer = layer,
                )
            } else {
                rect(
                    x = entity.x - entity.width / 2.0,
                    y = entity.y - entity.height / 2.0,
                    width = entity.width,
                    height = entity.height,
                    color = kindColor(entity.kind),
                    layer = layer,
                )
            }
        }
    }

    public fun setCamera(
        x: Double,
        y: Double,
        zoom: Double,
    ) {
        camera = camera.copy(x = x, y = y, zoom = zoom.coerceIn(MIN_ZOOM, MAX_ZOOM))
    }

    /** Moves the camera toward ([x], [y]) by [fraction] (0..1); follow-cam smoothing. */
    public fun followCamera(
        x: Double,
        y: Double,
        fraction: Double,
    ) {
        val t = fraction.coerceIn(0.0, 1.0)
        camera =
            camera.copy(
                x = camera.x + (x - camera.x) * t,
                y = camera.y + (y - camera.y) * t,
            )
    }

    /** Adds screen shake (pixels); decays in [decayShake] each tick. */
    public fun shake(magnitude: Double) {
        camera = camera.copy(shake = maxOf(camera.shake, magnitude.coerceAtLeast(0.0)))
    }

    internal fun decayShake() {
        if (camera.shake > 0.0) {
            val next = camera.shake * SHAKE_DECAY
            camera = camera.copy(shake = if (next < SHAKE_EPSILON) 0.0 else next)
        }
    }

    /**
     * Deterministic shake offset for [tick]: a pure function of tick and
     * magnitude, so replays shake identically without consuming RNG.
     */
    public fun shakeOffsetX(tick: Long): Double = sin(tick * 12.9898) * camera.shake

    public fun shakeOffsetY(tick: Long): Double = cos(tick * 78.233) * camera.shake

    /** World-to-screen X under the current camera (center-anchored). */
    public fun worldToScreenX(
        worldX: Double,
        viewportWidth: Double,
        tick: Long,
    ): Double = (worldX - camera.x) * camera.zoom + viewportWidth / 2.0 + shakeOffsetX(tick)

    public fun worldToScreenY(
        worldY: Double,
        viewportHeight: Double,
        tick: Long,
    ): Double = (worldY - camera.y) * camera.zoom + viewportHeight / 2.0 + shakeOffsetY(tick)

    internal fun restoreCamera(restored: GameCamera) {
        camera = restored
    }

    internal fun reset() {
        commands.clear()
        camera = GameCamera()
    }

    public companion object {
        public const val MIN_ZOOM: Double = 0.1
        public const val MAX_ZOOM: Double = 8.0

        private const val SHAKE_DECAY: Double = 0.85
        private const val SHAKE_EPSILON: Double = 0.05

        /** Lowercases and validates "#rrggbb"/"#aarrggbb"; invalid becomes magenta. */
        public fun normalizeColor(color: String): String {
            val trimmed = color.trim().lowercase()
            val hex = trimmed.removePrefix("#")
            val valid = (hex.length == 6 || hex.length == 8) && hex.all { it in '0'..'9' || it in 'a'..'f' }
            return if (valid) "#$hex" else "#ff00ff"
        }

        /** Stable debug color per entity kind (hash of the name into a palette). */
        public fun kindColor(kind: String): String {
            val palette =
                listOf(
                    "#4da3ff",
                    "#ff5a5a",
                    "#ffd24d",
                    "#5aff8a",
                    "#c45aff",
                    "#ff9a3d",
                    "#4dfff2",
                    "#f2f2f2",
                )
            var hash = 0
            for (char in kind) hash = hash * 31 + char.code
            return palette[((hash % palette.size) + palette.size) % palette.size]
        }
    }
}

/**
 * Audio event model: scripts request sounds/music by name with volume and
 * pitch; the Kotlin backend plays them, headless runs assert on the queue.
 * Music is stateful (current track), one-shots are fire-and-forget.
 */
public class GameAudio {
    private val queue: MutableList<AudioEvent> = mutableListOf()
    private val playCounts: LinkedHashMap<String, Long> = LinkedHashMap()

    public var currentMusic: String = ""
        private set

    public var musicVolume: Double = 1.0
        private set

    /** Master volume multiplier applied to every event at drain time. */
    public var masterVolume: Double = 1.0
        private set

    public fun setMasterVolume(volume: Double) {
        masterVolume = volume.coerceIn(0.0, 1.0)
    }

    /** Queues a one-shot sound. Volume clamps to 0..1, pitch to 0.25..4. */
    public fun playSound(
        name: String,
        volume: Double,
        pitch: Double,
        tick: Long,
    ) {
        queue +=
            AudioEvent(
                name = name,
                volume = volume.coerceIn(0.0, 1.0),
                pitch = pitch.coerceIn(MIN_PITCH, MAX_PITCH),
                tick = tick,
                music = false,
            )
        playCounts[name] = (playCounts[name] ?: 0L) + 1L
    }

    /** Starts (or switches) the music track; same track is a no-op. */
    public fun playMusic(
        name: String,
        volume: Double,
        tick: Long,
    ): Boolean {
        if (name == currentMusic) return false
        currentMusic = name
        musicVolume = volume.coerceIn(0.0, 1.0)
        queue += AudioEvent(name, musicVolume, 1.0, tick, music = true)
        playCounts[name] = (playCounts[name] ?: 0L) + 1L
        return true
    }

    public fun stopMusic(tick: Long): Boolean {
        if (currentMusic.isEmpty()) return false
        queue += AudioEvent("", 0.0, 1.0, tick, music = true)
        currentMusic = ""
        return true
    }

    /** Queued events not yet drained by the shell. */
    public fun pending(): List<AudioEvent> = queue.toList()

    /** Removes and returns queued events, master volume applied. */
    public fun drain(): List<AudioEvent> {
        val drained = queue.map { it.copy(volume = it.volume * masterVolume) }
        queue.clear()
        return drained
    }

    /** How many times [name] was requested this run (tests/telemetry). */
    public fun playCount(name: String): Long = playCounts[name] ?: 0L

    /** Total sound/music requests this run. */
    public fun totalPlayed(): Long = playCounts.values.sum()

    internal fun restoreMusic(
        music: String,
        volume: Double,
    ) {
        currentMusic = music
        musicVolume = volume
    }

    internal fun reset() {
        queue.clear()
        playCounts.clear()
        currentMusic = ""
        musicVolume = 1.0
        masterVolume = 1.0
    }

    public companion object {
        public const val MIN_PITCH: Double = 0.25
        public const val MAX_PITCH: Double = 4.0
    }
}
