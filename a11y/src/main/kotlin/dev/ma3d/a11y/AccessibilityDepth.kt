package dev.ma3d.a11y

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

// Accessibility depth: subtitle timing/quality rules, WCAG contrast and
// colour-vision simulation, switch-scanning and dwell input models,
// screen-reader speech composition with verbosity levels, focus order
// geometry, motion-comfort transforms and a settings profile with
// presets. All pure and deterministic; platform bridges (TalkBack,
// Narrator, VoiceOver) consume these models. Zero telemetry.

/** One subtitle cue with speaker and sound-description support. */
public data class SubtitleCueModel(
    public val startMs: Long,
    public val endMs: Long,
    public val text: String,
    public val speaker: String = "",
    public val isSoundDescription: Boolean = false,
) {
    init {
        require(endMs > startMs) { "endMs must exceed startMs" }
        require(text.isNotBlank()) { "text must not be blank" }
    }

    public val durationMs: Long
        get() = endMs - startMs

    /** Characters per second; broadcast guidance caps near 20. */
    public fun charactersPerSecond(): Double = text.length * 1000.0 / durationMs

    public fun displayText(showSpeaker: Boolean = true): String =
        when {
            isSoundDescription -> "[$text]"
            showSpeaker && speaker.isNotBlank() -> "$speaker: $text"
            else -> text
        }
}

/** Quality finding for one cue, as a stable code plus cue index. */
public data class SubtitleFinding(
    public val cueIndex: Int,
    public val code: String,
)

/**
 * Subtitle track with lookup, overlap/gap analysis and readability
 * audit: reading speed, minimum duration, line length and overlaps.
 * Directional dialogue can be tagged with a speaker so the renderer
 * places the caption toward the sound source.
 */
public class SubtitleTrackModel(
    cues: List<SubtitleCueModel>,
) {
    public val cues: List<SubtitleCueModel> = cues.sortedBy { it.startMs }

    public fun cueAt(timeMs: Long): SubtitleCueModel? = cues.firstOrNull { timeMs >= it.startMs && timeMs < it.endMs }

    public fun cuesBetween(
        fromMs: Long,
        toMs: Long,
    ): List<SubtitleCueModel> = cues.filter { it.endMs > fromMs && it.startMs < toMs }

    public fun nextCueAfter(timeMs: Long): SubtitleCueModel? = cues.firstOrNull { it.startMs > timeMs }

    /** Total time captions are on screen, overlaps counted once. */
    public fun coveredMs(): Long {
        var total = 0L
        var mergedStart = -1L
        var mergedEnd = -1L
        for (cue in cues) {
            if (mergedStart < 0L) {
                mergedStart = cue.startMs
                mergedEnd = cue.endMs
            } else if (cue.startMs <= mergedEnd) {
                mergedEnd = max(mergedEnd, cue.endMs)
            } else {
                total += mergedEnd - mergedStart
                mergedStart = cue.startMs
                mergedEnd = cue.endMs
            }
        }
        if (mergedStart >= 0L) total += mergedEnd - mergedStart
        return total
    }

    public fun audit(
        maxCharactersPerSecond: Double = 20.0,
        minDurationMs: Long = 800L,
        maxLineLength: Int = 42,
    ): List<SubtitleFinding> {
        val findings = ArrayList<SubtitleFinding>()
        for ((index, cue) in cues.withIndex()) {
            if (cue.charactersPerSecond() > maxCharactersPerSecond) {
                findings += SubtitleFinding(index, "reading-too-fast")
            }
            if (cue.durationMs < minDurationMs) {
                findings += SubtitleFinding(index, "too-short")
            }
            if (cue.text.lines().any { it.length > maxLineLength }) {
                findings += SubtitleFinding(index, "line-too-long")
            }
            if (index > 0 && cue.startMs < cues[index - 1].endMs) {
                findings += SubtitleFinding(index, "overlaps-previous")
            }
        }
        return findings
    }

    /** Shifts every cue by [offsetMs], clamping the first start at 0. */
    public fun shifted(offsetMs: Long): SubtitleTrackModel =
        SubtitleTrackModel(
            cues.map { cue ->
                val start = max(0L, cue.startMs + offsetMs)
                cue.copy(startMs = start, endMs = max(start + 1, cue.endMs + offsetMs))
            },
        )
}

