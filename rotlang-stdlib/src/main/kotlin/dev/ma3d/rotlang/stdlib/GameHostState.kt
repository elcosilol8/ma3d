package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.RotJson
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues

/**
 * Scene state: current/previous scene, a push/pop stack for overlays
 * (pause menu over gameplay), and a persistent key-value store that
 * survives scene changes. The script owns what a scene *does* (its
 * enter/tick/draw functions, usually registered with a trailing-lambda
 * DSL); the host only tracks where the game is, so HUD, save games and
 * hot reload all agree on the current scene.
 */
public class GameScenes {
    public var current: String = ""
        private set

    public var previous: String = ""
        private set

    /** Ticks spent in [current] since it became active. */
    public var ageTicks: Long = 0L
        private set

    private val stack: MutableList<String> = mutableListOf()
    private val persistent: LinkedHashMap<String, RotValue> = LinkedHashMap()

    /** Switches to [name]; returns false when already there. */
    public fun go(name: String): Boolean {
        if (name == current) return false
        previous = current
        current = name
        ageTicks = 0L
        return true
    }

    /** Pushes [name] as an overlay scene, remembering the one below. */
    public fun push(name: String) {
        if (current.isNotEmpty()) stack += current
        previous = current
        current = name
        ageTicks = 0L
    }

    /** Pops back to the scene below the overlay; returns it ("" if none). */
    public fun pop(): String {
        val below = if (stack.isEmpty()) "" else stack.removeAt(stack.size - 1)
        previous = current
        current = below
        ageTicks = 0L
        return below
    }

    public fun stackDepth(): Int = stack.size

    public fun stack(): List<String> = stack.toList()

    internal fun advanceTick() {
        ageTicks++
    }

    /** Persistent store: survives scene changes and hot reload. */
    public fun persistSet(
        key: String,
        value: RotValue,
    ) {
        persistent[key] = RotValues.deepCopy(value)
    }

    public fun persistGet(
        key: String,
        fallback: RotValue,
    ): RotValue = persistent[key]?.let { RotValues.deepCopy(it) } ?: fallback

    public fun persistHas(key: String): Boolean = key in persistent

    public fun persistRemove(key: String): Boolean = persistent.remove(key) != null

    public fun persistentKeys(): List<String> = persistent.keys.sorted()

    public fun persistentSnapshot(): Map<String, RotValue> = persistent.mapValues { RotValues.deepCopy(it.value) }

    internal fun restore(
        restoredCurrent: String,
        restoredPrevious: String,
        restoredStack: List<String>,
        restoredPersistent: Map<String, RotValue>,
    ) {
        current = restoredCurrent
        previous = restoredPrevious
        stack.clear()
        stack += restoredStack
        persistent.clear()
        persistent.putAll(restoredPersistent.mapValues { RotValues.deepCopy(it.value) })
        ageTicks = 0L
    }

    internal fun reset() {
        current = ""
        previous = ""
        ageTicks = 0L
        stack.clear()
        persistent.clear()
    }
}

/**
 * Versioned key-value save game. Scripts store plain Rotlang values
 * (score, level, unlocks, settings); the host encodes them as canonical
 * JSON with a format tag and schema version, sorted keys, so exports are
 * byte-stable for the same content. Importing a newer schema than the
 * game declares is rejected (returns false, state untouched); older
 * schemas load and the script migrates missing keys with fallbacks.
 */
public class GameSave {
    private val data: LinkedHashMap<String, RotValue> = LinkedHashMap()

    /** Schema version the game writes; set once at startup. */
    public var version: Int = 1
        private set

    /** Schema version of the last imported save (0 = never imported). */
    public var loadedVersion: Int = 0
        private set

    public fun setVersion(newVersion: Int) {
        version = newVersion.coerceAtLeast(1)
    }

    public fun set(
        key: String,
        value: RotValue,
    ) {
        data[key] = RotValues.deepCopy(value)
    }

    public fun get(
        key: String,
        fallback: RotValue,
    ): RotValue = data[key]?.let { RotValues.deepCopy(it) } ?: fallback

    public fun has(key: String): Boolean = key in data

    public fun remove(key: String): Boolean = data.remove(key) != null

    public fun clear() {
        data.clear()
    }

    public fun keys(): List<String> = data.keys.sorted()

    public fun size(): Int = data.size

    public fun snapshot(): Map<String, RotValue> = data.mapValues { RotValues.deepCopy(it.value) }

    /** Canonical export: `{"data":{...},"format":"ma3d-save","version":N}`. */
    public fun export(): String {
        val sortedData = LinkedHashMap<String, RotValue>()
        for (key in data.keys.sorted()) sortedData[key] = data.getValue(key)
        val root =
            RotValue.MapValue(
                linkedMapOf(
                    "data" to RotValue.MapValue(sortedData),
                    "format" to RotValue.StringValue(FORMAT),
                    "version" to RotValue.IntValue(version.toLong()),
                ),
            )
        return RotJson.stringify(root)
    }

