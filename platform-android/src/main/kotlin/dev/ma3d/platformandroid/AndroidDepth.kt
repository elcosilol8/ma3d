package dev.ma3d.platformandroid

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// Android depth that stays verifiable without a device: the GameActivity
// event reducer (lifecycle, window focus, surface, config change, trim
// memory) as a pure state machine, historical-sample input coalescing,
// stick shaping, key chords, TalkBack semantics-tree construction with
// traversal order, frame-budget governance from thermal/battery signals
// and a versioned saved-state codec. The android-app module wires these
// models to the real GameActivity callbacks; instrumented tests there
// exercise the wiring on the CI emulator. No telemetry anywhere.

/** Events GameActivity and the framework deliver to the game. */
public enum class GameActivityEvent {
    CREATED,
    STARTED,
    RESUMED,
    PAUSED,
    STOPPED,
    DESTROYED,
    WINDOW_FOCUS_GAINED,
    WINDOW_FOCUS_LOST,
    SURFACE_CREATED,
    SURFACE_CHANGED,
    SURFACE_DESTROYED,
    CONFIG_CHANGED,
    TRIM_MEMORY_MODERATE,
    TRIM_MEMORY_CRITICAL,
    LOW_MEMORY,
}

/** What the engine should do after an event; computed, never side-effected here. */
public data class EngineDirective(
    public val shouldRender: Boolean,
    public val shouldSimulate: Boolean,
    public val shouldReleaseGpuResources: Boolean,
    public val shouldSaveState: Boolean,
    public val shouldShedCaches: Boolean,
    public val inputEnabled: Boolean,
)

/**
 * Reducer folding GameActivity events into engine directives. Rendering
 * requires resumed + focused + live surface; simulation pauses without
 * focus even while resumed (multi-window), GPU resources release only
 * when the surface dies, and critical trim sheds caches immediately.
 * Illegal sequences (resume before create, events after destroy) are
 * counted and ignored rather than crashing the game.
 */
public class GameActivityReducer {
    public var lifecycle: AndroidLifecycle = AndroidLifecycle.CREATED
        private set
    public var hasWindowFocus: Boolean = false
        private set
    public var surfaceAlive: Boolean = false
        private set
    public var surfaceWidthPx: Int = 0
        private set
    public var surfaceHeightPx: Int = 0
        private set
    public var configChangeCount: Int = 0
        private set
    public var illegalEventCount: Int = 0
        private set
    public var destroyed: Boolean = false
        private set

    private var created: Boolean = false
    private var surfaceJustDestroyed: Boolean = false
    private var saveRequested: Boolean = false
    private var shedRequested: Boolean = false

    public fun onEvent(
        event: GameActivityEvent,
        widthPx: Int = 0,
        heightPx: Int = 0,
    ): EngineDirective {
        surfaceJustDestroyed = false
        saveRequested = false
        shedRequested = false
        if (destroyed) {
            illegalEventCount++
            return directive()
        }
        when (event) {
            GameActivityEvent.CREATED -> {
                if (created) illegalEventCount++ else created = true
            }
            GameActivityEvent.STARTED -> transition(AndroidLifecycle.STARTED)
            GameActivityEvent.RESUMED -> transition(AndroidLifecycle.RESUMED)
            GameActivityEvent.PAUSED -> {
                transition(AndroidLifecycle.PAUSED)
                saveRequested = true
            }
            GameActivityEvent.STOPPED -> {
                transition(AndroidLifecycle.STOPPED)
                saveRequested = true
            }
            GameActivityEvent.DESTROYED -> {
                lifecycle = AndroidLifecycle.DESTROYED
                destroyed = true
                surfaceAlive = false
                hasWindowFocus = false
            }
            GameActivityEvent.WINDOW_FOCUS_GAINED -> hasWindowFocus = true
            GameActivityEvent.WINDOW_FOCUS_LOST -> {
                hasWindowFocus = false
                saveRequested = lifecycle == AndroidLifecycle.RESUMED
            }
            GameActivityEvent.SURFACE_CREATED -> {
                surfaceAlive = true
                if (widthPx > 0 && heightPx > 0) {
                    surfaceWidthPx = widthPx
                    surfaceHeightPx = heightPx
                }
            }
            GameActivityEvent.SURFACE_CHANGED -> {
                if (!surfaceAlive) illegalEventCount++
                if (widthPx > 0 && heightPx > 0) {
                    surfaceWidthPx = widthPx
                    surfaceHeightPx = heightPx
                }
            }
            GameActivityEvent.SURFACE_DESTROYED -> {
                if (surfaceAlive) surfaceJustDestroyed = true
                surfaceAlive = false
            }
            GameActivityEvent.CONFIG_CHANGED -> configChangeCount++
            GameActivityEvent.TRIM_MEMORY_MODERATE -> shedRequested = true
            GameActivityEvent.TRIM_MEMORY_CRITICAL -> {
                shedRequested = true
                saveRequested = true
            }
            GameActivityEvent.LOW_MEMORY -> shedRequested = true
        }
        return directive()
    }

