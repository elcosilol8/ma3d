package dev.ma3d.a11y

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Color-vision deficiency simulation (Brettel/Vienot simplified matrices). */
public enum class ColorVisionDeficiency { PROTANOPIA, DEUTERANOPIA, TRITANOPIA, ACHROMATOPSIA }

public object ColorVision {
    // Simulation matrices applied in linear RGB (Vienot et al. 1999).
    private val matrices: Map<ColorVisionDeficiency, DoubleArray> =
        mapOf(
            ColorVisionDeficiency.PROTANOPIA to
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
            ColorVisionDeficiency.DEUTERANOPIA to
                doubleArrayOf(
                    0.625,
                    0.375,
                    0.0,
                    0.7,
                    0.3,
                    0.0,
                    0.0,
                    0.3,
                    0.7,
                ),
            ColorVisionDeficiency.TRITANOPIA to
                doubleArrayOf(
                    0.95,
                    0.05,
                    0.0,
                    0.0,
                    0.433,
                    0.567,
                    0.0,
                    0.475,
                    0.525,
                ),
        )

    /** Simulates how 0xRRGGBB appears under [deficiency]; returns 0xRRGGBB. */
    public fun simulate(
        rgb: Int,
        deficiency: ColorVisionDeficiency,
    ): Int {
        val r = ((rgb shr 16) and 0xFF) / 255.0
        val g = ((rgb shr 8) and 0xFF) / 255.0
        val b = (rgb and 0xFF) / 255.0
        if (deficiency == ColorVisionDeficiency.ACHROMATOPSIA) {
            val gray = (0.2126 * r + 0.7152 * g + 0.0722 * b).coerceIn(0.0, 1.0)
            val v = (gray * 255).toInt()
            return (v shl 16) or (v shl 8) or v
        }
        val m = matrices.getValue(deficiency)
        val outR = (m[0] * r + m[1] * g + m[2] * b).coerceIn(0.0, 1.0)
        val outG = (m[3] * r + m[4] * g + m[5] * b).coerceIn(0.0, 1.0)
        val outB = (m[6] * r + m[7] * g + m[8] * b).coerceIn(0.0, 1.0)
        return ((outR * 255).toInt() shl 16) or ((outG * 255).toInt() shl 8) or (outB * 255).toInt()
    }

    /** True when two colors remain distinguishable under every deficiency. */
    public fun distinguishableUnderAll(
        a: Int,
        b: Int,
        minDistance: Double = 0.15,
    ): Boolean {
        for (deficiency in ColorVisionDeficiency.entries) {
            val sa = simulate(a, deficiency)
            val sb = simulate(b, deficiency)
            if (colorDistance(sa, sb) < minDistance) return false
        }
        return true
    }

