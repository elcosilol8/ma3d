package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.RotValue

/**
 * Value types crossing between a Rotlang game script and the Kotlin engine
 * host ([RotGameHost]).
 *
 * Design rule for Ma3d games (Emanuel, wave 4): a game is written in
 * Rotlang. Kotlin owns the heavy, reusable systems — entity storage, AABB
 * physics, the draw list, audio event routing, save encoding, seeded RNG —
 * and the script owns gameplay: spawning, AI, HUD, scenes, scoring. These
 * types are the model the Kotlin side renders/plays/persists; scripts never
 * see them directly, they call the flat host functions registered by
 * [RotGameHost.registerInto] and receive plain Int/Float/String/List/Map
 * values back.
 *
 * Everything here is deterministic: no wall clock, no hash-map iteration
 * order leaks (insertion-ordered maps, sorted keys where it matters), and
 * floats are hashed by raw bits in [RotGameHost.stateHash].
 *
 * [GameInputFrame] is one frame of player input, fed by the Kotlin shell
 * once per tick.
 */
public data class GameInputFrame(
    /** Names of keys currently held, e.g. "left", "space", "w". Case-insensitive. */
    public val keysDown: Set<String> = emptySet(),
    /** Analog axes in -1..1, e.g. "moveX", "moveY", "aimX". Clamped on intake. */
    public val axes: Map<String, Double> = emptyMap(),
    /** Mouse position in world/screen pixels (the shell decides the space). */
    public val mouseX: Double = 0.0,
    public val mouseY: Double = 0.0,
    /** Mouse buttons held: 0 = left, 1 = right, 2 = middle. */
    public val mouseButtons: Set<Int> = emptySet(),
) {
    public companion object {
        /** No keys, no axes, mouse at origin. The autopilot/test default. */
        public val NONE: GameInputFrame = GameInputFrame()

        /** Convenience for scripted input: only keys held. */
        public fun keys(vararg names: String): GameInputFrame = GameInputFrame(keysDown = names.toSet())
    }
}

/**
 * Immutable view of one entity, for the Kotlin renderer, tests and hashing.
 * The mutable store lives in [GameEntities]; scripts address entities by
 * [id] and read/write components through host functions.
 */
public data class EntitySnapshot(
    public val id: Long,
    /** Gameplay kind chosen by the script: "player", "enemy", "pickup", ... */
    public val kind: String,
    /** Center position in pixels. */
    public val x: Double,
    public val y: Double,
    /** Velocity in pixels per second. */
    public val vx: Double,
    public val vy: Double,
    /** AABB size in pixels (full width/height, centered on [x]/[y]). */
    public val width: Double,
    public val height: Double,
    public val health: Double,
    public val maxHealth: Double,
    /** Sprite/atlas key the renderer resolves; empty means "draw a rect". */
    public val sprite: String,
    /** Free-form script tag for grouping ("boss", "elite", ...). */
    public val tag: String,
    /** Solid entities block movement in [GamePhysics.step]. */
    public val solid: Boolean,
    /** Multiplier on world gravity; 0 floats, 1 is normal, negative rises. */
    public val gravityScale: Double,
    /** Horizontal facing: -1 left, 1 right (last nonzero horizontal move). */
    public val facing: Int,
    /** True when the last physics step landed this entity on a solid. */
    public val grounded: Boolean,
    /** Ticks since spawn (physics steps). */
    public val ageTicks: Long,
    /** Script-owned per-entity data bag (cooldowns, state names, ...). */
    public val data: Map<String, RotValue>,
) {
    /** Left edge of the AABB. */
    public val left: Double
        get() = x - width / 2.0

    /** Right edge of the AABB. */
    public val right: Double
        get() = x + width / 2.0

    /** Top edge of the AABB (y grows downward, screen convention). */
    public val top: Double
        get() = y - height / 2.0

    /** Bottom edge of the AABB. */
    public val bottom: Double
        get() = y + height / 2.0

    /** Health fraction 0..1 for HUD bars; 0 when maxHealth is not positive. */
    public val healthFraction: Double
        get() = if (maxHealth <= 0.0) 0.0 else (health / maxHealth).coerceIn(0.0, 1.0)

    /** True when health has reached zero (the script decides despawning). */
    public val isDead: Boolean
        get() = health <= 0.0
}

/** One recorded contact from the last [GamePhysics.step]. */
public data class CollisionPair(
    public val a: Long,
    public val b: Long,
    /** Contact normal pointing from [b] toward [a]; axis-aligned. */
    public val normalX: Double,
    public val normalY: Double,
    /** Penetration depth that was resolved (0 for a pure overlap). */
    public val depth: Double,
    /** True when movement was blocked/resolved, false for a trigger overlap. */
    public val blocking: Boolean,
)

