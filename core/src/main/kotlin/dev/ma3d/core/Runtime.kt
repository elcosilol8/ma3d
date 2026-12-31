package dev.ma3d.core

/**
 * Runtime services: frame profiler with percentile statistics, structured
 * logging with a ring sink, typed configuration, input action mapping,
 * deterministic input recording/replay and versioned save slots.
 */
public class FrameProfiler(
    public val historyCapacity: Int = 240,
) {
    private val frameTimes: FloatHistory = FloatHistory(historyCapacity)
    private val sections: MutableMap<String, SectionStats> = mutableMapOf()
    private var frameStartNanos: Long = 0L
    private val openSections: ArrayDeque<Pair<String, Long>> = ArrayDeque()

    public class SectionStats internal constructor(
        public val name: String,
    ) {
        public var callCount: Long = 0L
            internal set
        public var totalNanos: Long = 0L
            internal set
        public var maxNanos: Long = 0L
            internal set
        public var lastNanos: Long = 0L
            internal set

        public val averageMillis: Double
            get() = if (callCount == 0L) 0.0 else totalNanos / 1e6 / callCount
        public val maxMillis: Double get() = maxNanos / 1e6
        public val lastMillis: Double get() = lastNanos / 1e6
    }

    public fun beginFrame(nowNanos: Long = System.nanoTime()) {
        frameStartNanos = nowNanos
    }

    public fun endFrame(nowNanos: Long = System.nanoTime()): Float {
        val millis = (nowNanos - frameStartNanos) / 1e6f
        frameTimes.add(millis)
        return millis
    }

    public fun beginSection(
        name: String,
        nowNanos: Long = System.nanoTime(),
    ) {
        openSections.add(name to nowNanos)
    }

    public fun endSection(nowNanos: Long = System.nanoTime()) {
        val (name, start) = openSections.removeLastOrNull() ?: return
        val duration = nowNanos - start
        val stats = sections.getOrPut(name) { SectionStats(name) }
        stats.callCount++
        stats.totalNanos += duration
        stats.maxNanos = maxOf(stats.maxNanos, duration)
        stats.lastNanos = duration
    }

    public inline fun <T> section(
        name: String,
        block: () -> T,
    ): T {
        beginSection(name)
        try {
            return block()
        } finally {
            endSection()
        }
    }

    public fun recordFrameMillis(millis: Float) {
        frameTimes.add(millis)
    }

    public val frameCount: Int get() = frameTimes.size

    public fun averageFrameMillis(): Float = frameTimes.mean()

    public fun percentileFrameMillis(p: Double): Float = frameTimes.percentile(p)

    public fun worstFrameMillis(): Float = frameTimes.max()

    public fun framesPerSecond(): Float {
        val average = averageFrameMillis()
        return if (average <= 0f) 0f else 1000f / average
    }

    public fun sectionStats(name: String): SectionStats? = sections[name]

    public fun allSectionStats(): List<SectionStats> = sections.values.sortedByDescending { it.totalNanos }

    public fun reset() {
        frameTimes.clear()
        sections.clear()
        openSections.clear()
    }
}

public enum class LogLevel { TRACE, DEBUG, INFO, WARN, ERROR }

public data class LogRecord(
    public val level: LogLevel,
    public val category: String,
    public val message: String,
    public val sequence: Long,
)

public fun interface LogSink {
    public fun write(record: LogRecord)
}

/** Structured logger with level filtering and pluggable sinks. */
public class Logger(
    public val category: String = "ma3d",
) {
    private val sinks: MutableList<LogSink> = mutableListOf()
    public var minimumLevel: LogLevel = LogLevel.INFO
    private var sequence: Long = 0L

    public fun addSink(sink: LogSink): Logger {
        sinks.add(sink)
        return this
    }

    public fun log(
        level: LogLevel,
        message: String,
    ) {
        if (level.ordinal < minimumLevel.ordinal) return
        val record = LogRecord(level, category, message, sequence++)
        for (sink in sinks) sink.write(record)
    }

    public fun trace(message: String): Unit = log(LogLevel.TRACE, message)

    public fun debug(message: String): Unit = log(LogLevel.DEBUG, message)

    public fun info(message: String): Unit = log(LogLevel.INFO, message)

    public fun warn(message: String): Unit = log(LogLevel.WARN, message)

    public fun error(message: String): Unit = log(LogLevel.ERROR, message)

    public fun child(childCategory: String): Logger {
        val child = Logger("$category.$childCategory")
        child.minimumLevel = minimumLevel
        child.sinks.addAll(sinks)
        return child
    }

    public companion object {
        public fun format(record: LogRecord): String = "[${record.level}] ${record.category}: ${record.message}"
    }
}

/** Bounded in-memory log sink (most recent records kept). */
public class RingLogSink(
    capacity: Int = 512,
) : LogSink {
    private val buffer: RingBuffer<LogRecord> = RingBuffer(capacity)

    override fun write(record: LogRecord) {
        buffer.push(record)
    }

    public fun records(): List<LogRecord> = buffer.toList()

    public fun recordsAtLeast(level: LogLevel): List<LogRecord> = buffer.toList().filter { it.level.ordinal >= level.ordinal }

    public fun formatted(): List<String> = records().map { Logger.format(it) }

    public fun clear() {
        buffer.clear()
    }
}

