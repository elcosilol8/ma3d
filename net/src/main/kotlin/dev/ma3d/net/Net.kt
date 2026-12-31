package dev.ma3d.net

import dev.ma3d.math.Vec3

/**
 * Deterministic replication primitives: input frames, entity snapshots and
 * delta encoding. Transport is injected; the loopback transport below is for
 * tests and single-player. No sockets are opened by this module.
 */
public data class InputFrame(
    public val tick: Long,
    public val moveX: Float,
    public val moveZ: Float,
    public val yawRadians: Float,
    public val jump: Boolean,
    public val buttons: Int = 0,
) {
    init {
        require(tick >= 0) { "tick must be >= 0" }
    }
}

public data class EntitySnapshot(
    public val entityIndex: Int,
    public val position: Vec3,
    public val yawRadians: Float,
    public val health: Int,
)

public data class WorldSnapshot(
    public val tick: Long,
    public val entities: List<EntitySnapshot>,
) {
    init {
        require(entities.map { it.entityIndex }.distinct().size == entities.size) {
            "duplicate entity in snapshot"
        }
    }

    public fun byIndex(): Map<Int, EntitySnapshot> = entities.associateBy { it.entityIndex }
}

/** Delta between two snapshots: changed/added entities plus removed indices. */
public data class SnapshotDelta(
    public val fromTick: Long,
    public val toTick: Long,
    public val changed: List<EntitySnapshot>,
    public val removed: List<Int>,
)

public object SnapshotCodec {
    public fun diff(
        from: WorldSnapshot,
        to: WorldSnapshot,
    ): SnapshotDelta {
        val before = from.byIndex()
        val after = to.byIndex()
        val changed =
            to.entities
                .filter { before[it.entityIndex] != it }
                .sortedBy { it.entityIndex }
        val removed = before.keys.filter { it !in after }.sorted()
        return SnapshotDelta(from.tick, to.tick, changed, removed)
    }

    public fun apply(
        base: WorldSnapshot,
        delta: SnapshotDelta,
    ): WorldSnapshot {
        require(base.tick == delta.fromTick) { "delta base tick mismatch" }
        val merged = base.byIndex().toMutableMap()
        delta.removed.forEach { merged.remove(it) }
        delta.changed.forEach { merged[it.entityIndex] = it }
        return WorldSnapshot(delta.toTick, merged.values.sortedBy { it.entityIndex })
    }

    /** Compact deterministic text encoding, one entity per line, sorted. */
    public fun encode(snapshot: WorldSnapshot): String {
        val lines = mutableListOf("ma3d-snapshot v1 tick=${snapshot.tick}")
        for (entity in snapshot.entities.sortedBy { it.entityIndex }) {
            val p = entity.position
            lines.add("${entity.entityIndex} ${p.x} ${p.y} ${p.z} ${entity.yawRadians} ${entity.health}")
        }
        return lines.joinToString("\n") + "\n"
    }

    public fun decode(text: String): WorldSnapshot {
        val lines = text.lines().filter { it.isNotBlank() }
        require(lines.isNotEmpty()) { "empty snapshot" }
        val header = lines.first()
        require(header.startsWith("ma3d-snapshot v1 tick=")) { "bad snapshot header" }
        val tick =
            header.removePrefix("ma3d-snapshot v1 tick=").toLongOrNull()
                ?: throw IllegalArgumentException("bad snapshot tick")
        val entities =
            lines.drop(1).map { line ->
                val parts = line.split(" ")
                require(parts.size == 6) { "bad snapshot line: $line" }
                EntitySnapshot(
                    entityIndex = parts[0].toInt(),
                    position = Vec3(parts[1].toFloat(), parts[2].toFloat(), parts[3].toFloat()),
                    yawRadians = parts[4].toFloat(),
                    health = parts[5].toInt(),
                )
            }
        return WorldSnapshot(tick, entities)
    }
}

/** In-memory transport with fixed latency in ticks, for tests and replay. */
public class LoopbackTransport<T>(
    public val latencyTicks: Long = 0,
) {
    private data class Packet<U>(
        val deliverAtTick: Long,
        val sequence: Long,
        val payload: U,
    )

    private val queue = mutableListOf<Packet<T>>()
    private var sequence: Long = 0

    public fun send(
        nowTick: Long,
        payload: T,
    ) {
        queue.add(Packet(nowTick + latencyTicks, sequence++, payload))
    }

    /** Payloads due at [nowTick], in send order. */
    public fun poll(nowTick: Long): List<T> {
        val due = queue.filter { it.deliverAtTick <= nowTick }.sortedBy { it.sequence }
        queue.removeAll(due.toSet())
        return due.map { it.payload }
    }

    public val pendingCount: Int get() = queue.size
}

/**
 * Client-side input buffer for lockstep/replay: frames must arrive in tick
 * order; gaps are reported instead of silently filled.
 */
public class InputBuffer {
    private val frames = sortedMapOf<Long, InputFrame>()

    public fun offer(frame: InputFrame): Boolean {
        if (frame.tick in frames) return false
        frames[frame.tick] = frame
        return true
    }

    public fun frameAt(tick: Long): InputFrame? = frames[tick]

    public fun missingTicks(
        fromTick: Long,
        toTick: Long,
    ): List<Long> = (fromTick..toTick).filter { it !in frames }

    public fun pruneBefore(tick: Long) {
        frames.keys.removeAll { it < tick }
    }
}
