package dev.ma3d.a11y

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/*
 * Visual accessibility depth: color-vision correction (daltonization, not
 * just simulation), palette auditing with concrete fix suggestions, flash
 * detection against WCAG limits, motion-comfort settings, subtitle
 * placement, and switch-access scanning / dwell input models.
 *
 * Color math works on packed 0xRRGGBB sRGB, matching [Contrast] and
 * [ColorVision]. Suggestions are deterministic searches, not guesses.
 */

/** Daltonization: shift colors so a deficient viewer can distinguish them. */
public object Daltonization {
    /**
     * Corrects [rgb] for [deficiency]: simulate, measure the error, and
     * redistribute the lost component into channels the viewer can see
     * (the classic Fidaner/Anagnostopoulos approach, simplified).
     */
    public fun correct(
        rgb: Int,
        deficiency: ColorVisionDeficiency,
    ): Int {
        if (deficiency == ColorVisionDeficiency.ACHROMATOPSIA) {
            // No hue to recover: push luminance apart from mid-gray instead.
            val simulated = ColorVision.simulate(rgb, deficiency)
            val gray = (simulated shr 16) and 0xFF
            val pushed = if (gray >= 128) min(255, gray + 40) else max(0, gray - 40)
            return (pushed shl 16) or (pushed shl 8) or pushed
        }
        val r = (rgb shr 16) and 0xFF
        val g = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF
        val simulated = ColorVision.simulate(rgb, deficiency)
        val sr = (simulated shr 16) and 0xFF
        val sg = (simulated shr 8) and 0xFF
        val sb = simulated and 0xFF
        val errorR = r - sr
        val errorG = g - sg
        val errorB = b - sb
        // Error redistribution (Fidaner et al.): keep red, shift the lost
        // red/green difference into green and blue, which the viewer sees.
        val correctedR = r
        val correctedG = (g + (0.7 * errorR + errorG)).toInt().coerceIn(0, 255)
        val correctedB = (b + (0.7 * errorR + errorB)).toInt().coerceIn(0, 255)
        return (correctedR shl 16) or (correctedG shl 8) or correctedB
    }

    /** Corrects a whole palette; returns corrected colors in input order. */
    public fun correctPalette(
        colors: List<Int>,
        deficiency: ColorVisionDeficiency,
    ): List<Int> = colors.map { correct(it, deficiency) }

    /**
     * Minimum pairwise distinguishability of a palette under a deficiency
     * (after optional correction). Below ~0.15 players will confuse colors.
     */
    public fun paletteMinDistance(
        colors: List<Int>,
        deficiency: ColorVisionDeficiency,
        corrected: Boolean = false,
    ): Double {
        if (colors.size < 2) return Double.POSITIVE_INFINITY
        val effective =
            colors.map { color ->
                val base = if (corrected) correct(color, deficiency) else color
                ColorVision.simulate(base, deficiency)
            }
        var minDistance = Double.POSITIVE_INFINITY
        for (i in effective.indices) {
            for (j in i + 1 until effective.size) {
                minDistance = min(minDistance, ColorVision.colorDistance(effective[i], effective[j]))
            }
        }
        return minDistance
    }
}

/** Okabe-Ito colorblind-safe palette (8 colors), the Studio default for charts/teams. */
public object SafePalettes {
    public val okabeIto: List<Int> =
        listOf(
            0x000000,
            0xE69F00,
            0x56B4E9,
            0x009E73,
            0xF0E442,
            0x0072B2,
            0xD55E00,
            0xCC79A7,
        )

    /** Team colors distinguishable under every deficiency (verified in tests). */
    public val teamColors: List<Int> = listOf(0x003F7F, 0xD55E00, 0xE69F00, 0xCC79A7)

    public fun isSafeUnderAll(
        colors: List<Int>,
        minDistance: Double = 0.12,
    ): Boolean =
        ColorVisionDeficiency.entries.all { deficiency ->
            Daltonization.paletteMinDistance(colors, deficiency) >= minDistance
        }
}

/** Palette audit: contrast pairs + deficiency distinguishability + fixes. */
public object PaletteAudit {
    public data class PaletteIssue(
        public val foreground: Int,
        public val background: Int,
        public val problem: String,
        public val suggestedForeground: Int?,
    )