/** sRGB colour with WCAG luminance/contrast and vision simulation. */
public data class RgbColor(
    public val red: Int,
    public val green: Int,
    public val blue: Int,
) {
    init {
        require(red in 0..255 && green in 0..255 && blue in 0..255) { "channels must be in 0..255" }
    }

    private fun linearise(channel: Int): Double {
        val srgb = channel / 255.0
        return if (srgb <= 0.04045) srgb / 12.92 else ((srgb + 0.055) / 1.055).pow(2.4)
    }

    /** WCAG 2.x relative luminance in [0, 1]. */
    public fun relativeLuminance(): Double = 0.2126 * linearise(red) + 0.7152 * linearise(green) + 0.0722 * linearise(blue)

    /** Contrast ratio against [other], in [1, 21]. */
    public fun contrastRatio(other: RgbColor): Double {
        val mine = relativeLuminance()
        val theirs = other.relativeLuminance()
        val lighter = max(mine, theirs)
        val darker = min(mine, theirs)
        return (lighter + 0.05) / (darker + 0.05)
    }

    public fun meetsWcagAa(
        other: RgbColor,
        largeText: Boolean = false,
    ): Boolean = contrastRatio(other) >= if (largeText) 3.0 else 4.5

    public fun meetsWcagAaa(
        other: RgbColor,
        largeText: Boolean = false,
    ): Boolean = contrastRatio(other) >= if (largeText) 4.5 else 7.0

    /** Blends toward [other] by [fraction] in linear space. */
    public fun blend(
        other: RgbColor,
        fraction: Double,
    ): RgbColor {
        val f = fraction.coerceIn(0.0, 1.0)

        fun mix(
            a: Int,
            b: Int,
        ): Int {
            val linear = linearise(a) * (1.0 - f) + linearise(b) * f
            val srgb = if (linear <= 0.0031308) linear * 12.92 else 1.055 * linear.pow(1.0 / 2.4) - 0.055
            return (srgb * 255.0 + 0.5).toInt().coerceIn(0, 255)
        }
        return RgbColor(mix(red, other.red), mix(green, other.green), mix(blue, other.blue))
    }

    public companion object {
        public val BLACK: RgbColor = RgbColor(0, 0, 0)
        public val WHITE: RgbColor = RgbColor(255, 255, 255)
    }
}

/** Colour-vision deficiency kinds simulated by [ColorVisionSimulation]. */
public enum class VisionDeficiency { PROTANOPIA, DEUTERANOPIA, TRITANOPIA, ACHROMATOPSIA }

/**
 * Colour-vision simulation with the Machado-style 3x3 matrices, plus a
 * distinguishability check so gameplay-critical colour pairs (team
 * colours, rarity tiers) can be audited before shipping.
 */
public object ColorVisionSimulation {
    private val matrices: Map<VisionDeficiency, DoubleArray> =
        mapOf(
            VisionDeficiency.PROTANOPIA to
                doubleArrayOf(
                    0.567,
                    0.433,
                    0.0,
                    0.558,
                    0.442,
                    0.0,
                    0.0,
                    0.242,
                    0.758,
                ),
            VisionDeficiency.DEUTERANOPIA to
                doubleArrayOf(
                    0.625,
                    0.375,
                    0.0,
                    0.700,
                    0.300,
                    0.0,
                    0.0,
                    0.300,
                    0.700,
                ),
            VisionDeficiency.TRITANOPIA to
                doubleArrayOf(
                    0.950,
                    0.050,
                    0.0,
                    0.0,
                    0.433,
                    0.567,
                    0.0,
                    0.475,
                    0.525,
                ),
            VisionDeficiency.ACHROMATOPSIA to
                doubleArrayOf(
                    0.299,
                    0.587,
                    0.114,
                    0.299,
                    0.587,
                    0.114,
                    0.299,
                    0.587,
                    0.114,
                ),
        )

    public fun simulate(
        color: RgbColor,
        deficiency: VisionDeficiency,
    ): RgbColor {
        val m = matrices.getValue(deficiency)

        fun channel(row: Int): Int {
            val value = m[row * 3] * color.red + m[row * 3 + 1] * color.green + m[row * 3 + 2] * color.blue
            return (value + 0.5).toInt().coerceIn(0, 255)
        }
        return RgbColor(channel(0), channel(1), channel(2))
    }

