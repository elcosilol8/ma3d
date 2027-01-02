package dev.ma3d.editor

import kotlin.math.abs

/*
 * Wave-9 Studio quality audit: accessibility and localisation checked
 * against the real theme specs and the real EN/ES string tables.
 *
 * Emanuel's decisions: localisation and accessibility are first-class,
 * English docs with Spanish first-class, D2 identity (white on pure
 * black) as the default theme. This audit proves those properties
 * instead of asserting them: WCAG contrast for every text/background
 * pair in every theme, focus-order and target-size rules for panel
 * chrome, placeholder parity, untranslated-string detection and a
 * pseudo-localisation preview for layout stress. Deterministic rules
 * only — no AI in Studio.
 */

/** WCAG conformance band for a contrast ratio. */
public enum class ContrastLevel {
    FAIL,
    AA_LARGE,
    AA,
    AAA,
    ;

    public companion object {
        /** Bands: <3 fail, 3 AA large text, 4.5 AA, 7 AAA. */
        public fun of(ratio: Double): ContrastLevel =
            when {
                ratio >= 7.0 -> AAA
                ratio >= 4.5 -> AA
                ratio >= 3.0 -> AA_LARGE
                else -> FAIL
            }
    }
}

/** One foreground/background pair measured in one theme. */
public data class ContrastPair(
    public val themeId: StudioThemeId,
    public val pairName: String,
    public val foregroundArgb: Int,
    public val backgroundArgb: Int,
    public val ratio: Double,
    public val requiredRatio: Double,
) {
    public val level: ContrastLevel get() = ContrastLevel.of(ratio)
    public val passes: Boolean get() = ratio >= requiredRatio

    public fun label(locale: StudioLocale): String =
        StudioStrings.text(
            locale,
            "a11y.contrastPair",
            mapOf(
                "pair" to pairName,
                "ratio" to formatDecimal(ratio),
                "verdict" to
                    StudioStrings.text(
                        locale,
                        if (passes) "quality.pass" else "quality.fail",
                    ),
            ),
        )
}

/** Contrast audit of one theme spec. */
public data class ThemeContrastReport(
    public val spec: StudioThemeSpec,
    public val pairs: List<ContrastPair>,
) {
    public val failures: List<ContrastPair> get() = pairs.filter { !it.passes }
    public val worstRatio: Double get() = pairs.minOfOrNull { it.ratio } ?: 0.0
    public val passes: Boolean get() = failures.isEmpty()

    /** D2 identity check: pure black window, white primary text/accent. */
    public val isD2Identity: Boolean
        get() =
            spec.id == StudioThemeId.D2_MONO &&
                spec.windowBackground == 0xFF000000.toInt() &&
                spec.textPrimary == 0xFFFFFFFF.toInt() &&
                spec.accent == 0xFFFFFFFF.toInt()
}

/** One focusable element in panel chrome, for order/target audits. */
public data class FocusNode(
    public val id: String,
    public val label: String,
    public val x: Float,
    public val y: Float,
    public val widthDp: Float,
    public val heightDp: Float,
    public val enabled: Boolean = true,
    /** Explicit next-focus override; null = reading order. */
    public val nextId: String? = null,
) {
    public val minDimensionDp: Float get() = minOf(widthDp, heightDp)
    public val isSmallTarget: Boolean get() = minDimensionDp < MIN_TARGET_DP
    public val isLargeTarget: Boolean get() = minDimensionDp >= LARGE_TARGET_DP

    public companion object {
        public const val MIN_TARGET_DP: Float = 24f
        public const val LARGE_TARGET_DP: Float = 40f
    }
}

/** Focus-order audit result: order, traps, unreachable, labels. */
public data class FocusAuditReport(
    public val order: List<String>,
    public val traps: List<List<String>>,
    public val unreachable: List<String>,
    public val duplicateIds: List<String>,
    public val blankLabels: List<String>,
    public val smallTargets: List<String>,
    public val largeTargetFraction: Double,
) {
    public val passes: Boolean
        get() = traps.isEmpty() && duplicateIds.isEmpty() && blankLabels.isEmpty()
}

/** One localisation problem found in the EN/ES tables. */
public data class I18nIssue(
    public val key: String,
    public val code: String,
    public val detail: String,
)