    /**
     * Audits foreground/background pairs. For failing contrast, searches
     * lightness adjustments of the foreground (keeping hue) until AA
     * passes, and suggests that color — a concrete fix, not just a flag.
     */
    public fun auditPairs(
        pairs: List<Pair<Int, Int>>,
        requiredRatio: Double = 4.5,
    ): List<PaletteIssue> =
        pairs.mapNotNull { (foreground, background) ->
            val ratio = Contrast.ratio(foreground, background)
            if (ratio >= requiredRatio) {
                null
            } else {
                PaletteIssue(
                    foreground = foreground,
                    background = background,
                    problem = "contrast %.2f below %.2f".format(java.util.Locale.ROOT, ratio, requiredRatio),
                    suggestedForeground = suggestContrastFix(foreground, background, requiredRatio),
                )
            }
        }

    /**
     * Finds the closest color to [foreground] (lightness-only change in
     * HSL) that reaches [requiredRatio] against [background], searching
     * both darker and lighter. Null when even black/white cannot pass.
     */
    public fun suggestContrastFix(
        foreground: Int,
        background: Int,
        requiredRatio: Double = 4.5,
    ): Int? {
        if (Contrast.ratio(foreground, background) >= requiredRatio) return foreground
        val hsl = rgbToHsl(foreground)
        var best: Int? = null
        var bestDelta = Double.POSITIVE_INFINITY
        var step = 0.01
        while (step <= 1.0) {
            for (direction in listOf(-1.0, 1.0)) {
                val lightness = (hsl.third + direction * step).coerceIn(0.0, 1.0)
                val candidate = hslToRgb(hsl.first, hsl.second, lightness)
                if (Contrast.ratio(candidate, background) >= requiredRatio && step < bestDelta) {
                    best = candidate
                    bestDelta = step
                }
            }
            step += 0.01
        }
        return best
    }

    /** Pairs in a categorical palette that collapse under some deficiency. */
    public fun indistinguishablePairs(
        colors: List<Int>,
        minDistance: Double = 0.12,
    ): List<Triple<Int, Int, ColorVisionDeficiency>> {
        val result = mutableListOf<Triple<Int, Int, ColorVisionDeficiency>>()
        for (deficiency in ColorVisionDeficiency.entries) {
            for (i in colors.indices) {
                for (j in i + 1 until colors.size) {
                    val a = ColorVision.simulate(colors[i], deficiency)
                    val b = ColorVision.simulate(colors[j], deficiency)
                    if (ColorVision.colorDistance(a, b) < minDistance) {
                        result.add(Triple(colors[i], colors[j], deficiency))
                    }
                }
            }
        }
        return result
    }

    internal fun rgbToHsl(rgb: Int): Triple<Double, Double, Double> {
        val r = ((rgb shr 16) and 0xFF) / 255.0
        val g = ((rgb shr 8) and 0xFF) / 255.0
        val b = (rgb and 0xFF) / 255.0
        val maxChannel = maxOf(r, g, b)
        val minChannel = minOf(r, g, b)
        val lightness = (maxChannel + minChannel) / 2.0
        if (maxChannel == minChannel) return Triple(0.0, 0.0, lightness)
        val delta = maxChannel - minChannel
        val saturation =
            if (lightness > 0.5) delta / (2.0 - maxChannel - minChannel) else delta / (maxChannel + minChannel)
        val hue =
            when (maxChannel) {
                r -> ((g - b) / delta + if (g < b) 6.0 else 0.0) / 6.0
                g -> ((b - r) / delta + 2.0) / 6.0
                else -> ((r - g) / delta + 4.0) / 6.0
            }
        return Triple(hue, saturation, lightness)
    }

    internal fun hslToRgb(
        hue: Double,
        saturation: Double,
        lightness: Double,
    ): Int {
        fun channel(
            p: Double,
            q: Double,
            t0: Double,
        ): Double {
            var t = t0
            if (t < 0) t += 1.0
            if (t > 1) t -= 1.0
            return when {
                t < 1.0 / 6.0 -> p + (q - p) * 6.0 * t
                t < 0.5 -> q
                t < 2.0 / 3.0 -> p + (q - p) * (2.0 / 3.0 - t) * 6.0
                else -> p
            }
        }
        val r: Double
        val g: Double
        val b: Double
        if (saturation == 0.0) {
            r = lightness
            g = lightness
            b = lightness
        } else {
            val q = if (lightness < 0.5) lightness * (1.0 + saturation) else lightness + saturation - lightness * saturation
            val p = 2.0 * lightness - q
            r = channel(p, q, hue + 1.0 / 3.0)
            g = channel(p, q, hue)
            b = channel(p, q, hue - 1.0 / 3.0)
        }
        return ((r * 255).toInt().coerceIn(0, 255) shl 16) or
            ((g * 255).toInt().coerceIn(0, 255) shl 8) or
            (b * 255).toInt().coerceIn(0, 255)
    }
}