    /**
     * Imports [text] produced by [export]. Returns false (leaving current
     * data untouched) on malformed JSON, wrong format tag, or a schema
     * version newer than [version].
     */
    public fun import(text: String): Boolean {
        val parsed = RotJson.parse(text)
        val root = (parsed as? RotJson.ParseResult.Ok)?.value as? RotValue.MapValue ?: return false
        val format = (root.entries["format"] as? RotValue.StringValue)?.value ?: return false
        if (format != FORMAT) return false
        val fileVersion = (root.entries["version"] as? RotValue.IntValue)?.value ?: return false
        if (fileVersion > version || fileVersion < 1) return false
        val entries = (root.entries["data"] as? RotValue.MapValue)?.entries ?: return false
        data.clear()
        for ((key, value) in entries) data[key] = RotValues.deepCopy(value)
        loadedVersion = fileVersion.toInt()
        return true
    }

    internal fun restore(
        restoredData: Map<String, RotValue>,
        restoredVersion: Int,
    ) {
        data.clear()
        data.putAll(restoredData.mapValues { RotValues.deepCopy(it.value) })
        version = restoredVersion.coerceAtLeast(1)
    }

    internal fun reset() {
        data.clear()
        version = 1
        loadedVersion = 0
    }

    public companion object {
        public const val FORMAT: String = "ma3d-save"
    }
}

/**
 * Game clock and named timers. Time only advances when the shell ticks
 * (fixed dt in tests, frame dt in the app), never from the wall clock,
 * so timers fire on exact, replayable ticks. A timer set for `d` seconds
 * fires during the first [advance] that brings its remaining time to
 * zero; [fired] is true only for that tick.
 */
public class GameClock {
    public var tick: Long = 0L
        private set

    public var timeSeconds: Double = 0.0
        private set

    /** Dt of the most recent [advance]. */
    public var deltaTime: Double = 0.0
        private set

    private val timers: LinkedHashMap<String, GameTimer> = LinkedHashMap()
    private var firedThisTick: Set<String> = emptySet()

    /** Advances one tick by [dt] seconds, firing due timers. */
    public fun advance(dt: Double) {
        tick++
        deltaTime = dt
        timeSeconds += dt
        val fired = mutableSetOf<String>()
        for ((name, timer) in timers.toList()) {
            var remaining = timer.remaining - dt
            var fireCount = timer.fireCount
            // Epsilon: 15 ticks of 1/60 must fire a 0.25s timer exactly,
            // despite binary floating-point accumulation.
            if (remaining <= 1e-9) {
                fired += name
                fireCount++
                remaining =
                    if (timer.repeat && timer.duration > 0.0) {
                        // Keep phase: a 0.5s timer at dt=0.3 fires at
                        // 0.6, 1.2, ... not drifting by the overshoot.
                        remaining + timer.duration
                    } else {
                        0.0
                    }
                if (!timer.repeat) {
                    timers[name] = timer.copy(remaining = 0.0, fireCount = fireCount)
                    continue
                }
            }
            timers[name] = timer.copy(remaining = remaining, fireCount = fireCount)
        }
        firedThisTick = fired
    }

    /** Sets (or replaces) a countdown; duration clamps to >= 0. */
    public fun setTimer(
        name: String,
        durationSeconds: Double,
        repeat: Boolean,
    ) {
        val duration = durationSeconds.coerceAtLeast(0.0)
        timers[name] = GameTimer(name, duration, duration, repeat, fireCount = 0L)
    }

    /** True only during the tick [name] fired. */
    public fun fired(name: String): Boolean = name in firedThisTick

    /** Names of timers that fired this tick, sorted. */
    public fun firedTimers(): List<String> = firedThisTick.sorted()

    /** Seconds until [name] fires; -1 when no such timer exists. */
    public fun remaining(name: String): Double = timers[name]?.remaining ?: -1.0

    /** 0..1 progress toward firing; 1 when fired/absent-duration. */
    public fun progress(name: String): Double {
        val timer = timers[name] ?: return 0.0
        if (timer.duration <= 0.0) return 1.0
        return (1.0 - timer.remaining / timer.duration).coerceIn(0.0, 1.0)
    }

    public fun active(name: String): Boolean = timers[name]?.let { it.repeat || it.remaining > 0.0 } ?: false

    public fun fireCount(name: String): Long = timers[name]?.fireCount ?: 0L

    public fun cancel(name: String): Boolean = timers.remove(name) != null

    public fun timerNames(): List<String> = timers.keys.sorted()

    public fun timersSnapshot(): List<GameTimer> = timers.values.toList()

    internal fun restore(
        restoredTick: Long,
        restoredTime: Double,
        restoredTimers: List<GameTimer>,
    ) {
        tick = restoredTick
        timeSeconds = restoredTime
        deltaTime = 0.0
        timers.clear()
        for (timer in restoredTimers) timers[timer.name] = timer
        firedThisTick = emptySet()
    }

    internal fun reset() {
        tick = 0L
        timeSeconds = 0.0
        deltaTime = 0.0
        timers.clear()
        firedThisTick = emptySet()
    }
}