    private fun transition(next: AndroidLifecycle) {
        if (!created && next != AndroidLifecycle.CREATED) {
            illegalEventCount++
            return
        }
        val allowed =
            when (lifecycle) {
                AndroidLifecycle.CREATED -> setOf(AndroidLifecycle.STARTED, AndroidLifecycle.DESTROYED)
                AndroidLifecycle.STARTED -> setOf(AndroidLifecycle.RESUMED, AndroidLifecycle.STOPPED)
                AndroidLifecycle.RESUMED -> setOf(AndroidLifecycle.PAUSED)
                AndroidLifecycle.PAUSED -> setOf(AndroidLifecycle.RESUMED, AndroidLifecycle.STOPPED)
                AndroidLifecycle.STOPPED -> setOf(AndroidLifecycle.STARTED, AndroidLifecycle.DESTROYED)
                AndroidLifecycle.DESTROYED -> emptySet()
            }
        if (next in allowed) {
            lifecycle = next
        } else {
            illegalEventCount++
        }
    }

    public fun directive(): EngineDirective {
        val resumed = lifecycle == AndroidLifecycle.RESUMED
        return EngineDirective(
            shouldRender = resumed && hasWindowFocus && surfaceAlive && !destroyed,
            shouldSimulate = resumed && hasWindowFocus && !destroyed,
            shouldReleaseGpuResources = surfaceJustDestroyed || destroyed,
            shouldSaveState = saveRequested,
            shouldShedCaches = shedRequested,
            inputEnabled = resumed && hasWindowFocus && !destroyed,
        )
    }

    /** Aspect ratio of the live surface, or 0 when there is none. */
    public fun surfaceAspectRatio(): Double = if (surfaceAlive && surfaceHeightPx > 0) surfaceWidthPx.toDouble() / surfaceHeightPx else 0.0
}

/** One raw pointer sample, including batched historical samples. */
public data class PointerSample(
    public val pointerId: Int,
    public val xPx: Float,
    public val yPx: Float,
    public val eventTimeMs: Long,
    public val pressure: Float = 1f,
    public val historical: Boolean = false,
)

/**
 * Coalesces GameActivity's batched motion events: historical samples are
 * kept for velocity estimation but only the newest sample per pointer is
 * dispatched as the frame's position, and out-of-order or duplicate
 * timestamps are dropped. This mirrors what the native input queue does
 * and keeps the model honest about Android's batching.
 */