/**
 * Flash detection over a luminance time series (WCAG 2.3.1: no more than
 * 3 flashes per second; a flash is a pair of opposing luminance changes
 * of at least 0.1 with the darker state below 0.8). Used by the editor to
 * warn about strobing effects and by settings to cap them.
 */
public object FlashDetection {
    public data class FlashReport(
        public val flashCount: Int,
        public val maxFlashesInOneSecond: Int,
        public val passesWcag: Boolean,
        public val worstWindowStartSeconds: Double,
    )

    /**
     * Analyzes (timeSeconds, relativeLuminance) samples. Detects flash
     * peaks: direction reversals with amplitude >= [minAmplitude].
     */
    public fun analyze(
        samples: List<Pair<Double, Double>>,
        minAmplitude: Double = 0.1,
    ): FlashReport {
        if (samples.size < 3) return FlashReport(0, 0, true, 0.0)
        val sorted = samples.sortedBy { it.first }
        val flashTimes = mutableListOf<Double>()
        var direction = 0
        var extreme = sorted[0].second
        var extremeTime = sorted[0].first
        for ((time, luminance) in sorted.drop(1)) {
            val delta = luminance - extreme
            when {
                direction >= 0 && delta > 0 -> {
                    extreme = luminance
                    extremeTime = time
                }
                direction <= 0 && delta < 0 -> {
                    extreme = luminance
                    extremeTime = time
                }
                abs(delta) >= minAmplitude -> {
                    // Direction reversal with enough amplitude: one flash
                    // completes at the previous extreme.
                    if (direction != 0) {
                        flashTimes.add(extremeTime)
                    }
                    direction = if (delta > 0) 1 else -1
                    extreme = luminance
                    extremeTime = time
                }
            }
            if (direction == 0 && abs(delta) >= minAmplitude) {
                direction = if (delta > 0) 1 else -1
            }
        }
        var maxInWindow = 0
        var worstStart = 0.0
        for (start in flashTimes) {
            val inWindow = flashTimes.count { it >= start && it < start + 1.0 }
            if (inWindow > maxInWindow) {
                maxInWindow = inWindow
                worstStart = start
            }
        }
        return FlashReport(
            flashCount = flashTimes.size,
            maxFlashesInOneSecond = maxInWindow,
            passesWcag = maxInWindow <= 3,
            worstWindowStartSeconds = worstStart,
        )
    }

    /** Red-flash check: saturated red transitions are especially hazardous. */
    public fun hasSaturatedRedFlash(colors: List<Int>): Boolean {
        var transitions = 0
        var previousRed = false
        for (color in colors) {
            val r = (color shr 16) and 0xFF
            val g = (color shr 8) and 0xFF
            val b = color and 0xFF
            val saturatedRed = r > 200 && g < 80 && b < 80
            if (saturatedRed != previousRed && (saturatedRed || previousRed)) {
                transitions++
            }
            previousRed = saturatedRed
        }
        return transitions >= 6
    }
}

/** Motion-comfort settings (camera sickness): FOV, vignette, bob, shake. */
public data class MotionComfortSettings(
    public val fieldOfViewDegrees: Float = 75f,
    public val vignetteStrength: Float = 0f,
    public val cameraBobEnabled: Boolean = true,
    public val cameraShakeScale: Float = 1f,
    public val motionBlurEnabled: Boolean = true,
    public val snapTurningDegrees: Float = 0f,
) {
    init {
        require(fieldOfViewDegrees in 40f..120f) { "FOV must be in [40, 120]" }
        require(vignetteStrength in 0f..1f) { "vignetteStrength must be in [0, 1]" }
        require(cameraShakeScale in 0f..1f) { "cameraShakeScale must be in [0, 1]" }
        require(snapTurningDegrees == 0f || snapTurningDegrees in 15f..90f) {
            "snap turning is off (0) or 15..90 degrees"
        }
    }

    /** Effective shake after comfort scaling; reduce-motion forces zero. */
    public fun effectiveShake(
        baseShake: Float,
        reduceMotion: Boolean,
    ): Float = if (reduceMotion) 0f else baseShake * cameraShakeScale

    public companion object {
        public fun comfortPreset(): MotionComfortSettings =
            MotionComfortSettings(
                fieldOfViewDegrees = 90f,
                vignetteStrength = 0.5f,
                cameraBobEnabled = false,
                cameraShakeScale = 0.25f,
                motionBlurEnabled = false,
                snapTurningDegrees = 45f,
            )
    }
}

