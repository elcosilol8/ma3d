package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues
import kotlin.math.hypot

/**
 * Mutable entity store: the ECS-lite heart of the Rotlang game host.
 *
 * Entities are addressed by a stable [Long] id handed out at spawn and
 * never reused within a run, so a script can keep an id in a global across
 * hot reloads and scene changes. Components are fixed fields (position,
 * velocity, AABB size, health, sprite, tag, solidity, gravity scale)
 * plus a script-owned data bag for game-specific state. Fixed fields keep
 * physics/rendering fast and typed; the data bag keeps gameplay flexible
 * without recompiling Kotlin.
 *
 * Every accessor is total: reading a despawned/unknown id returns a
 * documented default (0, "", -1, null) and writing one returns false.
 * A tuning script must never crash a running game by touching a dead id.
 */
public class GameEntities {
    internal class MutableEntity(
        val id: Long,
        var kind: String,
        var x: Double,
        var y: Double,
        var width: Double,
        var height: Double,
    ) {
        var vx: Double = 0.0
        var vy: Double = 0.0
        var health: Double = 1.0
        var maxHealth: Double = 1.0
        var sprite: String = ""
        var tag: String = ""
        var solid: Boolean = false
        var gravityScale: Double = 0.0
        var facing: Int = 1
        var grounded: Boolean = false
        var ageTicks: Long = 0L
        val data: MutableMap<String, RotValue> = LinkedHashMap()

        fun snapshot(): EntitySnapshot =
            EntitySnapshot(
                id = id,
                kind = kind,
                x = x,
                y = y,
                vx = vx,
                vy = vy,
                width = width,
                height = height,
                health = health,
                maxHealth = maxHealth,
                sprite = sprite,
                tag = tag,
                solid = solid,
                gravityScale = gravityScale,
                facing = facing,
                grounded = grounded,
                ageTicks = ageTicks,
                data = LinkedHashMap(data),
            )
    }

    private val entities: LinkedHashMap<Long, MutableEntity> = LinkedHashMap()
    private var nextId: Long = 1L

    /** Id the next spawn will receive (part of snapshots/hashes). */
    public val nextEntityId: Long
        get() = nextId

    /** Number of living entities, optionally only those of [kind]. */
    public fun count(kind: String? = null): Int = if (kind == null) entities.size else entities.values.count { it.kind == kind }

    /** Spawns an entity of [kind] centered at ([x], [y]); returns its id. */
    public fun spawn(
        kind: String,
        x: Double,
        y: Double,
        width: Double,
        height: Double,
    ): Long {
        val id = nextId++
        entities[id] =
            MutableEntity(
                id = id,
                kind = kind,
                x = x,
                y = y,
                width = width.coerceAtLeast(0.0),
                height = height.coerceAtLeast(0.0),
            )
        return id
    }

    /** Removes [id]; true when it existed. The id is never reused. */
    public fun despawn(id: Long): Boolean = entities.remove(id) != null

    /** Removes every entity, or only those of [kind]; returns how many. */
    public fun clear(kind: String? = null): Int {
        if (kind == null) {
            val removed = entities.size
            entities.clear()
            return removed
        }
        val ids = entities.values.filter { it.kind == kind }.map { it.id }
        ids.forEach { entities.remove(it) }
        return ids.size
    }

    public fun alive(id: Long): Boolean = id in entities

    /** Immutable view of [id], or null when despawned/unknown. */
    public fun snapshot(id: Long): EntitySnapshot? = entities[id]?.snapshot()

    /** All living entities in spawn order. */
    public fun all(): List<EntitySnapshot> = entities.values.map { it.snapshot() }

    /** Ids of living entities of [kind] (all kinds when null), spawn order. */
    public fun ids(kind: String? = null): List<Long> = entities.values.filter { kind == null || it.kind == kind }.map { it.id }

    /**
     * Ids within [radius] of ([x], [y]), nearest first, ties by id. The
     * AoE / aggro-range query; [kind] filters when non-null.
     */
    public fun queryRadius(
        x: Double,
        y: Double,
        radius: Double,
        kind: String? = null,
    ): List<Long> =
        entities.values
            .filter { kind == null || it.kind == kind }
            .map { it.id to hypot(it.x - x, it.y - y) }
            .filter { it.second <= radius }
            .sortedWith(compareBy({ it.second }, { it.first }))
            .map { it.first }

    /** Nearest entity of [kind] within [maxDistance], or -1. */
    public fun nearest(
        x: Double,
        y: Double,
        kind: String?,
        maxDistance: Double,
    ): Long = queryRadius(x, y, maxDistance, kind).firstOrNull() ?: -1L

    /** First entity carrying [tag], or -1 (boss lookup, quest targets). */
    public fun findByTag(tag: String): Long = entities.values.firstOrNull { it.tag == tag }?.id ?: -1L

    internal fun mutable(id: Long): MutableEntity? = entities[id]

    internal fun mutableAll(): List<MutableEntity> = entities.values.toList()