/** Typed configuration values with defaults, ranges and change listeners. */
public class Config {
    private val values: MutableMap<String, Any> = mutableMapOf()
    private val listeners: MutableMap<String, MutableList<(String, Any?) -> Unit>> = mutableMapOf()

    public fun set(
        key: String,
        value: Any,
    ) {
        val previous = values.put(key, value)
        if (previous != value) {
            listeners[key]?.toList()?.forEach { it(key, value) }
        }
    }

    public fun setInt(
        key: String,
        value: Int,
    ): Unit = set(key, value)

    public fun setDouble(
        key: String,
        value: Double,
    ): Unit = set(key, value)

    public fun setBoolean(
        key: String,
        value: Boolean,
    ): Unit = set(key, value)

    public fun setString(
        key: String,
        value: String,
    ): Unit = set(key, value)

    public fun getInt(
        key: String,
        default: Int = 0,
    ): Int = (values[key] as? Number)?.toInt() ?: default

    public fun getDouble(
        key: String,
        default: Double = 0.0,
    ): Double = (values[key] as? Number)?.toDouble() ?: default

    public fun getBoolean(
        key: String,
        default: Boolean = false,
    ): Boolean = values[key] as? Boolean ?: default

    public fun getString(
        key: String,
        default: String = "",
    ): String = values[key] as? String ?: default

    public fun has(key: String): Boolean = key in values

    public fun remove(key: String): Boolean = values.remove(key) != null

    public fun keys(): List<String> = values.keys.sorted()

    public fun onChange(
        key: String,
        listener: (String, Any?) -> Unit,
    ) {
        listeners.getOrPut(key) { mutableListOf() }.add(listener)
    }

    /** Parses key=value lines (INI-ish, # and ; comments, optional [section] prefix). */
    public fun loadFromText(text: String) {
        var section = ""
        for (rawLine in text.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
            if (line.startsWith("[") && line.endsWith("]")) {
                section = line.substring(1, line.length - 1).trim()
                continue
            }
            val separator = line.indexOf('=')
            if (separator < 0) continue
            val key = line.substring(0, separator).trim()
            val rawValue = line.substring(separator + 1).trim()
            val fullKey = if (section.isEmpty()) key else "$section.$key"
            val value: Any =
                when {
                    rawValue.equals("true", ignoreCase = true) -> true
                    rawValue.equals("false", ignoreCase = true) -> false
                    rawValue.toIntOrNull() != null -> rawValue.toInt()
                    rawValue.toDoubleOrNull() != null -> rawValue.toDouble()
                    rawValue.length >= 2 && rawValue.first() == '"' && rawValue.last() == '"' ->
                        rawValue.substring(1, rawValue.length - 1)
                    else -> rawValue
                }
            set(fullKey, value)
        }
    }

    public fun saveToText(): String {
        val builder = StringBuilder()
        for (key in keys()) {
            builder
                .append(key)
                .append('=')
                .append(values[key])
                .append('\n')
        }
        return builder.toString()
    }
}

/** Input action mapping: named actions bound to buttons, axes with deadzones. */
public class InputMap {
    private val buttonBindings: MutableMap<String, MutableSet<Int>> = mutableMapOf()
    private val axisBindings: MutableMap<String, MutableList<Pair<Int, Float>>> = mutableMapOf()
    private val pressedButtons: MutableSet<Int> = mutableSetOf()
    private val previousButtons: MutableSet<Int> = mutableSetOf()
    private val axisValues: MutableMap<Int, Float> = mutableMapOf()

    public fun bindButton(
        action: String,
        buttonCode: Int,
    ) {
        buttonBindings.getOrPut(action) { mutableSetOf() }.add(buttonCode)
    }

    public fun bindAxis(
        action: String,
        axisCode: Int,
        scale: Float = 1f,
    ) {
        axisBindings.getOrPut(action) { mutableListOf() }.add(axisCode to scale)
    }

    public fun unbindAction(action: String) {
        buttonBindings.remove(action)
        axisBindings.remove(action)
    }

    public fun setButton(
        buttonCode: Int,
        pressed: Boolean,
    ) {
        if (pressed) pressedButtons.add(buttonCode) else pressedButtons.remove(buttonCode)
    }

    public fun setAxis(
        axisCode: Int,
        value: Float,
    ) {
        axisValues[axisCode] = value.coerceIn(-1f, 1f)
    }

    /** Snapshots current button state for justPressed/justReleased queries. */
    public fun endFrame() {
        previousButtons.clear()
        previousButtons.addAll(pressedButtons)
    }

    public fun isPressed(action: String): Boolean = buttonBindings[action]?.any { it in pressedButtons } ?: false

    public fun justPressed(action: String): Boolean =
        buttonBindings[action]?.any { it in pressedButtons && it !in previousButtons } ?: false

    public fun justReleased(action: String): Boolean =
        buttonBindings[action]?.any { it !in pressedButtons && it in previousButtons } ?: false

