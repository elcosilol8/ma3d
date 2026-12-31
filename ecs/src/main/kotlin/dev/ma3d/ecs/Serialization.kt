package dev.ma3d.ecs

import kotlin.reflect.KClass

/**
 * World serialisation to a deterministic text format.
 *
 * Components are encoded through registered [ComponentCodec]s (the game
 * owns its component types, so it owns their codecs). Output is sorted by
 * entity index and component type name, making saves diffable and hashes
 * stable. Format, one entity per line:
 *
 *   entity <index>
 *     <typeName>=<encoded>
 *
 * Encoded payloads are escaped (backslash, newline, '=') so arbitrary
 * strings round-trip.
 */

public interface ComponentCodec<T : Component> {
    public val type: KClass<T>

    /** Stable name written to the save; defaults to the qualified class name. */
    public val typeName: String
        get() = type.qualifiedName ?: type.simpleName ?: "unknown"

    public fun encode(component: T): String

    public fun decode(data: String): T
}

/** Codec from two lambdas, for quick registration. */
public class LambdaCodec<T : Component>(
    public override val type: KClass<T>,
    public override val typeName: String,
    private val encoder: (T) -> String,
    private val decoder: (String) -> T,
) : ComponentCodec<T> {
    public override fun encode(component: T): String = encoder(component)

    public override fun decode(data: String): T = decoder(data)
}

public class WorldSerializer {
    private val codecsByType: MutableMap<KClass<*>, ComponentCodec<*>> = mutableMapOf()
    private val codecsByName: MutableMap<String, ComponentCodec<*>> = mutableMapOf()

    public fun <T : Component> register(codec: ComponentCodec<T>): ComponentCodec<T> {
        require(codec.type !in codecsByType) {
            "duplicate codec for ${codec.typeName}"
        }
        require(codec.typeName !in codecsByName) {
            "duplicate codec name ${codec.typeName}"
        }
        codecsByType[codec.type] = codec
        codecsByName[codec.typeName] = codec
        return codec
    }

    public inline fun <reified T : Component> register(
        typeName: String,
        noinline encoder: (T) -> String,
        noinline decoder: (String) -> T,
    ): ComponentCodec<T> = register(LambdaCodec(T::class, typeName, encoder, decoder))

    public fun registeredTypes(): List<KClass<*>> = codecsByType.keys.toList()

    /**
     * Serialises [world]. Entities with no registered components are still
     * written (empty entity lines) so indices round-trip. Unregistered
     * component types present in the world are skipped silently only when
     * they are not in [knownTypes]; pass knownTypes to detect data loss.
     */
    public fun serialize(
        world: World,
        knownTypes: List<KClass<*>> = registeredTypes(),
    ): String {
        val builder = StringBuilder()
        builder.append(HEADER).append('\n')
        for (entity in world.entities()) {
            builder.append("entity ").append(entity.index).append('\n')
            val components = mutableListOf<Pair<String, String>>()
            for (type in knownTypes) {
                @Suppress("UNCHECKED_CAST")
                val component = world.get(entity, type as KClass<Component>) ?: continue
                val codec =
                    codecsByType[type]
                        ?: throw IllegalStateException(
                            "no codec registered for ${type.qualifiedName}",
                        )

                @Suppress("UNCHECKED_CAST")
                val encoded = (codec as ComponentCodec<Component>).encode(component)
                components.add(codec.typeName to escape(encoded))
            }
            for ((name, encoded) in components.sortedBy { it.first }) {
                builder
                    .append("  ")
                    .append(name)
                    .append('=')
                    .append(encoded)
                    .append('\n')
            }
        }
        return builder.toString()
    }

    /**
     * Deserialises into a fresh [World]. Entity indices are recreated in
     * ascending order; gaps are filled with empty entities so indices match
     * the original world.
     */
    public fun deserialize(data: String): World {
        val world = World()
        val lines = data.lines()
        require(lines.isNotEmpty() && lines.first().trim() == HEADER) {
            "invalid world save header"
        }
        var current: Entity? = null
        var nextExpectedIndex = 0
        for (rawLine in lines.drop(1)) {
            if (rawLine.isBlank()) continue
            if (rawLine.startsWith("entity ")) {
                val index = rawLine.removePrefix("entity ").trim().toInt()
                require(index >= nextExpectedIndex) {
                    "entity indices must be ascending, got $index after $nextExpectedIndex"
                }
                while (nextExpectedIndex < index) {
                    world.createEntity()
                    nextExpectedIndex++
                }
                current = world.createEntity()
                check(current.index == index) { "entity index mismatch" }
                nextExpectedIndex = index + 1
            } else {
                val entity =
                    current
                        ?: throw IllegalArgumentException("component line before entity")
                val trimmed = rawLine.trim()
                val separator = trimmed.indexOf('=')
                require(separator > 0) { "invalid component line: $rawLine" }
                val typeName = trimmed.substring(0, separator)
                val encoded = unescape(trimmed.substring(separator + 1))
                val codec =
                    codecsByName[typeName]
                        ?: throw IllegalArgumentException("unknown component type: $typeName")
                world.set(entity, codec.decode(encoded))
            }
        }
        return world
    }