    /** Euclidean distance in RGB space after simulation. */
    public fun simulatedDistance(
        first: RgbColor,
        second: RgbColor,
        deficiency: VisionDeficiency,
    ): Double {
        val a = simulate(first, deficiency)
        val b = simulate(second, deficiency)
        val dr = (a.red - b.red).toDouble()
        val dg = (a.green - b.green).toDouble()
        val db = (a.blue - b.blue).toDouble()
        return sqrt(dr * dr + dg * dg + db * db)
    }

    /**
     * True when [first] and [second] stay distinguishable (distance at
     * least [threshold]) under every simulated deficiency.
     */
    public fun pairIsSafe(
        first: RgbColor,
        second: RgbColor,
        threshold: Double = 60.0,
    ): Boolean = VisionDeficiency.entries.all { simulatedDistance(first, second, it) >= threshold }
}

/** One item in a switch-scanning group. */
public data class ScanItem(
    public val id: Int,
    public val label: String,
    public val enabled: Boolean = true,
)

/**
 * Switch-access scanning: a highlight steps through items on a timer;
 * one switch press selects. Group scanning first steps through groups,
 * then items inside the chosen group, halving presses for big menus.
 * The model is clock-fed so tests drive it deterministically.
 */
public class SwitchScannerModel(
    public val scanIntervalMs: Long = 1200L,
) {
    private var groups: List<List<ScanItem>> = emptyList()
    private var groupIndex: Int = 0
    private var itemIndex: Int = -1
    private var lastAdvanceMs: Long = -1L

    public var scanning: Boolean = false
        private set
    public var selectedId: Int = -1
        private set

    init {
        require(scanIntervalMs > 0) { "scanIntervalMs must be > 0" }
    }

    public fun start(groups: List<List<ScanItem>>) {
        require(groups.isNotEmpty() && groups.all { it.isNotEmpty() }) { "groups must be non-empty" }
        this.groups = groups
        groupIndex = 0
        itemIndex = -1
        selectedId = -1
        scanning = true
        lastAdvanceMs = -1L
    }

    public fun stop() {
        scanning = false
    }

    /** Currently highlighted group, or -1 when not scanning. */
    public fun highlightedGroup(): Int = if (scanning) groupIndex else -1

    /** Currently highlighted item inside the group phase, if any. */
    public fun highlightedItem(): ScanItem? {
        if (!scanning || itemIndex < 0) return null
        return groups[groupIndex].getOrNull(itemIndex)
    }

    public val inItemPhase: Boolean
        get() = scanning && itemIndex >= 0

    /** Advances the highlight when the interval elapsed; returns true on move. */
    public fun tick(nowMs: Long): Boolean {
        if (!scanning) return false
        if (lastAdvanceMs < 0L) {
            lastAdvanceMs = nowMs
            return false
        }
        if (nowMs - lastAdvanceMs < scanIntervalMs) return false
        lastAdvanceMs = nowMs
        if (itemIndex < 0) {
            groupIndex = nextEnabledGroup(groupIndex)
        } else {
            itemIndex = nextEnabledItem(groupIndex, itemIndex)
        }
        return true
    }

    private fun nextEnabledGroup(from: Int): Int {
        var candidate = from
        repeat(groups.size) {
            candidate = (candidate + 1) % groups.size
            if (groups[candidate].any { it.enabled }) return candidate
        }
        return from
    }

    private fun nextEnabledItem(
        group: Int,
        from: Int,
    ): Int {
        val items = groups[group]
        var candidate = from
        repeat(items.size) {
            candidate = (candidate + 1) % items.size
            if (items[candidate].enabled) return candidate
        }
        return from
    }

    /**
     * Switch press: in group phase it enters the group; in item phase it
     * selects and returns the item id (also stopping the scan).
     */
    public fun press(): Int? {
        if (!scanning) return null
        if (itemIndex < 0) {
            val items = groups[groupIndex]
            itemIndex = items.indexOfFirst { it.enabled }.coerceAtLeast(0)
            return null
        }
        val item = groups[groupIndex][itemIndex]
        selectedId = item.id
        scanning = false
        return item.id
    }

    /** Back switch: leaves item phase, or stops from group phase. */
    public fun back() {
        if (!scanning) return
        if (itemIndex >= 0) {
            itemIndex = -1
        } else {
            scanning = false
        }
    }
}