public class InputBatchCoalescer(
    public val maxHistoricalPerPointer: Int = 32,
) {
    private val history = HashMap<Int, ArrayDeque<PointerSample>>()
    private val latest = HashMap<Int, PointerSample>()

    public var droppedOutOfOrder: Long = 0L
        private set
    public var droppedDuplicates: Long = 0L
        private set

    init {
        require(maxHistoricalPerPointer > 0) { "maxHistoricalPerPointer must be > 0" }
    }

    public fun offer(sample: PointerSample): Boolean {
        val previous = latest[sample.pointerId]
        if (previous != null) {
            if (sample.eventTimeMs < previous.eventTimeMs) {
                droppedOutOfOrder++
                return false
            }
            if (sample.eventTimeMs == previous.eventTimeMs && sample.xPx == previous.xPx && sample.yPx == previous.yPx) {
                droppedDuplicates++
                return false
            }
        }
        val queue = history.getOrPut(sample.pointerId) { ArrayDeque() }
        queue.addLast(sample)
        while (queue.size > maxHistoricalPerPointer) queue.removeFirst()
        latest[sample.pointerId] = sample
        return true
    }

    public fun latestSample(pointerId: Int): PointerSample? = latest[pointerId]

    public fun activePointers(): Set<Int> = latest.keys.toSet()

    /** Least-squares velocity in px/s over the retained history. */
    public fun velocityPxPerSecond(pointerId: Int): Pair<Float, Float> {
        val queue = history[pointerId] ?: return 0f to 0f
        if (queue.size < 2) return 0f to 0f
        val first = queue.first()
        val last = queue.last()
        val elapsedMs = last.eventTimeMs - first.eventTimeMs
        if (elapsedMs <= 0L) return 0f to 0f
        val scale = 1000f / elapsedMs
        return (last.xPx - first.xPx) * scale to (last.yPx - first.yPx) * scale
    }

    public fun release(pointerId: Int) {
        history.remove(pointerId)
        latest.remove(pointerId)
    }

    public fun clear() {
        history.clear()
        latest.clear()
    }
}

/** Radial stick shaping: deadzone, response curve and anti-deadzone. */
public data class StickShaping(
    public val deadzone: Float = 0.12f,
    public val antiDeadzone: Float = 0.0f,
    public val exponent: Float = 1.4f,
    public val maxMagnitude: Float = 1f,
) {
    init {
        require(deadzone in 0f..0.9f) { "deadzone must be in 0..0.9" }
        require(antiDeadzone in 0f..0.5f) { "antiDeadzone must be in 0..0.5" }
        require(exponent > 0f) { "exponent must be > 0" }
        require(maxMagnitude > 0f) { "maxMagnitude must be > 0" }
    }

    /**
     * Shapes a raw axis pair. Inside the deadzone the result is exactly
     * zero; outside, magnitude is rescaled to [antiDeadzone, 1] and bent
     * by [exponent] while direction is preserved.
     */
    public fun shape(
        x: Float,
        y: Float,
    ): Pair<Float, Float> {
        val magnitude = sqrt(x * x + y * y)
        if (magnitude <= deadzone || magnitude == 0f) return 0f to 0f
        val normalised = ((magnitude - deadzone) / (1f - deadzone)).coerceIn(0f, 1f)
        val curved = kotlin.math.exp(kotlin.math.ln(normalised.toDouble()) * exponent).toFloat()
        val scaled = (antiDeadzone + curved * (1f - antiDeadzone)) * maxMagnitude
        val factor = scaled / magnitude
        return x * factor to y * factor
    }

    /** Axial (per-axis) deadzone for triggers and single axes. */
    public fun shapeAxis(value: Float): Float {
        val magnitude = abs(value)
        if (magnitude <= deadzone) return 0f
        val normalised = ((magnitude - deadzone) / (1f - deadzone)).coerceIn(0f, 1f)
        val curved = kotlin.math.exp(kotlin.math.ln(normalised.toDouble()) * exponent).toFloat()
        val scaled = (antiDeadzone + curved * (1f - antiDeadzone)) * maxMagnitude
        return if (value < 0f) -scaled else scaled
    }
}