/** Localisation audit over the shipped string tables. */
public data class I18nAuditReport(
    public val keyCount: Int,
    public val missingInEs: List<String>,
    public val missingInEn: List<String>,
    public val placeholderIssues: List<I18nIssue>,
    public val untranslatedCandidates: List<String>,
    public val pluralIssues: List<I18nIssue>,
    public val meanExpansionRatio: Double,
    public val longestExpansion: Pair<String, Double>?,
    public val a11yKeyCount: Int,
) {
    public val passes: Boolean
        get() =
            missingInEs.isEmpty() &&
                missingInEn.isEmpty() &&
                placeholderIssues.isEmpty() &&
                pluralIssues.isEmpty()

    public val coveragePercent: Double
        get() =
            if (keyCount == 0) {
                0.0
            } else {
                (keyCount - missingInEs.size) * 100.0 / keyCount
            }
}

/** Combined quality report for the Studio Quality panel. */
public data class StudioQualityReport(
    public val themes: List<ThemeContrastReport>,
    public val focus: FocusAuditReport,
    public val i18n: I18nAuditReport,
    public val activeThemeId: StudioThemeId,
) {
    public val activeTheme: ThemeContrastReport
        get() = themes.first { it.spec.id == activeThemeId }

    /** 0..100 across contrast, focus and localisation. */
    public val score: Int
        get() {
            var value = 100
            value -= themes.sumOf { it.failures.size } * 4
            value -= focus.traps.size * 10
            value -= focus.blankLabels.size * 3
            value -= focus.smallTargets.size
            value -= i18n.missingInEs.size * 5
            value -= i18n.placeholderIssues.size * 5
            value -= i18n.pluralIssues.size * 3
            return value.coerceIn(0, 100)
        }

    public fun markdown(locale: StudioLocale): String {
        fun text(
            key: String,
            args: Map<String, Any> = emptyMap(),
        ): String = StudioStrings.text(locale, key, args)
        val lines = mutableListOf<String>()
        lines.add("# ${text("quality.title")}")
        lines.add("")
        lines.add("- ${text("quality.score")}: $score/100")
        lines.add("- ${text("quality.d2")}: ${themes.firstOrNull { it.isD2Identity } != null}")
        lines.add("")
        lines.add("## ${text("quality.contrast")}")
        for (theme in themes) {
            lines.add(
                "- ${theme.spec.id.displayName}: " +
                    "${text("quality.ratio", mapOf("ratio" to formatDecimal(theme.worstRatio)))} " +
                    text(if (theme.passes) "quality.pass" else "quality.fail"),
            )
            for (failure in theme.failures) {
                lines.add("  - ${failure.label(locale)}")
            }
        }
        lines.add("")
        lines.add("## ${text("quality.focus")}")
        lines.add("- ${text("quality.traps", mapOf("count" to focus.traps.size))}")
        lines.add(
            "- ${text("quality.smallTargets", mapOf("count" to focus.smallTargets.size))}",
        )
        lines.add("- order: ${focus.order.joinToString(" → ")}")
        lines.add("")
        lines.add("## ${text("quality.i18n")}")
        lines.add("- ${text("quality.keys", mapOf("count" to i18n.keyCount))}")
        lines.add(
            "- ${text("quality.placeholderIssues", mapOf("count" to i18n.placeholderIssues.size))}",
        )
        lines.add(
            "- ${text("quality.untranslated", mapOf("count" to i18n.untranslatedCandidates.size))}",
        )
        lines.add(
            "- ${text("quality.expansion", mapOf("ratio" to formatDecimal(i18n.meanExpansionRatio)))}",
        )
        return lines.joinToString("\n") + "\n"
    }

    public fun json(): String =
        "{" +
            "\"score\":$score," +
            "\"activeTheme\":\"${activeThemeId.name}\"," +
            "\"contrastFailures\":${themes.sumOf { it.failures.size }}," +
            "\"focusTraps\":${focus.traps.size}," +
            "\"smallTargets\":${focus.smallTargets.size}," +
            "\"i18nKeys\":${i18n.keyCount}," +
            "\"missingInEs\":${i18n.missingInEs.size}," +
            "\"placeholderIssues\":${i18n.placeholderIssues.size}," +
            "\"untranslatedCandidates\":${i18n.untranslatedCandidates.size}}"
}

/** The audit rules. Pure functions over specs, nodes and string tables. */
public object StudioQualityAudit {
    /**
     * Strings allowed to be identical in EN/ES (proper nouns, symbols,
     * cognates). Anything else identical is flagged for review — a
     * candidate, not a verdict.
     */
    public val untranslatedAllowlist: Set<String> =
        setOf(
            "panel.inspector",
            "panel.deepInspector",
            "panel.profilerDeep",
            "panel.visualSync",
            "panel.assetInsights",
            "build.platform.android",
            "build.platform.web",
            "diag.bounds",
            "visual.minimap",
            "profilerDeep.memory",
            "profilerDeep.gc",
            "quality.d2",
            "timeline.flame",
            "debugger.breakpoints",
        )