/**
 * Dwell clicking for eye/head tracking: resting the pointer inside a
 * target radius for [dwellMs] activates it; leaving cancels. Progress is
 * exposed for the radial dwell indicator.
 */
public class DwellClickerModel(
    public val dwellMs: Long = 900L,
    public val radiusPx: Float = 28f,
) {
    private var targetId: Int = -1
    private var enteredAtMs: Long = -1L
    private var anchorX: Float = 0f
    private var anchorY: Float = 0f

    public var activations: Int = 0
        private set

    init {
        require(dwellMs > 0) { "dwellMs must be > 0" }
        require(radiusPx > 0f) { "radiusPx must be > 0" }
    }

    /** Feeds pointer position; returns the activated target id, if any. */
    public fun onPointer(
        hoveredTargetId: Int,
        xPx: Float,
        yPx: Float,
        nowMs: Long,
    ): Int? {
        if (hoveredTargetId < 0) {
            targetId = -1
            enteredAtMs = -1L
            return null
        }
        val moved = sqrt((xPx - anchorX) * (xPx - anchorX) + (yPx - anchorY) * (yPx - anchorY))
        if (hoveredTargetId != targetId || moved > radiusPx) {
            targetId = hoveredTargetId
            enteredAtMs = nowMs
            anchorX = xPx
            anchorY = yPx
            return null
        }
        if (nowMs - enteredAtMs >= dwellMs) {
            val activated = targetId
            targetId = -1
            enteredAtMs = -1L
            activations++
            return activated
        }
        return null
    }

    /** Dwell progress in [0, 1] for the indicator ring. */
    public fun progress(nowMs: Long): Float {
        if (targetId < 0 || enteredAtMs < 0L) return 0f
        return ((nowMs - enteredAtMs).toFloat() / dwellMs).coerceIn(0f, 1f)
    }

    public fun currentTarget(): Int = targetId
}

/** Verbosity for composed screen-reader speech. */
public enum class SpeechVerbosity { TERSE, NORMAL, VERBOSE }

/** A UI element described for speech composition. */
public data class SpeechElement(
    public val label: String,
    public val role: String = "",
    public val value: String = "",
    public val hint: String = "",
    public val positionInSet: Int = -1,
    public val setSize: Int = -1,
    public val disabled: Boolean = false,
)

/**
 * Composes what the screen reader speaks for an element at each
 * verbosity: terse is label only, normal adds role/value/state, verbose
 * adds hints and position in set ("3 of 8").
 */
public object SpeechComposer {
    public fun compose(
        element: SpeechElement,
        verbosity: SpeechVerbosity,
    ): String {
        val parts = ArrayList<String>()
        if (element.label.isNotBlank()) parts += element.label
        if (verbosity != SpeechVerbosity.TERSE) {
            if (element.role.isNotBlank()) parts += element.role
            if (element.value.isNotBlank()) parts += element.value
            if (element.disabled) parts += "disabled"
        }
        if (verbosity == SpeechVerbosity.VERBOSE) {
            if (element.positionInSet > 0 && element.setSize > 0) {
                parts += "${element.positionInSet} of ${element.setSize}"
            }
            if (element.hint.isNotBlank()) parts += element.hint
        }
        return parts.joinToString(", ")
    }

    /** Estimated speaking time at [wordsPerMinute] for queue planning. */
    public fun estimatedSpeechMs(
        text: String,
        wordsPerMinute: Int = 180,
    ): Long {
        require(wordsPerMinute > 0) { "wordsPerMinute must be > 0" }
        val words = text.split(Regex("\\s+")).count { it.isNotBlank() }
        if (words == 0) return 0L
        return words * 60_000L / wordsPerMinute
    }
}

/** Axis-aligned rectangle for focus geometry, in pixels. */
public data class FocusRect(
    public val id: Int,
    public val left: Int,
    public val top: Int,
    public val right: Int,
    public val bottom: Int,
) {
    public val centerX: Double
        get() = (left + right) / 2.0
    public val centerY: Double
        get() = (top + bottom) / 2.0
    public val width: Int
        get() = right - left
    public val height: Int
        get() = bottom - top
}

/** Direction for spatial (D-pad / arrow key) focus movement. */
public enum class FocusDirectionModel { LEFT, RIGHT, UP, DOWN }