/** A named key chord, e.g. a gamepad combo or keyboard shortcut. */
public data class KeyChord(
    public val name: String,
    public val keyCodes: Set<Int>,
    public val windowMs: Long = 120L,
) {
    init {
        require(name.isNotBlank()) { "name must not be blank" }
        require(keyCodes.size >= 2) { "a chord needs at least two keys" }
        require(windowMs > 0) { "windowMs must be > 0" }
    }
}

/**
 * Detects key chords: all keys of a chord pressed within its window,
 * in any order, fire once until every key is released again. Partial
 * chords expire silently.
 */
public class ChordDetector(
    chords: List<KeyChord>,
) {
    private val chords: List<KeyChord> = chords.toList()
    private val pressedAt = HashMap<Int, Long>()
    private val fired = HashSet<String>()

    init {
        require(chords.map { it.name }.toSet().size == chords.size) { "chord names must be unique" }
    }

    /** Returns chord names completed by this press. */
    public fun onKeyDown(
        keyCode: Int,
        timeMs: Long,
    ): List<String> {
        pressedAt[keyCode] = timeMs
        val completed = ArrayList<String>()
        for (chord in chords) {
            if (chord.name in fired) continue
            if (keyCode !in chord.keyCodes) continue
            val times = chord.keyCodes.map { pressedAt[it] }
            if (times.any { it == null }) continue
            val earliest = times.filterNotNull().min()
            if (timeMs - earliest <= chord.windowMs) {
                fired += chord.name
                completed += chord.name
            }
        }
        return completed
    }

    public fun onKeyUp(keyCode: Int) {
        pressedAt.remove(keyCode)
        val iterator = fired.iterator()
        while (iterator.hasNext()) {
            val name = iterator.next()
            val chord = chords.first { it.name == name }
            if (chord.keyCodes.none { it in pressedAt }) iterator.remove()
        }
    }

    public fun pressedKeys(): Set<Int> = pressedAt.keys.toSet()

    public fun reset() {
        pressedAt.clear()
        fired.clear()
    }
}

/** Role of a node in the TalkBack semantics tree. */
public enum class SemanticsKind { CONTAINER, BUTTON, TEXT, SLIDER, TOGGLE, IMAGE, HEADING, LIST_ITEM }

/** One node the game exposes to TalkBack. Bounds are in pixels. */
public data class TalkBackNodeModel(
    public val id: Int,
    public val kind: SemanticsKind,
    public val label: String,
    public val leftPx: Int,
    public val topPx: Int,
    public val rightPx: Int,
    public val bottomPx: Int,
    public val clickable: Boolean = false,
    public val enabled: Boolean = true,
    public val checked: Boolean? = null,
    public val valuePercent: Int? = null,
    public val children: List<TalkBackNodeModel> = emptyList(),
) {
    init {
        require(rightPx >= leftPx && bottomPx >= topPx) { "bounds must be normalised" }
        if (valuePercent != null) require(valuePercent in 0..100) { "valuePercent must be in 0..100" }
    }

    public val widthPx: Int
        get() = rightPx - leftPx
    public val heightPx: Int
        get() = bottomPx - topPx
    public val isFocusable: Boolean
        get() = enabled && (clickable || kind != SemanticsKind.CONTAINER) && label.isNotBlank()

    /** Spoken description TalkBack would compose for this node. */
    public fun spokenDescription(): String {
        val parts = ArrayList<String>()
        if (label.isNotBlank()) parts += label
        when (kind) {
            SemanticsKind.BUTTON -> parts += "button"
            SemanticsKind.SLIDER -> parts += "slider"
            SemanticsKind.TOGGLE -> parts += "switch"
            SemanticsKind.HEADING -> parts += "heading"
            SemanticsKind.IMAGE -> parts += "image"
            else -> Unit
        }
        if (checked != null) parts += if (checked) "checked" else "not checked"
        if (valuePercent != null) parts += "$valuePercent percent"
        if (!enabled) parts += "disabled"
        return parts.joinToString(", ")
    }
}

