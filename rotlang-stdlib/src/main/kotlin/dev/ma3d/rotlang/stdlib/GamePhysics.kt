package dev.ma3d.rotlang.stdlib

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Deterministic AABB physics for Rotlang games: gravity, velocity
 * integration, axis-separated solid resolution, trigger overlaps and
 * raycasts. This is the "heavy system" side of the Ma3d split — Kotlin
 * integrates and resolves, the script decides what collisions *mean*
 * (damage, pickups, bounce) by reading [collisions] after [step].
 *
 * Coordinates are pixels, y grows downward (screen convention), positions
 * are AABB centers. Integration is semi-implicit Euler with optional
 * substeps; the same input sequence always produces bit-identical state,
 * which is what the deterministic replay/hash tests rely on.
 *
 * Resolution model: a moving entity is pushed out of solid entities along
 * the axis it just moved on, and its velocity on that axis is zeroed.
 * Non-solid entities never block; their overlaps are reported as trigger
 * [CollisionPair]s. Two dynamic solids resolve only the mover (the other
 * is treated as immovable for that contact) — scripts that want pushing
 * read the contact and apply velocity themselves.
 */
public class GamePhysics(
    private val entities: GameEntities,
) {
    /** World gravity in px/s^2. Default is platformer gravity; top-down games set (0, 0). */
    public var gravityX: Double = 0.0
        private set

    public var gravityY: Double = DEFAULT_GRAVITY_Y
        private set

    /** Substeps per [step]; more substeps reduce tunneling at high speed. */
    public var substeps: Int = 1
        private set

    private var bounds: DoubleArray? = null
    private var lastCollisions: List<CollisionPair> = emptyList()

    public fun setGravity(
        x: Double,
        y: Double,
    ) {
        gravityX = x
        gravityY = y
    }

    public fun setSubsteps(count: Int) {
        substeps = count.coerceIn(1, MAX_SUBSTEPS)
    }

    /** Confines entity centers+AABB inside the rect; null clears the bounds. */
    public fun setBounds(
        x: Double,
        y: Double,
        width: Double,
        height: Double,
    ) {
        bounds = doubleArrayOf(x, y, width, height)
    }

    public fun clearBounds() {
        bounds = null
    }

    public fun hasBounds(): Boolean = bounds != null

    /** Contacts recorded by the most recent [step], in deterministic order. */
    public fun collisions(): List<CollisionPair> = lastCollisions

    /** True when [id] touched any entity of [kind] in the last step. */
    public fun collidedWith(
        id: Long,
        kind: String,
    ): Boolean =
        lastCollisions.any { pair ->
            (pair.a == id && entities.mutable(pair.b)?.kind == kind) ||
                (pair.b == id && entities.mutable(pair.a)?.kind == kind)
        }

    /** Ids [id] touched in the last step (blocking or trigger), ascending. */
    public fun contactsOf(id: Long): List<Long> =
        lastCollisions
            .flatMap { pair ->
                when (id) {
                    pair.a -> listOf(pair.b)
                    pair.b -> listOf(pair.a)
                    else -> emptyList()
                }
            }.distinct()
            .sorted()

    /** AABB overlap test between two entities; false when either is dead. */
    public fun overlaps(
        a: Long,
        b: Long,
    ): Boolean {
        val first = entities.mutable(a) ?: return false
        val second = entities.mutable(b) ?: return false
        return aabbOverlaps(first, second)
    }

    /** True when point ([x], [y]) is inside entity [id]'s AABB. */
    public fun pointInEntity(
        id: Long,
        x: Double,
        y: Double,
    ): Boolean {
        val entity = entities.mutable(id) ?: return false
        return abs(x - entity.x) <= entity.width / 2.0 &&
            abs(y - entity.y) <= entity.height / 2.0
    }

    /** All currently overlapping pairs (trigger view), sorted by (a, b). */
    public fun overlapPairs(): List<Pair<Long, Long>> {
        val all = entities.mutableAll()
        val pairs = mutableListOf<Pair<Long, Long>>()
        for (i in all.indices) {
            for (j in i + 1 until all.size) {
                if (aabbOverlaps(all[i], all[j])) pairs += all[i].id to all[j].id
            }
        }
        return pairs
    }

    /**
     * Advances the world by [dt] seconds: gravity, movement, solid
     * resolution, bounds, aging, and contact recording. Returns the
     * contacts (also available via [collisions]).
     */
    public fun step(dt: Double): List<CollisionPair> {
        val contacts = LinkedHashMap<Pair<Long, Long>, CollisionPair>()
        val stepDt = dt / substeps
        for (entity in entities.mutableAll()) entity.grounded = false
        repeat(substeps) {
            for (entity in entities.mutableAll()) {
                entity.vx += gravityX * entity.gravityScale * stepDt
                entity.vy += gravityY * entity.gravityScale * stepDt
                moveAxis(entity, stepDt, horizontal = true, contacts)
                moveAxis(entity, stepDt, horizontal = false, contacts)
                clampToBounds(entity)
                if (entity.vx != 0.0) entity.facing = if (entity.vx < 0.0) -1 else 1
            }
        }
        for (entity in entities.mutableAll()) entity.ageTicks++
        recordTriggerOverlaps(contacts)
        lastCollisions = contacts.values.sortedWith(compareBy({ it.a }, { it.b }))
        return lastCollisions
    }

    private fun moveAxis(
        entity: GameEntities.MutableEntity,
        dt: Double,
        horizontal: Boolean,
        contacts: MutableMap<Pair<Long, Long>, CollisionPair>,
    ) {
        if (horizontal) {
            entity.x += entity.vx * dt
        } else {
            entity.y += entity.vy * dt
        }
        for (other in entities.mutableAll()) {
            if (other.id == entity.id || !other.solid) continue
            if (!aabbOverlaps(entity, other)) continue
            resolveAxis(entity, other, horizontal, contacts)
        }
    }

    private fun resolveAxis(
        entity: GameEntities.MutableEntity,
        other: GameEntities.MutableEntity,
        horizontal: Boolean,
        contacts: MutableMap<Pair<Long, Long>, CollisionPair>,
    ) {
        val overlapX = (entity.width + other.width) / 2.0 - abs(entity.x - other.x)
        val overlapY = (entity.height + other.height) / 2.0 - abs(entity.y - other.y)
        if (overlapX <= 0.0 || overlapY <= 0.0) return
        var normalX = 0.0
        var normalY = 0.0
        var depth = 0.0
        if (horizontal) {
            val direction = if (entity.x < other.x) -1.0 else 1.0
            entity.x += direction * overlapX
            if ((direction < 0.0 && entity.vx > 0.0) || (direction > 0.0 && entity.vx < 0.0)) {
                entity.vx = 0.0
            }
            normalX = direction
            depth = overlapX
        } else {
            val direction = if (entity.y < other.y) -1.0 else 1.0
            entity.y += direction * overlapY
            if (direction < 0.0) entity.grounded = true
            if ((direction < 0.0 && entity.vy > 0.0) || (direction > 0.0 && entity.vy < 0.0)) {
                entity.vy = 0.0
            }
            normalY = direction
            depth = overlapY
        }
        val key = min(entity.id, other.id) to max(entity.id, other.id)
        contacts[key] =
            CollisionPair(
                a = entity.id,
                b = other.id,
                normalX = normalX,
                normalY = normalY,
                depth = depth,
                blocking = true,
            )
    }

    private fun clampToBounds(entity: GameEntities.MutableEntity) {
        val rect = bounds ?: return
        val minX = rect[0] + entity.width / 2.0
        val maxX = rect[0] + rect[2] - entity.width / 2.0
        val minY = rect[1] + entity.height / 2.0
        val maxY = rect[1] + rect[3] - entity.height / 2.0
        if (entity.x < minX) {
            entity.x = minX
            if (entity.vx < 0.0) entity.vx = 0.0
        }
        if (entity.x > maxX) {
            entity.x = maxX
            if (entity.vx > 0.0) entity.vx = 0.0
        }
        if (entity.y < minY) {
            entity.y = minY
            if (entity.vy < 0.0) entity.vy = 0.0
        }
        if (entity.y > maxY) {
            entity.y = maxY
            if (entity.vy > 0.0) {
                entity.vy = 0.0
                entity.grounded = true
            }
        }
    }

    private fun recordTriggerOverlaps(contacts: MutableMap<Pair<Long, Long>, CollisionPair>) {
        for ((a, b) in overlapPairs()) {
            val key = a to b
            if (key in contacts) continue
            val first = entities.mutable(a) ?: continue
            val second = entities.mutable(b) ?: continue
            val overlapX = (first.width + second.width) / 2.0 - abs(first.x - second.x)
            val overlapY = (first.height + second.height) / 2.0 - abs(first.y - second.y)
            val alongX = overlapX < overlapY
            contacts[key] =
                CollisionPair(
                    a = a,
                    b = b,
                    normalX = if (alongX) (if (first.x < second.x) -1.0 else 1.0) else 0.0,
                    normalY = if (alongX) 0.0 else (if (first.y < second.y) -1.0 else 1.0),
                    depth = min(overlapX, overlapY),
                    blocking = false,
                )
        }
    }

    /**
     * Casts a ray from ([originX], [originY]) along ([dirX], [dirY]) up to
     * [maxDistance] and returns the nearest AABB hit (slab method).
     * [ignoreId] excludes the shooter; [kind] restricts targets when
     * non-null; [solidsOnly] restricts to solid entities (line of sight).
     */
    public fun raycast(
        originX: Double,
        originY: Double,
        dirX: Double,
        dirY: Double,
        maxDistance: Double,
        ignoreId: Long = -1L,
        kind: String? = null,
        solidsOnly: Boolean = false,
    ): RayHit {
        val length = hypot(dirX, dirY)
        if (length == 0.0 || maxDistance <= 0.0) return RayHit.miss(originX, originY)
        val dx = dirX / length
        val dy = dirY / length
        var best: RayHit = RayHit.miss(originX, originY)
        for (entity in entities.mutableAll()) {
            if (entity.id == ignoreId) continue
            if (kind != null && entity.kind != kind) continue
            if (solidsOnly && !entity.solid) continue
            val hit = rayVsAabb(entity, originX, originY, dx, dy) ?: continue
            if (hit.distance <= maxDistance && hit.distance < best.distance) best = hit
        }
        return best
    }

    private fun rayVsAabb(
        entity: GameEntities.MutableEntity,
        originX: Double,
        originY: Double,
        dx: Double,
        dy: Double,
    ): RayHit? {
        val minX = entity.x - entity.width / 2.0
        val maxX = entity.x + entity.width / 2.0
        val minY = entity.y - entity.height / 2.0
        val maxY = entity.y + entity.height / 2.0
        var tMin = 0.0
        var tMax = Double.POSITIVE_INFINITY
        var normalX = 0.0
        var normalY = 0.0
        if (abs(dx) < EPSILON) {
            if (originX < minX || originX > maxX) return null
        } else {
            var t1 = (minX - originX) / dx
            var t2 = (maxX - originX) / dx
            var sign = -1.0
            if (t1 > t2) {
                val swap = t1
                t1 = t2
                t2 = swap
                sign = 1.0
            }
            if (t1 > tMin) {
                tMin = t1
                normalX = sign
                normalY = 0.0
            }
            tMax = min(tMax, t2)
            if (tMin > tMax) return null
        }
        if (abs(dy) < EPSILON) {
            if (originY < minY || originY > maxY) return null
        } else {
            var t1 = (minY - originY) / dy
            var t2 = (maxY - originY) / dy
            var sign = -1.0
            if (t1 > t2) {
                val swap = t1
                t1 = t2
                t2 = swap
                sign = 1.0
            }
            if (t1 > tMin) {
                tMin = t1
                normalX = 0.0
                normalY = sign
            }
            tMax = min(tMax, t2)
            if (tMin > tMax) return null
        }
        return RayHit(
            hit = true,
            entityId = entity.id,
            distance = tMin,
            x = originX + dx * tMin,
            y = originY + dy * tMin,
            normalX = normalX,
            normalY = normalY,
        )
    }

    private fun aabbOverlaps(
        a: GameEntities.MutableEntity,
        b: GameEntities.MutableEntity,
    ): Boolean =
        abs(a.x - b.x) * 2.0 < a.width + b.width &&
            abs(a.y - b.y) * 2.0 < a.height + b.height

    internal fun reset() {
        gravityX = 0.0
        gravityY = DEFAULT_GRAVITY_Y
        substeps = 1
        bounds = null
        lastCollisions = emptyList()
    }

    public companion object {
        /** Platformer gravity in px/s^2 (about 0.92k, tuned for 60 Hz ticks). */
        public const val DEFAULT_GRAVITY_Y: Double = 920.0

        public const val MAX_SUBSTEPS: Int = 16

        private const val EPSILON: Double = 1e-12
    }
}