    public fun axisValue(
        action: String,
        deadzone: Float = 0.15f,
    ): Float {
        var total = 0f
        for ((axisCode, scale) in axisBindings[action] ?: emptyList()) {
            total += (axisValues[axisCode] ?: 0f) * scale
        }
        val clamped = total.coerceIn(-1f, 1f)
        if (kotlin.math.abs(clamped) < deadzone) return 0f
        val sign = if (clamped > 0f) 1f else -1f
        return sign * (kotlin.math.abs(clamped) - deadzone) / (1f - deadzone)
    }

    public fun actions(): List<String> = (buttonBindings.keys + axisBindings.keys).distinct().sorted()
}

/** One frame of recorded input for deterministic replay. */
public data class InputFrame(
    public val tick: Long,
    public val buttons: Int,
    public val axisX: Float,
    public val axisY: Float,
)

/**
 * Input recording with binary serialization and state-hash verification:
 * replaying the same frames must reproduce the same simulation hash.
 */
public class InputRecording {
    private val frames: MutableList<InputFrame> = mutableListOf()

    public val frameCount: Int get() = frames.size

    public fun record(frame: InputFrame) {
        frames.add(frame)
    }

    public fun frames(): List<InputFrame> = frames.toList()

    public fun frameAt(tick: Long): InputFrame? = frames.firstOrNull { it.tick == tick }

    public fun serialize(): ByteArray {
        val payload = CoreBinaryWriter()
        payload.writeVarUInt(frames.size.toLong())
        var previousTick = 0L
        for (frame in frames) {
            payload.writeVarUInt((frame.tick - previousTick).coerceAtLeast(0L))
            previousTick = frame.tick
            payload.writeInt(frame.buttons)
            payload.writeFloat(frame.axisX)
            payload.writeFloat(frame.axisY)
        }
        return CoreEnvelope.wrap(MAGIC, VERSION, payload.toByteArray())
    }

    public fun fingerprint(): String {
        val hasher = StateHasher()
        for (frame in frames) {
            hasher.addLong(frame.tick)
            hasher.addInt(frame.buttons)
            hasher.addFloat(frame.axisX)
            hasher.addFloat(frame.axisY)
        }
        return hasher.resultHex()
    }

    public companion object {
        public const val MAGIC: String = "MINP"
        public const val VERSION: Int = 1

        public fun deserialize(bytes: ByteArray): InputRecording {
            val envelope = CoreEnvelope.unwrap(MAGIC, VERSION, bytes)
            val reader = CoreBinaryReader(envelope.payload)
            val count = reader.readVarUInt().toInt()
            val recording = InputRecording()
            var tick = 0L
            repeat(count) {
                tick += reader.readVarUInt()
                recording.record(
                    InputFrame(
                        tick = tick,
                        buttons = reader.readInt(),
                        axisX = reader.readFloat(),
                        axisY = reader.readFloat(),
                    ),
                )
            }
            reader.expectExhausted()
            return recording
        }
    }
}

/** Versioned save-game slots with metadata and integrity checking. */
public class SaveSlot(
    public val slotIndex: Int,
    public val timestampSeconds: Long,
    public val playtimeSeconds: Long,
    public val payload: ByteArray,
) {
    public fun serialize(): ByteArray {
        val writer = CoreBinaryWriter()
        writer.writeVarInt(slotIndex.toLong())
        writer.writeLong(timestampSeconds)
        writer.writeLong(playtimeSeconds)
        writer.writeByteArray(payload)
        return CoreEnvelope.wrap(MAGIC, VERSION, writer.toByteArray())
    }

    public companion object {
        public const val MAGIC: String = "MSAV"
        public const val VERSION: Int = 1

        public fun deserialize(bytes: ByteArray): SaveSlot {
            val envelope = CoreEnvelope.unwrap(MAGIC, VERSION, bytes)
            val reader = CoreBinaryReader(envelope.payload)
            val slot =
                SaveSlot(
                    slotIndex = reader.readVarInt().toInt(),
                    timestampSeconds = reader.readLong(),
                    playtimeSeconds = reader.readLong(),
                    payload = reader.readByteArray(),
                )
            reader.expectExhausted()
            return slot
        }
    }
}

/** In-memory save slot store (platform layer persists the bytes). */
public class SaveSlotStore {
    private val slots: MutableMap<Int, ByteArray> = mutableMapOf()

    public fun save(slot: SaveSlot) {
        slots[slot.slotIndex] = slot.serialize()
    }

    public fun load(slotIndex: Int): SaveSlot? = slots[slotIndex]?.let { SaveSlot.deserialize(it) }

    public fun delete(slotIndex: Int): Boolean = slots.remove(slotIndex) != null

    public fun occupiedSlots(): List<Int> = slots.keys.sorted()

    public fun exportAll(): Map<Int, ByteArray> = slots.toMap()

    public fun importAll(data: Map<Int, ByteArray>) {
        for ((index, bytes) in data) {
            SaveSlot.deserialize(bytes)
            slots[index] = bytes.copyOf()
        }
    }
}