/**
 * Spatial focus navigation: from the current element, candidates in the
 * requested direction are scored by primary-axis distance plus a
 * weighted cross-axis offset, the standard TV/gamepad heuristic.
 */
public object SpatialFocus {
    public fun next(
        current: FocusRect,
        candidates: List<FocusRect>,
        direction: FocusDirectionModel,
    ): FocusRect? {
        var best: FocusRect? = null
        var bestScore = Double.MAX_VALUE
        for (candidate in candidates) {
            if (candidate.id == current.id) continue
            val dx = candidate.centerX - current.centerX
            val dy = candidate.centerY - current.centerY
            val primary =
                when (direction) {
                    FocusDirectionModel.RIGHT -> dx
                    FocusDirectionModel.LEFT -> -dx
                    FocusDirectionModel.DOWN -> dy
                    FocusDirectionModel.UP -> -dy
                }
            if (primary <= 0.0) continue
            val cross =
                when (direction) {
                    FocusDirectionModel.LEFT, FocusDirectionModel.RIGHT -> abs(dy)
                    FocusDirectionModel.UP, FocusDirectionModel.DOWN -> abs(dx)
                }
            val score = primary + cross * 2.0
            if (score < bestScore) {
                bestScore = score
                best = candidate
            }
        }
        return best
    }

    /** Reading order: rows by vertical overlap, then left to right. */
    public fun readingOrder(rects: List<FocusRect>): List<FocusRect> {
        val rows = ArrayList<MutableList<FocusRect>>()
        for (rect in rects.sortedBy { it.top }) {
            val row = rows.lastOrNull()
            val overlaps = row != null && rect.top < row.maxOf { it.bottom } && rect.bottom > row.minOf { it.top }
            if (overlaps) row.add(rect) else rows += mutableListOf(rect)
        }
        return rows.flatMap { row -> row.sortedBy { it.left } }
    }
}

/**
 * Motion-comfort transform: scales camera shake, FOV kick and head bob
 * by user factors, and can replace flashing effects with fades. The
 * photosensitivity guard caps flash rate and luminance swing.
 */
public data class MotionComfortModel(
    public val shakeScale: Float = 1f,
    public val fovKickScale: Float = 1f,
    public val headBobScale: Float = 1f,
    public val reduceFlashing: Boolean = false,
    public val vignetteDuringMotion: Boolean = false,
) {
    init {
        require(shakeScale in 0f..1f) { "shakeScale must be in 0..1" }
        require(fovKickScale in 0f..1f) { "fovKickScale must be in 0..1" }
        require(headBobScale in 0f..1f) { "headBobScale must be in 0..1" }
    }

    public fun scaledShake(amplitude: Float): Float = amplitude * shakeScale

    public fun scaledFovKick(degrees: Float): Float = degrees * fovKickScale

    public fun scaledHeadBob(amplitude: Float): Float = amplitude * headBobScale

    /**
     * Clamps a flashing effect: with [reduceFlashing], luminance swing
     * is capped and the effective flash rate limited to 3 per second
     * (WCAG photosensitivity guidance).
     */
    public fun clampedFlash(
        luminanceSwing: Float,
        flashesPerSecond: Float,
    ): Pair<Float, Float> =
        if (reduceFlashing) {
            min(luminanceSwing, 0.2f) to min(flashesPerSecond, 3f)
        } else {
            luminanceSwing to flashesPerSecond
        }

    public companion object {
        public fun fullComfort(): MotionComfortModel =
            MotionComfortModel(
                shakeScale = 0f,
                fovKickScale = 0f,
                headBobScale = 0f,
                reduceFlashing = true,
                vignetteDuringMotion = true,
            )

        public fun defaults(): MotionComfortModel = MotionComfortModel()
    }
}

/**
 * Bundled accessibility settings profile with presets. Applying a preset
 * is a starting point the player can then tweak field by field; the
 * profile serialises to a stable key/value map for the save file.
 */