    /** FNV-1a hash of the serialised form; stable across runs. */
    public fun stateHash(world: World): Long {
        val text = serialize(world)
        var hash = -3750763034362895579L
        for (char in text) {
            hash = hash xor char.code.toLong()
            hash *= 1099511628211L
        }
        return hash
    }

    public companion object {
        public const val HEADER: String = "ma3d-world-v1"

        public fun escape(text: String): String =
            text
                .replace("\\", "\\\\")
                .replace("\n", "\\n")
                .replace("\r", "\\r")

        public fun unescape(text: String): String {
            val builder = StringBuilder()
            var i = 0
            while (i < text.length) {
                val char = text[i]
                if (char == '\\' && i + 1 < text.length) {
                    when (text[i + 1]) {
                        'n' -> builder.append('\n')
                        'r' -> builder.append('\r')
                        '\\' -> builder.append('\\')
                        else -> {
                            builder.append(char)
                            builder.append(text[i + 1])
                        }
                    }
                    i += 2
                } else {
                    builder.append(char)
                    i++
                }
            }
            return builder.toString()
        }
    }
}

/**
 * Spatial hash index over entity positions supplied by the caller.
 * Supports radius and nearest-neighbour queries with deterministic results
 * (sorted by distance, then entity index).
 */
public class SpatialIndex(
    public val cellSize: Float = 4f,
) {
    private data class CellKey(
        val x: Int,
        val y: Int,
        val z: Int,
    )

    private val positions: MutableMap<Entity, Triple<Float, Float, Float>> = mutableMapOf()
    private val cells: MutableMap<CellKey, MutableSet<Entity>> = mutableMapOf()

    init {
        require(cellSize.isFinite() && cellSize > 0f) {
            "cellSize must be > 0, got $cellSize"
        }
    }

    private fun cellOf(
        x: Float,
        y: Float,
        z: Float,
    ): CellKey =
        CellKey(
            kotlin.math.floor(x / cellSize).toInt(),
            kotlin.math.floor(y / cellSize).toInt(),
            kotlin.math.floor(z / cellSize).toInt(),
        )

    public fun insert(
        entity: Entity,
        x: Float,
        y: Float,
        z: Float,
    ) {
        remove(entity)
        positions[entity] = Triple(x, y, z)
        cells.getOrPut(cellOf(x, y, z)) { mutableSetOf() }.add(entity)
    }

    public fun update(
        entity: Entity,
        x: Float,
        y: Float,
        z: Float,
    ) {
        insert(entity, x, y, z)
    }

    public fun remove(entity: Entity): Boolean {
        val position = positions.remove(entity) ?: return false
        val cell = cellOf(position.first, position.second, position.third)
        cells[cell]?.remove(entity)
        return true
    }

    public fun clear() {
        positions.clear()
        cells.clear()
    }

    public val size: Int get() = positions.size

    public fun contains(entity: Entity): Boolean = entity in positions

    /** Entities within [radius] of the point, sorted by (distance, index). */
    public fun queryRadius(
        x: Float,
        y: Float,
        z: Float,
        radius: Float,
    ): List<Pair<Entity, Float>> {
        require(radius.isFinite() && radius >= 0f) { "radius must be >= 0" }
        val cellRadius = kotlin.math.ceil(radius / cellSize).toInt()
        val centre = cellOf(x, y, z)
        val results = mutableListOf<Pair<Entity, Float>>()
        for (dx in -cellRadius..cellRadius) {
            for (dy in -cellRadius..cellRadius) {
                for (dz in -cellRadius..cellRadius) {
                    val cell = CellKey(centre.x + dx, centre.y + dy, centre.z + dz)
                    val entities = cells[cell] ?: continue
                    for (entity in entities) {
                        val position = positions.getValue(entity)
                        val ddx = position.first - x
                        val ddy = position.second - y
                        val ddz = position.third - z
                        val distance = kotlin.math.sqrt(ddx * ddx + ddy * ddy + ddz * ddz)
                        if (distance <= radius) {
                            results.add(entity to distance)
                        }
                    }
                }
            }
        }
        return results.sortedWith(
            compareBy<Pair<Entity, Float>> { it.second }.thenBy { it.first.index },
        )
    }

    /** Nearest entity to the point (expanding search), or null when empty. */
    public fun nearest(
        x: Float,
        y: Float,
        z: Float,
        maxRadius: Float = 1000f,
    ): Entity? {
        require(maxRadius > 0f) { "maxRadius must be > 0" }
        if (positions.isEmpty()) return null
        var radius = cellSize
        while (radius <= maxRadius) {
            val results = queryRadius(x, y, z, radius)
            if (results.isNotEmpty()) return results.first().first
            radius *= 2f
        }
        return queryRadius(x, y, z, maxRadius).firstOrNull()?.first
    }

    /** Rebuilds the index from a world and a position extractor. */
    public fun rebuild(
        world: World,
        positionOf: (Entity) -> Triple<Float, Float, Float>?,
    ) {
        clear()
        for (entity in world.entities()) {
            val position = positionOf(entity) ?: continue
            insert(entity, position.first, position.second, position.third)
        }
    }
}