    internal fun restore(
        snapshots: List<EntitySnapshot>,
        restoredNextId: Long,
    ) {
        entities.clear()
        for (snapshot in snapshots) {
            entities[snapshot.id] =
                MutableEntity(
                    id = snapshot.id,
                    kind = snapshot.kind,
                    x = snapshot.x,
                    y = snapshot.y,
                    width = snapshot.width,
                    height = snapshot.height,
                ).also { entity ->
                    entity.vx = snapshot.vx
                    entity.vy = snapshot.vy
                    entity.health = snapshot.health
                    entity.maxHealth = snapshot.maxHealth
                    entity.sprite = snapshot.sprite
                    entity.tag = snapshot.tag
                    entity.solid = snapshot.solid
                    entity.gravityScale = snapshot.gravityScale
                    entity.facing = snapshot.facing
                    entity.grounded = snapshot.grounded
                    entity.ageTicks = snapshot.ageTicks
                    entity.data.putAll(snapshot.data)
                }
        }
        nextId = restoredNextId
    }

    internal fun reset() {
        entities.clear()
        nextId = 1L
    }
}

/**
 * Component accessors over [GameEntities], grouped so the entity store
 * itself stays a small storage class. All reads/writes are total over
 * dead ids (see [GameEntities]).
 */
public class GameComponents(
    private val entities: GameEntities,
) {
    public fun kind(id: Long): String = entities.mutable(id)?.kind ?: ""

    public fun setKind(
        id: Long,
        kind: String,
    ): Boolean =
        entities.mutable(id)?.let {
            it.kind = kind
            true
        } ?: false

    public fun x(id: Long): Double = entities.mutable(id)?.x ?: 0.0

    public fun y(id: Long): Double = entities.mutable(id)?.y ?: 0.0

    public fun setPosition(
        id: Long,
        x: Double,
        y: Double,
    ): Boolean =
        entities.mutable(id)?.let {
            it.x = x
            it.y = y
            true
        } ?: false

    /** Teleport-free move: adds ([dx], [dy]) without collision resolution. */
    public fun translate(
        id: Long,
        dx: Double,
        dy: Double,
    ): Boolean =
        entities.mutable(id)?.let {
            it.x += dx
            it.y += dy
            if (dx != 0.0) it.facing = if (dx < 0.0) -1 else 1
            true
        } ?: false

    public fun vx(id: Long): Double = entities.mutable(id)?.vx ?: 0.0

    public fun vy(id: Long): Double = entities.mutable(id)?.vy ?: 0.0

    public fun setVelocity(
        id: Long,
        vx: Double,
        vy: Double,
    ): Boolean =
        entities.mutable(id)?.let {
            it.vx = vx
            it.vy = vy
            if (vx != 0.0) it.facing = if (vx < 0.0) -1 else 1
            true
        } ?: false

    /** Adds an impulse to velocity (knockback, jump pads, explosions). */
    public fun addVelocity(
        id: Long,
        dvx: Double,
        dvy: Double,
    ): Boolean =
        entities.mutable(id)?.let {
            it.vx += dvx
            it.vy += dvy
            true
        } ?: false

    public fun width(id: Long): Double = entities.mutable(id)?.width ?: 0.0

    public fun height(id: Long): Double = entities.mutable(id)?.height ?: 0.0

    public fun setSize(
        id: Long,
        width: Double,
        height: Double,
    ): Boolean =
        entities.mutable(id)?.let {
            it.width = width.coerceAtLeast(0.0)
            it.height = height.coerceAtLeast(0.0)
            true
        } ?: false

    public fun health(id: Long): Double = entities.mutable(id)?.health ?: 0.0

    public fun maxHealth(id: Long): Double = entities.mutable(id)?.maxHealth ?: 0.0

    /** Sets max health (at least 1) and clamps current health into range. */
    public fun setMaxHealth(
        id: Long,
        maxHealth: Double,
        refill: Boolean,
    ): Boolean =
        entities.mutable(id)?.let {
            it.maxHealth = maxHealth.coerceAtLeast(1.0)
            it.health = if (refill) it.maxHealth else it.health.coerceIn(0.0, it.maxHealth)
            true
        } ?: false

    public fun setHealth(
        id: Long,
        health: Double,
    ): Boolean =
        entities.mutable(id)?.let {
            it.health = health.coerceIn(0.0, it.maxHealth)
            true
        } ?: false

    /** Applies damage (negative amounts heal); returns remaining health. */
    public fun damage(
        id: Long,
        amount: Double,
    ): Double {
        val entity = entities.mutable(id) ?: return 0.0
        entity.health = (entity.health - amount).coerceIn(0.0, entity.maxHealth)
        return entity.health
    }

    public fun heal(
        id: Long,
        amount: Double,
    ): Double = damage(id, -amount)

    public fun sprite(id: Long): String = entities.mutable(id)?.sprite ?: ""

    public fun setSprite(
        id: Long,
        sprite: String,
    ): Boolean =
        entities.mutable(id)?.let {
            it.sprite = sprite
            true
        } ?: false

    public fun tag(id: Long): String = entities.mutable(id)?.tag ?: ""

    public fun setTag(
        id: Long,
        tag: String,
    ): Boolean =
        entities.mutable(id)?.let {
            it.tag = tag
            true
        } ?: false

    public fun hasTag(
        id: Long,
        tag: String,
    ): Boolean = entities.mutable(id)?.tag == tag

    public fun solid(id: Long): Boolean = entities.mutable(id)?.solid ?: false

    public fun setSolid(
        id: Long,
        solid: Boolean,
    ): Boolean =
        entities.mutable(id)?.let {
            it.solid = solid
            true
        } ?: false

    public fun gravityScale(id: Long): Double = entities.mutable(id)?.gravityScale ?: 0.0

    public fun setGravityScale(
        id: Long,
        scale: Double,
    ): Boolean =
        entities.mutable(id)?.let {
            it.gravityScale = scale
            true
        } ?: false

    public fun facing(id: Long): Int = entities.mutable(id)?.facing ?: 1

    public fun grounded(id: Long): Boolean = entities.mutable(id)?.grounded ?: false

    public fun ageTicks(id: Long): Long = entities.mutable(id)?.ageTicks ?: 0L

    /** Reads the script data bag; [RotValue.NullValue] when absent/dead. */
    public fun data(
        id: Long,
        key: String,
    ): RotValue = entities.mutable(id)?.data?.get(key) ?: RotValue.NullValue

    public fun hasData(
        id: Long,
        key: String,
    ): Boolean = entities.mutable(id)?.data?.containsKey(key) == true

    /** Writes the data bag (deep-copied, so later script mutation is safe). */
    public fun setData(
        id: Long,
        key: String,
        value: RotValue,
    ): Boolean =
        entities.mutable(id)?.let {
            it.data[key] = RotValues.deepCopy(value)
            true
        } ?: false

    public fun removeData(
        id: Long,
        key: String,
    ): Boolean = entities.mutable(id)?.data?.remove(key) != null

    /** Center distance between two entities; +infinity when either is dead. */
    public fun distance(
        a: Long,
        b: Long,
    ): Double {
        val first = entities.mutable(a) ?: return Double.POSITIVE_INFINITY
        val second = entities.mutable(b) ?: return Double.POSITIVE_INFINITY
        return hypot(first.x - second.x, first.y - second.y)
    }
}