public data class AccessibilityProfile(
    public val subtitlesEnabled: Boolean = true,
    public val subtitleScalePercent: Int = 100,
    public val speakerLabels: Boolean = true,
    public val soundDescriptions: Boolean = false,
    public val highContrastUi: Boolean = false,
    public val colorVisionMode: VisionDeficiency? = null,
    public val screenReaderEnabled: Boolean = false,
    public val speechVerbosity: SpeechVerbosity = SpeechVerbosity.NORMAL,
    public val motionComfort: MotionComfortModel = MotionComfortModel.defaults(),
    public val holdToToggle: Boolean = false,
    public val aimAssistPercent: Int = 0,
    public val textScalePercent: Int = 100,
) {
    init {
        require(subtitleScalePercent in 50..300) { "subtitleScalePercent must be in 50..300" }
        require(aimAssistPercent in 0..100) { "aimAssistPercent must be in 0..100" }
        require(textScalePercent in 50..300) { "textScalePercent must be in 50..300" }
    }

    public fun toMap(): Map<String, String> =
        linkedMapOf(
            "subtitles" to subtitlesEnabled.toString(),
            "subtitleScale" to subtitleScalePercent.toString(),
            "speakerLabels" to speakerLabels.toString(),
            "soundDescriptions" to soundDescriptions.toString(),
            "highContrast" to highContrastUi.toString(),
            "colorVision" to (colorVisionMode?.name ?: "NONE"),
            "screenReader" to screenReaderEnabled.toString(),
            "verbosity" to speechVerbosity.name,
            "shakeScale" to motionComfort.shakeScale.toString(),
            "fovKickScale" to motionComfort.fovKickScale.toString(),
            "headBobScale" to motionComfort.headBobScale.toString(),
            "reduceFlashing" to motionComfort.reduceFlashing.toString(),
            "holdToToggle" to holdToToggle.toString(),
            "aimAssist" to aimAssistPercent.toString(),
            "textScale" to textScalePercent.toString(),
        )

    public companion object {
        public fun fromMap(values: Map<String, String>): AccessibilityProfile {
            fun bool(
                key: String,
                fallback: Boolean,
            ): Boolean = values[key]?.toBooleanStrictOrNull() ?: fallback

            fun int(
                key: String,
                fallback: Int,
            ): Int = values[key]?.toIntOrNull() ?: fallback

            fun float(
                key: String,
                fallback: Float,
            ): Float = values[key]?.toFloatOrNull() ?: fallback
            val defaults = AccessibilityProfile()
            return AccessibilityProfile(
                subtitlesEnabled = bool("subtitles", defaults.subtitlesEnabled),
                subtitleScalePercent = int("subtitleScale", 100).coerceIn(50, 300),
                speakerLabels = bool("speakerLabels", true),
                soundDescriptions = bool("soundDescriptions", false),
                highContrastUi = bool("highContrast", false),
                colorVisionMode = VisionDeficiency.entries.firstOrNull { it.name == values["colorVision"] },
                screenReaderEnabled = bool("screenReader", false),
                speechVerbosity =
                    SpeechVerbosity.entries.firstOrNull { it.name == values["verbosity"] }
                        ?: SpeechVerbosity.NORMAL,
                motionComfort =
                    MotionComfortModel(
                        shakeScale = float("shakeScale", 1f).coerceIn(0f, 1f),
                        fovKickScale = float("fovKickScale", 1f).coerceIn(0f, 1f),
                        headBobScale = float("headBobScale", 1f).coerceIn(0f, 1f),
                        reduceFlashing = bool("reduceFlashing", false),
                    ),
                holdToToggle = bool("holdToToggle", false),
                aimAssistPercent = int("aimAssist", 0).coerceIn(0, 100),
                textScalePercent = int("textScale", 100).coerceIn(50, 300),
            )
        }

        /** Preset for low vision: big text, high contrast, narration. */
        public fun lowVision(): AccessibilityProfile =
            AccessibilityProfile(
                subtitleScalePercent = 200,
                highContrastUi = true,
                screenReaderEnabled = true,
                speechVerbosity = SpeechVerbosity.VERBOSE,
                textScalePercent = 175,
            )

        /** Preset for hearing: full captions with sound descriptions. */
        public fun deafOrHardOfHearing(): AccessibilityProfile =
            AccessibilityProfile(
                subtitlesEnabled = true,
                subtitleScalePercent = 125,
                speakerLabels = true,
                soundDescriptions = true,
            )

        /** Preset for motor: toggles instead of holds, aim assist. */
        public fun motor(): AccessibilityProfile =
            AccessibilityProfile(
                holdToToggle = true,
                aimAssistPercent = 60,
                motionComfort = MotionComfortModel.fullComfort(),
            )
    }
}