/** Result of [GamePhysics.raycast]. [entityId] is -1 when nothing was hit. */
public data class RayHit(
    public val hit: Boolean,
    public val entityId: Long,
    /** Distance along the (normalized) ray direction to the hit point. */
    public val distance: Double,
    public val x: Double,
    public val y: Double,
    public val normalX: Double,
    public val normalY: Double,
) {
    public companion object {
        /** The no-hit value, at the ray origin with infinite distance. */
        public fun miss(
            originX: Double,
            originY: Double,
        ): RayHit = RayHit(false, -1L, Double.POSITIVE_INFINITY, originX, originY, 0.0, 0.0)
    }
}

/**
 * One drawing instruction emitted by the script during a tick. The Kotlin
 * shell renders the list in [layer] order (stable within a layer); headless
 * tests assert on the list itself, which is what makes HUD logic testable
 * without a GPU. Colors are "#rrggbb" or "#aarrggbb" strings.
 */
public sealed interface DrawCommand {
    public val layer: Int

    public data class Rect(
        public val x: Double,
        public val y: Double,
        public val width: Double,
        public val height: Double,
        public val color: String,
        override val layer: Int,
    ) : DrawCommand

    public data class Circle(
        public val x: Double,
        public val y: Double,
        public val radius: Double,
        public val color: String,
        override val layer: Int,
    ) : DrawCommand

    public data class Line(
        public val x1: Double,
        public val y1: Double,
        public val x2: Double,
        public val y2: Double,
        public val color: String,
        override val layer: Int,
    ) : DrawCommand

    public data class Text(
        public val x: Double,
        public val y: Double,
        public val text: String,
        public val size: Double,
        public val color: String,
        override val layer: Int,
    ) : DrawCommand

    /** A filled fraction bar (health, XP, boss bar): background plus fill. */
    public data class Bar(
        public val x: Double,
        public val y: Double,
        public val width: Double,
        public val height: Double,
        public val fraction: Double,
        public val fillColor: String,
        public val backgroundColor: String,
        override val layer: Int,
    ) : DrawCommand

    public data class Sprite(
        public val name: String,
        public val x: Double,
        public val y: Double,
        public val width: Double,
        public val height: Double,
        public val flipX: Boolean,
        override val layer: Int,
    ) : DrawCommand
}

/** Camera state the script drives; the shell applies it when rendering. */
public data class GameCamera(
    public val x: Double = 0.0,
    public val y: Double = 0.0,
    public val zoom: Double = 1.0,
    /** Remaining screen-shake magnitude in pixels (decays every tick). */
    public val shake: Double = 0.0,
)

/**
 * A sound the script asked for, by name. The Kotlin audio backend resolves
 * the name to a sample; in headless runs the queue is the observable model
 * (tests assert "the pickup sound played at pitch 1.2 on tick 40").
 */
public data class AudioEvent(
    public val name: String,
    /** 0..1, clamped on intake. */
    public val volume: Double,
    /** Playback rate multiplier, clamped to 0.25..4. */
    public val pitch: Double,
    public val tick: Long,
    /** True for music start/stop events, false for one-shot sounds. */
    public val music: Boolean,
)

/**
 * A named gameplay event with a payload. Scripts emit and poll events
 * (pickup collected, boss enraged); the Kotlin shell can also drain them
 * for achievements/telemetry. [value] is any Rotlang value.
 */
public data class GameEvent(
    public val name: String,
    public val value: RotValue,
    public val tick: Long,
)

/** A named countdown managed by [GameClock]; fires on an exact tick. */
public data class GameTimer(
    public val name: String,
    /** Seconds remaining until the next firing. */
    public val remaining: Double,
    /** Original duration; repeating timers reset to this. */
    public val duration: Double,
    public val repeat: Boolean,
    /** How many times this timer has fired since it was set. */
    public val fireCount: Long,
)

/**
 * Full restorable copy of a [RotGameHost]. Hot reload does not need this —
 * host state lives outside the script module, so swapping script code
 * preserves the world by construction — but snapshots back save-game
 * checkpoints, replays and tests that prove reload preservation.
 */
public data class GameHostSnapshot(
    public val entities: List<EntitySnapshot>,
    public val nextEntityId: Long,
    public val tick: Long,
    public val timeSeconds: Double,
    public val scene: String,
    public val previousScene: String,
    public val sceneStack: List<String>,
    public val persistent: Map<String, RotValue>,
    public val saveData: Map<String, RotValue>,
    public val saveVersion: Int,
    public val timers: List<GameTimer>,
    public val rngStates: Map<String, Long>,
    public val camera: GameCamera,
    public val currentMusic: String,
    public val gravityX: Double,
    public val gravityY: Double,
    /** Wave-5 subsystems; null in snapshots built by older code. */
    public val net: GameNetSnapshot? = null,
    public val animation: GameAnimationSnapshot? = null,
    public val ui: GameUiSnapshot? = null,
    public val tasks: GameTasksSnapshot? = null,
    public val assets: GameAssetsSnapshot? = null,
)