/**
 * Seeded RNG with named independent streams ("spawn", "loot", "ai"):
 * drawing from one stream never perturbs another, so adding a loot roll
 * cannot change enemy spawn positions in a replay. SplitMix64 core, the
 * same generator family as the stdlib `rand*` functions; stream state is
 * part of snapshots and the state hash.
 */
public class GameRng(
    seed: Long = DEFAULT_SEED,
) {
    private var baseSeed: Long = seed
    private val states: LinkedHashMap<String, Long> = LinkedHashMap()

    /** Reseeds every stream (existing stream states are dropped). */
    public fun seed(newSeed: Long) {
        baseSeed = newSeed
        states.clear()
    }

    public fun seedValue(): Long = baseSeed

    private fun nextLong(stream: String): Long {
        var state = states[stream] ?: initialState(stream)
        state += GOLDEN_GAMMA
        states[stream] = state
        var z = state
        z = (z xor (z ushr 30)) * MIX_A
        z = (z xor (z ushr 27)) * MIX_B
        return z xor (z ushr 31)
    }

    private fun initialState(stream: String): Long {
        var hash = baseSeed
        for (char in stream) {
            hash = hash xor char.code.toLong()
            hash *= MIX_A
            hash = hash xor (hash ushr 29)
        }
        return hash
    }

    /** Uniform float in [0, 1) from [stream] ("main" by default). */
    public fun nextFloat(stream: String = MAIN_STREAM): Double = (nextLong(stream) ushr 11).toDouble() / (1L shl 53).toDouble()

    /** Uniform int in [0, bound); bound <= 0 yields 0. */
    public fun nextInt(
        bound: Int,
        stream: String = MAIN_STREAM,
    ): Int {
        if (bound <= 0) return 0
        return (nextFloat(stream) * bound).toInt().coerceIn(0, bound - 1)
    }

    /** Uniform int in [low, high] inclusive. */
    public fun nextIntRange(
        low: Int,
        high: Int,
        stream: String = MAIN_STREAM,
    ): Int {
        if (high <= low) return low
        return low + nextInt(high - low + 1, stream)
    }

    /** Uniform float in [low, high). */
    public fun nextRange(
        low: Double,
        high: Double,
        stream: String = MAIN_STREAM,
    ): Double = low + nextFloat(stream) * (high - low)

    /** True with probability [probability] (clamped 0..1). */
    public fun chance(
        probability: Double,
        stream: String = MAIN_STREAM,
    ): Boolean = nextFloat(stream) < probability.coerceIn(0.0, 1.0)

    /** Picks an element of [values]; null when empty. */
    public fun <T> pick(
        values: List<T>,
        stream: String = MAIN_STREAM,
    ): T? = if (values.isEmpty()) null else values[nextInt(values.size, stream)]

    /** Fisher-Yates shuffle copy, deterministic for the stream state. */
    public fun <T> shuffled(
        values: List<T>,
        stream: String = MAIN_STREAM,
    ): List<T> {
        val result = values.toMutableList()
        for (i in result.size - 1 downTo 1) {
            val j = nextInt(i + 1, stream)
            val swap = result[i]
            result[i] = result[j]
            result[j] = swap
        }
        return result
    }

    /** Raw stream states, for snapshots/hashing. */
    public fun statesSnapshot(): Map<String, Long> = LinkedHashMap(states)

    internal fun restore(restoredStates: Map<String, Long>) {
        states.clear()
        states.putAll(restoredStates)
    }

    internal fun reset(seed: Long) {
        baseSeed = seed
        states.clear()
    }

    public companion object {
        public const val DEFAULT_SEED: Long = 42L
        public const val MAIN_STREAM: String = "main"

        private const val GOLDEN_GAMMA: Long = -7046029254386353131L
        private const val MIX_A: Long = -4658895280553007687L
        private const val MIX_B: Long = -7723592293110705685L
    }
}

/**
 * Named gameplay events with payloads. Scripts emit ("pickup", score) and
 * poll; the Kotlin shell drains for achievements/telemetry. The queue is
 * not auto-cleared per tick: whoever consumes, drains — the sample shell
 * drains after every tick, scripts that poll clear explicitly.
 */
public class GameEvents {
    private val queue: MutableList<GameEvent> = mutableListOf()
    private val emitCounts: LinkedHashMap<String, Long> = LinkedHashMap()

    public fun emit(
        name: String,
        value: RotValue,
        tick: Long,
    ) {
        queue += GameEvent(name, RotValues.deepCopy(value), tick)
        emitCounts[name] = (emitCounts[name] ?: 0L) + 1L
    }

    public fun pending(): List<GameEvent> = queue.toList()

    public fun count(): Int = queue.size

    public fun countNamed(name: String): Int = queue.count { it.name == name }

    /** Removes and returns all queued events in emission order. */
    public fun drain(): List<GameEvent> {
        val drained = queue.toList()
        queue.clear()
        return drained
    }

    public fun clear() {
        queue.clear()
    }

    /** Total emissions of [name] this run, drained or not. */
    public fun emitCount(name: String): Long = emitCounts[name] ?: 0L

    internal fun reset() {
        queue.clear()
        emitCounts.clear()
    }
}