/** Subtitle presentation: size, background, placement, speaker distinction. */
public data class SubtitlePresentation(
    public val sizeScale: Float = 1f,
    public val backgroundOpacity: Float = 0.6f,
    public val textColor: Int = 0xFFFFFF,
    public val backgroundColor: Int = 0x000000,
    public val bottomMarginFraction: Float = 0.08f,
    public val speakerColors: Boolean = true,
    public val maxLines: Int = 2,
) {
    init {
        require(sizeScale in 0.8f..2.5f) { "sizeScale must be in [0.8, 2.5]" }
        require(backgroundOpacity in 0f..1f) { "backgroundOpacity must be in [0, 1]" }
        require(maxLines in 1..4) { "maxLines must be in [1, 4]" }
    }

    /** Effective contrast of text over the (translucent) background on a bright scene. */
    public fun worstCaseContrast(sceneColor: Int = 0xFFFFFF): Double {
        val blended = blend(backgroundColor, sceneColor, backgroundOpacity)
        return Contrast.ratio(textColor, blended)
    }

    public fun passesContrast(): Boolean = worstCaseContrast() >= 4.5

    /** Speaker color from the safe palette, stable per speaker index. */
    public fun speakerColor(speakerIndex: Int): Int =
        if (speakerColors) {
            SafePalettes.okabeIto[1 + speakerIndex.mod(SafePalettes.okabeIto.size - 1)]
        } else {
            textColor
        }

    /** Wraps cue text to [maxCharsPerLine], honoring maxLines (overflow reported). */
    public fun wrap(
        text: String,
        maxCharsPerLine: Int,
    ): Pair<List<String>, Boolean> {
        val words = text.split(' ')
        val lines = mutableListOf<String>()
        var current = StringBuilder()
        for (word in words) {
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (candidate.length <= maxCharsPerLine || current.isEmpty()) {
                current = StringBuilder(candidate)
            } else {
                lines.add(current.toString())
                current = StringBuilder(word)
            }
        }
        if (current.isNotEmpty()) lines.add(current.toString())
        val overflow = lines.size > maxLines
        return lines.take(maxLines) to overflow
    }

    private fun blend(
        foreground: Int,
        background: Int,
        alpha: Float,
    ): Int {
        fun channel(shift: Int): Int {
            val f = (foreground shr shift) and 0xFF
            val b = (background shr shift) and 0xFF
            return (f * alpha + b * (1f - alpha)).toInt().coerceIn(0, 255)
        }
        return (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }
}

/**
 * Switch-access scanning: highlights groups then items on a timer; one
 * switch press selects. Two-switch mode steps manually. Timing is driven
 * by the caller so it is deterministic and testable.
 */
public class SwitchScanner(
    public val groups: List<List<String>>,
    public val scanIntervalMillis: Long = 1_200L,
) {
    init {
        require(groups.isNotEmpty() && groups.all { it.isNotEmpty() }) { "need non-empty groups" }
        require(scanIntervalMillis >= 300) { "scan interval too fast to be usable" }
    }

    public enum class Phase { GROUP, ITEM, SELECTED }

    public var phase: Phase = Phase.GROUP
        private set
    public var highlightedGroup: Int = 0
        private set
    public var highlightedItem: Int = 0
        private set
    public var selectedId: String? = null
        private set
    private var lastAdvanceMillis: Long = 0

    /** Advances highlight when the interval elapses (auto-scan mode). */
    public fun tick(nowMillis: Long) {
        if (phase == Phase.SELECTED) return
        if (nowMillis - lastAdvanceMillis < scanIntervalMillis) return
        lastAdvanceMillis = nowMillis
        advance()
    }

    /** Manual step (second switch). */
    public fun advance() {
        when (phase) {
            Phase.GROUP -> highlightedGroup = (highlightedGroup + 1) % groups.size
            Phase.ITEM -> highlightedItem = (highlightedItem + 1) % groups[highlightedGroup].size
            Phase.SELECTED -> Unit
        }
    }

    /** Switch press: group -> item phase -> selection. Returns selected id when done. */
    public fun press(nowMillis: Long): String? {
        lastAdvanceMillis = nowMillis
        return when (phase) {
            Phase.GROUP -> {
                phase = Phase.ITEM
                highlightedItem = 0
                null
            }
            Phase.ITEM -> {
                phase = Phase.SELECTED
                selectedId = groups[highlightedGroup][highlightedItem]
                selectedId
            }
            Phase.SELECTED -> selectedId
        }
    }

    /** Back: item phase returns to group phase; selection resets. */
    public fun back() {
        when (phase) {
            Phase.ITEM -> phase = Phase.GROUP
            Phase.SELECTED -> {
                phase = Phase.GROUP
                selectedId = null
                highlightedGroup = 0
                highlightedItem = 0
            }
            Phase.GROUP -> Unit
        }
    }

    public fun highlightedId(): String? =
        when (phase) {
            Phase.GROUP -> groups[highlightedGroup].firstOrNull()
            Phase.ITEM -> groups[highlightedGroup][highlightedItem]
            Phase.SELECTED -> selectedId
        }

    public fun reset(nowMillis: Long) {
        phase = Phase.GROUP
        highlightedGroup = 0
        highlightedItem = 0
        selectedId = null
        lastAdvanceMillis = nowMillis
    }
}

/**
 * Dwell clicking: resting the pointer on a target for [dwellMillis]
 * activates it, with progress feedback and cancellation on leaving.
 */
public class DwellClicker(
    public val dwellMillis: Long = 900L,
    public val moveTolerancePx: Float = 12f,
) {
    private var targetId: String? = null
    private var sinceMillis: Long = 0
    private var anchorX: Float = 0f
    private var anchorY: Float = 0f
    private var fired: Boolean = false

    /** Feeds pointer position over [hoveredId]; returns the id when dwell completes. */
    public fun update(
        hoveredId: String?,
        xPx: Float,
        yPx: Float,
        nowMillis: Long,
    ): String? {
        if (hoveredId == null) {
            reset()
            return null
        }
        val moved = sqrt((xPx - anchorX) * (xPx - anchorX) + (yPx - anchorY) * (yPx - anchorY))
        if (hoveredId != targetId || moved > moveTolerancePx) {
            targetId = hoveredId
            sinceMillis = nowMillis
            anchorX = xPx
            anchorY = yPx
            fired = false
            return null
        }
        if (!fired && nowMillis - sinceMillis >= dwellMillis) {
            fired = true
            return targetId
        }
        return null
    }

    /** Dwell progress in [0, 1] for the radial indicator. */
    public fun progress(nowMillis: Long): Float {
        if (targetId == null) return 0f
        return ((nowMillis - sinceMillis).toFloat() / dwellMillis).coerceIn(0f, 1f)
    }

    public fun reset() {
        targetId = null
        fired = false
    }
}

/** Text readability rules for UI copy (line length, spacing, size floors). */
public object Readability {
    public data class Issue(
        public val problem: String,
    )

    public fun auditTextBlock(
        text: String,
        fontSizeSp: Float,
        lineHeightRatio: Float,
        maxCharsPerLine: Int = 75,
    ): List<Issue> {
        val issues = mutableListOf<Issue>()
        if (fontSizeSp < 12f) {
            issues.add(Issue("font size ${fontSizeSp}sp below 12sp floor"))
        }
        if (lineHeightRatio < 1.3f) {
            issues.add(Issue("line height ratio $lineHeightRatio below 1.3"))
        }
        for (line in text.split('\n')) {
            if (line.length > maxCharsPerLine) {
                issues.add(Issue("line of ${line.length} chars exceeds $maxCharsPerLine"))
                break
            }
        }
        if (text == text.uppercase() && text.length > 40) {
            issues.add(Issue("long all-caps text is hard to read"))
        }
        return issues
    }

    /** Flesch-style reading ease estimate for English/Spanish UI copy. */
    public fun readingEase(text: String): Double {
        val sentences = text.split('.', '!', '?').count { it.isNotBlank() }.coerceAtLeast(1)
        val words = text.split(' ', '\n').filter { it.isNotBlank() }
        if (words.isEmpty()) return 100.0
        val syllables = words.sumOf { countSyllables(it) }.coerceAtLeast(1)
        val wordsPerSentence = words.size.toDouble() / sentences
        val syllablesPerWord = syllables.toDouble() / words.size
        return 206.835 - 1.015 * wordsPerSentence - 84.6 * syllablesPerWord
    }

    private fun countSyllables(word: String): Int {
        val vowels = "aeiouáéíóúü"
        var count = 0
        var previousWasVowel = false
        for (char in word.lowercase()) {
            val isVowel = char in vowels
            if (isVowel && !previousWasVowel) count++
            previousWasVowel = isVowel
        }
        return max(1, count)
    }

    /** Luminance helper shared with flash analysis (relative, 0..1). */
    public fun relativeLuminance(rgb: Int): Double {
        fun channel(value: Int): Double {
            val c = value / 255.0
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel((rgb shr 16) and 0xFF) +
            0.7152 * channel((rgb shr 8) and 0xFF) +
            0.0722 * channel(rgb and 0xFF)
    }
}