/**
 * Builds and audits the TalkBack tree: reading-order traversal (rows
 * top-to-bottom, left-to-right inside a row), minimum touch-target
 * checks (48dp) and missing-label detection. The android-app host maps
 * these models onto AccessibilityNodeInfo; this is the testable core.
 */
public object TalkBackTree {
    public const val MIN_TOUCH_TARGET_DP: Int = 48

    /** Depth-first flattening in declared order. */
    public fun flatten(root: TalkBackNodeModel): List<TalkBackNodeModel> {
        val out = ArrayList<TalkBackNodeModel>()

        fun walk(node: TalkBackNodeModel) {
            out += node
            for (child in node.children) walk(child)
        }
        walk(root)
        return out
    }

    /**
     * Focusable nodes in reading order: grouped into rows by vertical
     * overlap, rows sorted by top, nodes inside a row by left edge.
     * Right-to-left locales mirror the in-row order.
     */
    public fun traversalOrder(
        root: TalkBackNodeModel,
        rightToLeft: Boolean = false,
    ): List<TalkBackNodeModel> {
        val focusable = flatten(root).filter { it.isFocusable }
        val rows = ArrayList<MutableList<TalkBackNodeModel>>()
        for (node in focusable.sortedBy { it.topPx }) {
            val row = rows.lastOrNull()
            val overlaps = row != null && node.topPx < row.maxOf { it.bottomPx } && node.bottomPx > row.minOf { it.topPx }
            if (overlaps) {
                row.add(node)
            } else {
                rows += mutableListOf(node)
            }
        }
        val ordered = ArrayList<TalkBackNodeModel>()
        for (row in rows) {
            val sorted = if (rightToLeft) row.sortedByDescending { it.leftPx } else row.sortedBy { it.leftPx }
            ordered += sorted
        }
        return ordered
    }

    /** Next focusable id after [currentId] in traversal order, wrapping. */
    public fun nextFocus(
        root: TalkBackNodeModel,
        currentId: Int,
        forward: Boolean = true,
        rightToLeft: Boolean = false,
    ): Int? {
        val order = traversalOrder(root, rightToLeft)
        if (order.isEmpty()) return null
        val index = order.indexOfFirst { it.id == currentId }
        if (index < 0) return order.first().id
        val next = if (forward) (index + 1) % order.size else (index - 1 + order.size) % order.size
        return order[next].id
    }

    /** Audit findings as stable machine-readable codes. */
    public fun audit(
        root: TalkBackNodeModel,
        densityDpi: Int,
    ): List<String> {
        require(densityDpi > 0) { "densityDpi must be > 0" }
        val findings = ArrayList<String>()
        val seenIds = HashSet<Int>()
        for (node in flatten(root)) {
            if (!seenIds.add(node.id)) findings += "duplicate-id:${node.id}"
            if (node.clickable && node.label.isBlank()) findings += "missing-label:${node.id}"
            if (node.clickable) {
                val widthDp = node.widthPx * 160 / densityDpi
                val heightDp = node.heightPx * 160 / densityDpi
                if (widthDp < MIN_TOUCH_TARGET_DP || heightDp < MIN_TOUCH_TARGET_DP) {
                    findings += "small-target:${node.id}"
                }
            }
            if (node.kind == SemanticsKind.SLIDER && node.valuePercent == null) {
                findings += "slider-without-value:${node.id}"
            }
            if (node.kind == SemanticsKind.TOGGLE && node.checked == null) {
                findings += "toggle-without-state:${node.id}"
            }
        }
        return findings
    }
}

/** Thermal headroom reported by the platform, worst last. */
public enum class ThermalHeadroom { NONE, LIGHT, MODERATE, SEVERE, CRITICAL }

/** Frame budget the governor hands to the renderer. */
public data class FrameBudget(
    public val targetFps: Int,
    public val renderScalePercent: Int,
    public val maxParticles: Int,
    public val shadowsEnabled: Boolean,
)