    private fun rgba(argb: Int): Rgba =
        Rgba(
            ((argb shr 16) and 0xFF) / 255f,
            ((argb shr 8) and 0xFF) / 255f,
            (argb and 0xFF) / 255f,
        )

    public fun contrastRatio(
        foregroundArgb: Int,
        backgroundArgb: Int,
    ): Double = ColorMath.contrastRatio(rgba(foregroundArgb), rgba(backgroundArgb)).toDouble()

    /** Every text-bearing pair a panel can render, with its WCAG bar. */
    public fun auditTheme(spec: StudioThemeSpec): ThemeContrastReport {
        fun pair(
            name: String,
            foreground: Int,
            background: Int,
            required: Double,
        ): ContrastPair =
            ContrastPair(
                themeId = spec.id,
                pairName = name,
                foregroundArgb = foreground,
                backgroundArgb = background,
                ratio = contrastRatio(foreground, background),
                requiredRatio = required,
            )
        val pairs =
            listOf(
                pair("textPrimary/panel", spec.textPrimary, spec.panelBackground, 7.0),
                pair("textPrimary/window", spec.textPrimary, spec.windowBackground, 7.0),
                pair("textPrimary/header", spec.textPrimary, spec.panelHeader, 4.5),
                pair("textPrimary/field", spec.textPrimary, spec.fieldBackground, 7.0),
                pair("textPrimary/inset", spec.textPrimary, spec.insetBackground, 7.0),
                pair("textSecondary/panel", spec.textSecondary, spec.panelBackground, 4.5),
                pair("textSecondary/header", spec.textSecondary, spec.panelHeader, 4.5),
                pair("accentText/accent", spec.accentText, spec.accent, 4.5),
                pair("accent/panel", spec.accent, spec.panelBackground, 3.0),
                pair("selectionBorder/selection", spec.selectionBorder, spec.selectionBackground, 3.0),
                pair("textPrimary/selection", spec.textPrimary, spec.selectionBackground, 4.5),
                pair("success/panel", spec.success, spec.panelBackground, 3.0),
                pair("warning/panel", spec.warning, spec.panelBackground, 3.0),
                pair("error/panel", spec.error, spec.panelBackground, 3.0),
                pair("info/panel", spec.info, spec.panelBackground, 3.0),
            )
        return ThemeContrastReport(spec, pairs)
    }

    public fun auditAllThemes(): List<ThemeContrastReport> = StudioThemes.all.map { auditTheme(it) }

    /**
     * Reading order (top-to-bottom rows, left-to-right inside a row),
     * explicit next-overrides, cycle (trap) detection, unreachable
     * nodes, duplicate ids, blank labels and small targets.
     */
    public fun auditFocus(nodes: List<FocusNode>): FocusAuditReport {
        val enabled = nodes.filter { it.enabled }
        val duplicateIds =
            nodes
                .groupBy { it.id }
                .filterValues { it.size > 1 }
                .keys
                .sorted()
        val readingOrder =
            enabled.sortedWith(
                compareBy<FocusNode> { (it.y / ROW_BAND_DP).toInt() }
                    .thenBy { it.x }
                    .thenBy { it.id },
            )
        val byId = enabled.associateBy { it.id }
        // Walk the focus chain from the first node following overrides.
        val order = mutableListOf<String>()
        val visited = HashSet<String>()
        var current: FocusNode? = readingOrder.firstOrNull()
        var guard = 0
        while (current != null && guard <= enabled.size + 1) {
            guard++
            if (!visited.add(current.id)) break
            order.add(current.id)
            val nextId =
                current.nextId
                    ?: readingOrder
                        .dropWhile { it.id != current.id }
                        .drop(1)
                        .firstOrNull { it.id !in visited }
                        ?.id
            current = nextId?.let { byId[it] }
        }
        // Traps: override cycles that never reach the end of the chain.
        val traps = mutableListOf<List<String>>()
        val overrideGraph =
            enabled
                .filter { it.nextId != null && it.nextId in byId }
                .associate { it.id to it.nextId!! }
        val seenCycles = HashSet<Set<String>>()
        for (start in overrideGraph.keys) {
            val path = mutableListOf<String>()
            var node: String? = start
            while (node != null && node in overrideGraph && node !in path) {
                path.add(node)
                node = overrideGraph[node]
            }
            if (node != null && node in path) {
                val cycle = path.dropWhile { it != node }
                if (seenCycles.add(cycle.toSet())) traps.add(cycle)
            }
        }
        val unreachable =
            enabled
                .map { it.id }
                .filter { it !in visited }
                .sorted()
        return FocusAuditReport(
            order = order,
            traps = traps,
            unreachable = unreachable,
            duplicateIds = duplicateIds,
            blankLabels = nodes.filter { it.label.isBlank() }.map { it.id }.sorted(),
            smallTargets = enabled.filter { it.isSmallTarget }.map { it.id }.sorted(),
            largeTargetFraction =
                if (enabled.isEmpty()) {
                    0.0
                } else {
                    enabled.count { it.isLargeTarget }.toDouble() / enabled.size
                },
        )
    }