/**
 * Input state with per-tick edges. The Kotlin shell feeds one
 * [GameInputFrame] per tick (real devices in the app, scripted frames in
 * tests/autopilots); scripts poll held/pressed/released, axes and mouse.
 * Key names are normalized to lowercase so "Space" and "space" agree.
 */
public class GameInput {
    private var held: Set<String> = emptySet()
    private var pressed: Set<String> = emptySet()
    private var released: Set<String> = emptySet()
    private var axes: Map<String, Double> = emptyMap()
    private var mouseButtonsHeld: Set<Int> = emptySet()
    private var mouseButtonsPressed: Set<Int> = emptySet()

    public var mouseX: Double = 0.0
        private set

    public var mouseY: Double = 0.0
        private set

    /** Installs [frame] as the current tick's input, computing edges. */
    public fun setFrame(frame: GameInputFrame) {
        val nowHeld = frame.keysDown.map { it.lowercase() }.toSet()
        pressed = nowHeld - held
        released = held - nowHeld
        held = nowHeld
        axes = frame.axes.mapValues { (_, value) -> value.coerceIn(-1.0, 1.0) }
        mouseButtonsPressed = frame.mouseButtons - mouseButtonsHeld
        mouseButtonsHeld = frame.mouseButtons
        mouseX = frame.mouseX
        mouseY = frame.mouseY
    }

    public fun keyDown(name: String): Boolean = name.lowercase() in held

    /** True only on the tick the key went down (jump, confirm, fire). */
    public fun keyPressed(name: String): Boolean = name.lowercase() in pressed

    /** True only on the tick the key came up (charged shots, menus). */
    public fun keyReleased(name: String): Boolean = name.lowercase() in released

    /** True when any of [names] is held (e.g. left/a). */
    public fun anyKeyDown(names: List<String>): Boolean = names.any { keyDown(it) }

    /**
     * Analog axis in -1..1. Falls back to the digital pair
     * ([negativeKey]/[positiveKey]) when the shell sent no analog value,
     * so keyboard-only shells and gamepads share one script code path.
     */
    public fun axis(
        name: String,
        negativeKey: String? = null,
        positiveKey: String? = null,
    ): Double {
        axes[name]?.let { return it }
        var value = 0.0
        if (negativeKey != null && keyDown(negativeKey)) value -= 1.0
        if (positiveKey != null && keyDown(positiveKey)) value += 1.0
        return value
    }

    public fun mouseDown(button: Int): Boolean = button in mouseButtonsHeld

    public fun mousePressed(button: Int): Boolean = button in mouseButtonsPressed

    /** Held key names, sorted, for HUD/debug rendering. */
    public fun heldKeys(): List<String> = held.sorted()

    internal fun reset() {
        held = emptySet()
        pressed = emptySet()
        released = emptySet()
        axes = emptyMap()
        mouseButtonsHeld = emptySet()
        mouseButtonsPressed = emptySet()
        mouseX = 0.0
        mouseY = 0.0
    }
}