/**
 * Frame-budget governor: maps thermal headroom, battery saver and
 * charging state to a render budget. Downgrades are immediate (protect
 * the device), upgrades require sustained headroom so the budget does
 * not oscillate every frame.
 */
public class FrameBudgetGovernor(
    public val upgradeStreakRequired: Int = 120,
) {
    private var goodStreak: Int = 0

    public var current: FrameBudget = FrameBudget(120, 100, 4096, true)
        private set
    public var downgradeCount: Int = 0
        private set
    public var upgradeCount: Int = 0
        private set

    init {
        require(upgradeStreakRequired > 0) { "upgradeStreakRequired must be > 0" }
    }

    private fun desiredBudget(
        thermal: ThermalHeadroom,
        batterySaver: Boolean,
        charging: Boolean,
        batteryPercent: Int,
    ): FrameBudget {
        var budget =
            when (thermal) {
                ThermalHeadroom.NONE -> FrameBudget(120, 100, 4096, true)
                ThermalHeadroom.LIGHT -> FrameBudget(90, 90, 3072, true)
                ThermalHeadroom.MODERATE -> FrameBudget(60, 80, 2048, true)
                ThermalHeadroom.SEVERE -> FrameBudget(30, 65, 1024, false)
                ThermalHeadroom.CRITICAL -> FrameBudget(24, 50, 512, false)
            }
        if (batterySaver || (!charging && batteryPercent in 0..15)) {
            budget =
                budget.copy(
                    targetFps = min(budget.targetFps, 30),
                    renderScalePercent = min(budget.renderScalePercent, 70),
                    shadowsEnabled = false,
                )
        }
        return budget
    }

    private fun rank(budget: FrameBudget): Int = budget.targetFps * 1000 + budget.renderScalePercent

    public fun update(
        thermal: ThermalHeadroom,
        batterySaver: Boolean = false,
        charging: Boolean = true,
        batteryPercent: Int = 100,
    ): FrameBudget {
        val desired = desiredBudget(thermal, batterySaver, charging, batteryPercent.coerceIn(0, 100))
        when {
            rank(desired) < rank(current) -> {
                current = desired
                downgradeCount++
                goodStreak = 0
            }
            rank(desired) > rank(current) -> {
                goodStreak++
                if (goodStreak >= upgradeStreakRequired) {
                    current = desired
                    upgradeCount++
                    goodStreak = 0
                }
            }
            else -> goodStreak = 0
        }
        return current
    }
}

/**
 * Versioned saved-state codec for the small key/value bundle Android
 * hands back after process death. Format: magic, version, entry count,
 * length-prefixed UTF-8 pairs, CRC-32 trailer. Corrupt or future-version
 * payloads decode to null so the game starts fresh instead of crashing.
 */
public object SavedStateBundle {
    public const val CURRENT_VERSION: Int = 2
    private const val MAGIC: Int = 0x4D413344

    public fun encode(entries: Map<String, String>): ByteArray {
        val body = ArrayList<Byte>()

        fun putInt(value: Int) {
            for (shift in 24 downTo 0 step 8) body += (value ushr shift).toByte()
        }

        fun putBytes(bytes: ByteArray) {
            putInt(bytes.size)
            for (byte in bytes) body += byte
        }
        putInt(MAGIC)
        putInt(CURRENT_VERSION)
        putInt(entries.size)
        for ((key, value) in entries.toSortedMap()) {
            putBytes(key.toByteArray(Charsets.UTF_8))
            putBytes(value.toByteArray(Charsets.UTF_8))
        }
        val payload = body.toByteArray()
        val crc = crc32(payload)
        val out = ByteArray(payload.size + 4)
        payload.copyInto(out)
        for (index in 0 until 4) {
            out[payload.size + index] = (crc ushr (24 - index * 8)).toByte()
        }
        return out
    }