    private const val ROW_BAND_DP: Float = 24f

    /** Placeholders `{name}` used by a template, in order of appearance. */
    public fun placeholders(template: String): List<String> = PLACEHOLDER_REGEX.findAll(template).map { it.groupValues[1] }.toList()

    private val PLACEHOLDER_REGEX: Regex = Regex("\\{([a-zA-Z][a-zA-Z0-9_]*)\\}")

    /**
     * Audits the shipped tables through the public [StudioStrings]
     * API: parity, placeholders, plurals, untranslated candidates and
     * ES expansion (layout stress indicator).
     */
    public fun auditI18n(): I18nAuditReport {
        val enKeys = StudioStrings.keysFor(StudioLocale.EN)
        val esKeys = StudioStrings.keysFor(StudioLocale.ES)
        val shared = enKeys intersect esKeys
        val placeholderIssues = mutableListOf<I18nIssue>()
        val untranslated = mutableListOf<String>()
        var expansionSum = 0.0
        var expansionCount = 0
        var longest: Pair<String, Double>? = null
        for (key in shared.sorted()) {
            val en = StudioStrings.text(StudioLocale.EN, key)
            val es = StudioStrings.text(StudioLocale.ES, key)
            val enPlaceholders = placeholders(en).sorted()
            val esPlaceholders = placeholders(es).sorted()
            if (enPlaceholders != esPlaceholders) {
                placeholderIssues.add(
                    I18nIssue(
                        key,
                        "i18n.placeholderMismatch",
                        "EN $enPlaceholders vs ES $esPlaceholders",
                    ),
                )
            }
            if (en == es && key !in untranslatedAllowlist && en.any { it.isLetter() }) {
                untranslated.add(key)
            }
            if (en.length >= 8) {
                val ratio = es.length.toDouble() / en.length
                expansionSum += ratio
                expansionCount++
                if (longest == null || ratio > longest.second) longest = key to ratio
            }
        }
        val pluralIssues = mutableListOf<I18nIssue>()
        val pluralBases =
            enKeys
                .filter { it.startsWith("plural.") && it.endsWith(".one") }
                .map { it.removeSuffix(".one") }
        for (base in pluralBases) {
            for (suffix in listOf("one", "other")) {
                val key = "$base.$suffix"
                if (key !in enKeys || key !in esKeys) {
                    pluralIssues.add(I18nIssue(key, "i18n.pluralMissing", "missing plural form"))
                }
            }
        }
        return I18nAuditReport(
            keyCount = enKeys.size,
            missingInEs = (enKeys - esKeys).sorted(),
            missingInEn = (esKeys - enKeys).sorted(),
            placeholderIssues = placeholderIssues,
            untranslatedCandidates = untranslated.sorted(),
            pluralIssues = pluralIssues,
            meanExpansionRatio =
                if (expansionCount == 0) 0.0 else expansionSum / expansionCount,
            longestExpansion = longest,
            a11yKeyCount = enKeys.count { it.startsWith("a11y.") },
        )
    }