    public fun colorDistance(
        a: Int,
        b: Int,
    ): Double {
        val dr = (((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) / 255.0
        val dg = (((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) / 255.0
        val db = ((a and 0xFF) - (b and 0xFF)) / 255.0
        return kotlin.math.sqrt(dr * dr + dg * dg + db * db)
    }
}

/** User accessibility settings model with validation and presets. */
public data class AccessibilitySettings(
    public val textScale: Float = 1f,
    public val highContrast: Boolean = false,
    public val reduceMotion: Boolean = false,
    public val reduceFlashing: Boolean = false,
    public val screenReaderEnabled: Boolean = false,
    public val colorVisionFilter: ColorVisionDeficiency? = null,
    public val subtitlesEnabled: Boolean = true,
    public val subtitleSizeScale: Float = 1f,
    public val holdToToggle: Boolean = false,
    public val aimAssistStrength: Float = 0f,
) {
    init {
        require(textScale in 0.8f..2.5f) { "textScale must be in [0.8, 2.5]" }
        require(subtitleSizeScale in 0.8f..2.5f) { "subtitleSizeScale must be in [0.8, 2.5]" }
        require(aimAssistStrength in 0f..1f) { "aimAssistStrength must be in [0,1]" }
    }

    /** Effective animation duration scale (0 = instant when reduceMotion). */
    public fun animationScale(): Float = if (reduceMotion) 0f else 1f

    /** Flash rate cap in Hz (WCAG: no more than 3 flashes/second). */
    public fun maxFlashRateHz(): Float = if (reduceFlashing) 0f else 3f

    public companion object {
        public fun lowVisionPreset(): AccessibilitySettings =
            AccessibilitySettings(
                textScale = 1.6f,
                highContrast = true,
                subtitleSizeScale = 1.6f,
            )

        public fun motorPreset(): AccessibilitySettings =
            AccessibilitySettings(
                holdToToggle = true,
                aimAssistStrength = 0.6f,
                reduceMotion = true,
            )
    }
}

/** Focus navigation over a 2D layout of focusable elements (spatial nav). */
public data class FocusableElement(
    public val id: String,
    public val x: Float,
    public val y: Float,
    public val width: Float,
    public val height: Float,
    public val enabled: Boolean = true,
) {
    public val centerX: Float get() = x + width / 2f
    public val centerY: Float get() = y + height / 2f
}

public enum class FocusDirection { LEFT, RIGHT, UP, DOWN }

public object SpatialFocusNavigator {
    /**
     * Picks the next element in [direction] from [currentId]: candidates must
     * lie in that direction; score favors alignment then distance.
     */
    public fun next(
        elements: List<FocusableElement>,
        currentId: String,
        direction: FocusDirection,
    ): String? {
        val current = elements.firstOrNull { it.id == currentId } ?: return null
        var best: FocusableElement? = null
        var bestScore = Float.POSITIVE_INFINITY
        for (candidate in elements) {
            if (candidate.id == currentId || !candidate.enabled) continue
            val dx = candidate.centerX - current.centerX
            val dy = candidate.centerY - current.centerY
            val primary: Float
            val secondary: Float
            when (direction) {
                FocusDirection.RIGHT -> {
                    if (dx <= 0f) continue
                    primary = dx
                    secondary = abs(dy)
                }
                FocusDirection.LEFT -> {
                    if (dx >= 0f) continue
                    primary = -dx
                    secondary = abs(dy)
                }
                FocusDirection.DOWN -> {
                    if (dy <= 0f) continue
                    primary = dy
                    secondary = abs(dx)
                }
                FocusDirection.UP -> {
                    if (dy >= 0f) continue
                    primary = -dy
                    secondary = abs(dx)
                }
            }
            // Alignment matters more than raw distance (standard spatial nav).
            val score = primary + secondary * 3f
            if (score < bestScore) {
                bestScore = score
                best = candidate
            }
        }
        return best?.id
    }
}

/** Subtitle cue with timing; validates reading speed (chars/second). */
public data class SubtitleCue(
    public val startSeconds: Double,
    public val endSeconds: Double,
    public val text: String,
    public val speaker: String? = null,
) {
    init {
        require(endSeconds > startSeconds) { "cue end must be after start" }
    }

    public val durationSeconds: Double get() = endSeconds - startSeconds
    public val charsPerSecond: Double get() = text.length / durationSeconds

    /** Broadcast guideline: <= 20 chars/second for comfortable reading. */
    public fun isReadable(maxCharsPerSecond: Double = 20.0): Boolean = charsPerSecond <= maxCharsPerSecond

    public fun displayText(): String = if (speaker != null) "$speaker: $text" else text
}

public class SubtitleTrack(
    cues: List<SubtitleCue>,
) {
    private val cues: List<SubtitleCue> = cues.sortedBy { it.startSeconds }

    public fun cueAt(timeSeconds: Double): SubtitleCue? = cues.firstOrNull { timeSeconds >= it.startSeconds && timeSeconds < it.endSeconds }

    public fun unreadableCues(): List<SubtitleCue> = cues.filter { !it.isReadable() }

    public fun overlappingCues(): List<Pair<SubtitleCue, SubtitleCue>> {
        val overlaps = mutableListOf<Pair<SubtitleCue, SubtitleCue>>()
        for (i in 0 until cues.size - 1) {
            if (cues[i].endSeconds > cues[i + 1].startSeconds) {
                overlaps.add(cues[i] to cues[i + 1])
            }
        }
        return overlaps
    }
}

/** Extended audit: touch target sizes, heading order, alt text, contrast pairs. */
public object A11yAuditExtended {
    public data class LayoutNode(
        public val id: String,
        public val role: String,
        public val label: String,
        public val widthDp: Float,
        public val heightDp: Float,
        public val headingLevel: Int = 0,
        public val children: List<LayoutNode> = emptyList(),
    )

    /** WCAG 2.5.8 minimum target size is 24dp; platform guidance is 48dp. */
    public fun auditLayout(
        root: LayoutNode,
        minTargetDp: Float = 48f,
    ): List<A11yIssue> {
        val issues = mutableListOf<A11yIssue>()
        var lastHeadingLevel = 0

        fun visit(node: LayoutNode) {
            if (node.role in setOf("button", "link", "checkbox", "switch", "slider")) {
                if (min(node.widthDp, node.heightDp) < minTargetDp) {
                    issues.add(
                        A11yIssue(
                            node.id,
                            "touch target ${node.widthDp}x${node.heightDp}dp below ${minTargetDp}dp",
                        ),
                    )
                }
                if (node.label.isBlank()) {
                    issues.add(A11yIssue(node.id, "interactive element without label"))
                }
            }
            if (node.role == "image" && node.label.isBlank()) {
                issues.add(A11yIssue(node.id, "image without alt text"))
            }
            if (node.headingLevel > 0) {
                if (lastHeadingLevel > 0 && node.headingLevel > lastHeadingLevel + 1) {
                    issues.add(
                        A11yIssue(
                            node.id,
                            "heading level jumps from $lastHeadingLevel to ${node.headingLevel}",
                        ),
                    )
                }
                lastHeadingLevel = max(lastHeadingLevel, node.headingLevel)
            }
            node.children.forEach(::visit)
        }
        visit(root)
        return issues
    }

    /** Checks foreground/background pairs against WCAG AA (4.5) / AAA (7). */
    public fun auditContrast(
        pairs: List<Triple<String, Int, Int>>,
        requiredRatio: Double = 4.5,
    ): List<A11yIssue> =
        pairs.mapNotNull { (id, foreground, background) ->
            val ratio = Contrast.ratio(foreground, background)
            if (ratio < requiredRatio) {
                A11yIssue(id, "contrast %.2f below required %.2f".format(java.util.Locale.ROOT, ratio, requiredRatio))
            } else {
                null
            }
        }
}