    public fun decode(bytes: ByteArray): Map<String, String>? {
        if (bytes.size < 16) return null
        val payload = bytes.copyOfRange(0, bytes.size - 4)
        var storedCrc = 0
        for (index in 0 until 4) {
            storedCrc = (storedCrc shl 8) or (bytes[bytes.size - 4 + index].toInt() and 0xFF)
        }
        if (storedCrc != crc32(payload)) return null
        var cursor = 0

        fun readInt(): Int? {
            if (cursor + 4 > payload.size) return null
            var value = 0
            repeat(4) {
                value = (value shl 8) or (payload[cursor].toInt() and 0xFF)
                cursor++
            }
            return value
        }

        fun readBytes(): ByteArray? {
            val length = readInt() ?: return null
            if (length < 0 || cursor + length > payload.size) return null
            val slice = payload.copyOfRange(cursor, cursor + length)
            cursor += length
            return slice
        }
        if (readInt() != MAGIC) return null
        val version = readInt() ?: return null
        if (version < 1 || version > CURRENT_VERSION) return null
        val count = readInt() ?: return null
        if (count < 0 || count > 4096) return null
        val entries = LinkedHashMap<String, String>()
        repeat(count) {
            val key = readBytes()?.toString(Charsets.UTF_8) ?: return null
            val value = readBytes()?.toString(Charsets.UTF_8) ?: return null
            entries[key] = value
        }
        if (cursor != payload.size) return null
        return entries
    }

    /** CRC-32 (IEEE) implemented locally; no platform dependency. */
    public fun crc32(bytes: ByteArray): Int {
        var crc = -1
        for (byte in bytes) {
            crc = crc xor (byte.toInt() and 0xFF)
            repeat(8) {
                crc = if (crc and 1 != 0) (crc ushr 1) xor -306674912 else crc ushr 1
            }
        }
        return crc xor -1
    }
}

/** Display cutout and inset safe-area computation in pixels. */
public data class SafeArea(
    public val leftPx: Int,
    public val topPx: Int,
    public val rightPx: Int,
    public val bottomPx: Int,
    public val widthPx: Int,
    public val heightPx: Int,
) {
    public val isUsable: Boolean
        get() = widthPx > 0 && heightPx > 0

    public fun contains(
        xPx: Int,
        yPx: Int,
    ): Boolean = xPx in leftPx until rightPx && yPx in topPx until bottomPx
}

/** Computes the HUD safe area from window size and system insets. */
public object SafeAreaPolicyDepth {
    public fun compute(
        windowWidthPx: Int,
        windowHeightPx: Int,
        insetLeftPx: Int,
        insetTopPx: Int,
        insetRightPx: Int,
        insetBottomPx: Int,
        extraMarginPx: Int = 0,
    ): SafeArea {
        require(windowWidthPx >= 0 && windowHeightPx >= 0) { "window size must be >= 0" }
        val left = max(0, insetLeftPx) + max(0, extraMarginPx)
        val top = max(0, insetTopPx) + max(0, extraMarginPx)
        val right = windowWidthPx - max(0, insetRightPx) - max(0, extraMarginPx)
        val bottom = windowHeightPx - max(0, insetBottomPx) - max(0, extraMarginPx)
        val clampedRight = max(left, right)
        val clampedBottom = max(top, bottom)
        return SafeArea(
            leftPx = left,
            topPx = top,
            rightPx = clampedRight,
            bottomPx = clampedBottom,
            widthPx = clampedRight - left,
            heightPx = clampedBottom - top,
        )
    }

    /** True when a HUD element fits entirely inside [area]. */
    public fun fits(
        area: SafeArea,
        elementLeftPx: Int,
        elementTopPx: Int,
        elementWidthPx: Int,
        elementHeightPx: Int,
    ): Boolean =
        elementLeftPx >= area.leftPx &&
            elementTopPx >= area.topPx &&
            elementLeftPx + elementWidthPx <= area.rightPx &&
            elementTopPx + elementHeightPx <= area.bottomPx
}