    /**
     * Pseudo-localisation: accented vowels, bracketed, ~30% longer —
     * the classic layout stress test, placeholders preserved.
     */
    public fun pseudoLocalize(text: String): String {
        val accents =
            mapOf(
                'a' to 'à',
                'e' to 'è',
                'i' to 'ì',
                'o' to 'ò',
                'u' to 'ù',
                'A' to 'À',
                'E' to 'È',
                'I' to 'Ì',
                'O' to 'Ò',
                'U' to 'Ù',
                'n' to 'ñ',
                'c' to 'ç',
            )
        val out = StringBuilder()
        var index = 0
        while (index < text.length) {
            val char = text[index]
            if (char == '{') {
                val close = text.indexOf('}', index)
                if (close > index) {
                    out.append(text.substring(index, close + 1))
                    index = close + 1
                    continue
                }
            }
            out.append(accents[char] ?: char)
            index++
        }
        val padding = "·".repeat((text.length * 0.3).toInt().coerceAtLeast(1))
        return "⟦$out$padding⟧"
    }

    /** Length ratio pseudo/original; panels budget ~1.3 headroom. */
    public fun pseudoExpansionRatio(text: String): Double =
        if (text.isEmpty()) 1.0 else pseudoLocalize(text).length.toDouble() / text.length

    /**
     * Default focus nodes for Studio chrome (menu, toolbar, panels,
     * status bar) at the metrics the GUI actually uses, so the panel
     * audits something real even before a layout is measured.
     */
    public fun defaultChromeFocusNodes(locale: StudioLocale): List<FocusNode> {
        fun label(key: String): String = StudioStrings.text(locale, key)
        return listOf(
            FocusNode("menu.file", label("palette.category.file"), 0f, 0f, 64f, 28f),
            FocusNode("menu.edit", label("palette.category.edit"), 64f, 0f, 64f, 28f),
            FocusNode("menu.view", label("palette.category.view"), 128f, 0f, 64f, 28f),
            FocusNode("toolbar.play", label("action.play"), 0f, 28f, 72f, 36f),
            FocusNode("toolbar.stop", label("action.stop"), 72f, 28f, 72f, 36f),
            FocusNode("toolbar.undo", label("action.undo"), 144f, 28f, 72f, 36f),
            FocusNode("panel.hierarchy", label("panel.hierarchy"), 0f, 64f, 220f, 26f),
            FocusNode("panel.viewport", label("panel.viewport"), 220f, 64f, 640f, 26f),
            FocusNode("panel.inspector", label("panel.inspector"), 860f, 64f, 300f, 26f),
            FocusNode("panel.console", label("panel.console"), 220f, 640f, 640f, 26f),
            FocusNode("status.ready", label("status.ready"), 0f, 980f, 200f, 24f),
        )
    }

    public fun audit(
        activeThemeId: StudioThemeId = StudioThemeId.D2_MONO,
        focusNodes: List<FocusNode> = defaultChromeFocusNodes(StudioLocale.EN),
    ): StudioQualityReport =
        StudioQualityReport(
            themes = auditAllThemes(),
            focus = auditFocus(focusNodes),
            i18n = auditI18n(),
            activeThemeId = activeThemeId,
        )

    /** One panel's label coverage in one locale. */
    public data class PanelLabelAudit(
        public val panelId: String,
        public val titleEn: String,
        public val titleEs: String,
        public val hasTitle: Boolean,
        public val titlesDiffer: Boolean,
    )

    /**
     * Label coverage for docking panel ids: every panel needs a real
     * `panel.<id>` title in EN and ES (not the echoed key). Titles may
     * legitimately match for cognates, so that is reported, not failed.
     */
    public fun auditPanelLabels(panelIds: List<String>): List<PanelLabelAudit> =
        panelIds.map { panelId ->
            val key = "panel.$panelId"
            val en = StudioStrings.text(StudioLocale.EN, key)
            val es = StudioStrings.text(StudioLocale.ES, key)
            PanelLabelAudit(
                panelId = panelId,
                titleEn = en,
                titleEs = es,
                hasTitle = en != key && es != key && en.isNotBlank() && es.isNotBlank(),
                titlesDiffer = en != es,
            )
        }

    /** Keys whose ES text is much longer than EN (layout risk list). */
    public fun expansionOutliers(threshold: Double = 1.6): List<Pair<String, Double>> {
        val outliers = mutableListOf<Pair<String, Double>>()
        for (key in StudioStrings.keys().sorted()) {
            val en = StudioStrings.text(StudioLocale.EN, key)
            val es = StudioStrings.text(StudioLocale.ES, key)
            if (en.length < 8) continue
            val ratio = es.length.toDouble() / en.length
            if (ratio > threshold) outliers.add(key to ratio)
        }
        return outliers.sortedByDescending { it.second }
    }

    /** True when two ratios are close enough to call equal in reports. */
    public fun ratiosClose(
        first: Double,
        second: Double,
    ): Boolean = abs(first - second) < 0.01
}
