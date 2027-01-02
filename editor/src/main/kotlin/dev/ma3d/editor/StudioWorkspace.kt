package dev.ma3d.editor

/*
 * Studio workspace model (wave 7): preferences, layout presets, themes
 * and shortcut auditing as pure data the GUI renders generically.
 *
 * Emanuel's identity decision D2 — minimalist white on black — is the
 * default theme here ([StudioThemeId.D2_MONO]); the classic amber dark
 * theme and a high-contrast variant remain selectable. Theme colours are
 * ARGB ints in this layer so contrast can be validated headlessly
 * (WCAG ratios via [ColorMath]) before Compose ever sees them; the GUI
 * maps them onto its palette type.
 *
 * Preferences are descriptor-driven: each setting declares its category,
 * kind and range once, and the preferences panel, the console `set`
 * command and persistence all read that single declaration. Encoding is
 * diffable `key=value` text with warnings instead of crashes, matching
 * the workspace file philosophy. Layout presets name panels by id so
 * this layer stays independent of the GUI's panel catalogue.
 */

/** Theme variants Studio ships; D2 is Emanuel's chosen identity. */
public enum class StudioThemeId(
    public val displayName: String,
) {
    D2_MONO("Ma3d D2 (white on black)"),
    CLASSIC_DARK("Classic Dark (amber)"),
    HIGH_CONTRAST("High Contrast"),
    ;

    public companion object {
        public fun fromName(name: String): StudioThemeId? = entries.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
    }
}

/**
 * Theme colours as ARGB ints. The GUI palette has more slots; the ones
 * that define identity and legibility live here and are contrast-checked.
 */
public data class StudioThemeSpec(
    public val id: StudioThemeId,
    public val windowBackground: Int,
    public val panelBackground: Int,
    public val panelHeader: Int,
    public val insetBackground: Int,
    public val fieldBackground: Int,
    public val textPrimary: Int,
    public val textSecondary: Int,
    public val textDisabled: Int,
    public val accent: Int,
    public val accentText: Int,
    public val selectionBackground: Int,
    public val selectionBorder: Int,
    public val success: Int,
    public val warning: Int,
    public val error: Int,
    public val info: Int,
) {
    /** True for the D2 identity: pure black ground, white accent. */
    public val isD2: Boolean get() = id == StudioThemeId.D2_MONO

    private fun rgba(argb: Int): Rgba =
        Rgba(
            ((argb shr 16) and 0xFF) / 255f,
            ((argb shr 8) and 0xFF) / 255f,
            (argb and 0xFF) / 255f,
        )

    /** WCAG contrast of primary text on panel background. */
    public fun primaryTextContrast(): Float = ColorMath.contrastRatio(rgba(textPrimary), rgba(panelBackground))

    /** WCAG contrast of secondary text on panel background. */
    public fun secondaryTextContrast(): Float = ColorMath.contrastRatio(rgba(textSecondary), rgba(panelBackground))

    /** WCAG contrast of accent text on the accent fill. */
    public fun accentContrast(): Float = ColorMath.contrastRatio(rgba(accentText), rgba(accent))

    /**
     * Legibility problems, empty when the theme is safe to ship:
     * primary text ≥ 7:1, secondary ≥ 4.5:1, accent pair ≥ 4.5:1.
     */
    public fun contrastProblems(): List<String> {
        val problems = mutableListOf<String>()
        if (primaryTextContrast() < 7f) {
            problems.add("primary text contrast ${primaryTextContrast()} < 7")
        }
        if (secondaryTextContrast() < 4.5f) {
            problems.add("secondary text contrast ${secondaryTextContrast()} < 4.5")
        }
        if (accentContrast() < 4.5f) {
            problems.add("accent contrast ${accentContrast()} < 4.5")
        }
        return problems
    }
}

/** The three shipped themes. D2: white type on pure black, grey chrome. */
public object StudioThemes {
    public val d2Mono: StudioThemeSpec =
        StudioThemeSpec(
            id = StudioThemeId.D2_MONO,
            windowBackground = 0xFF000000.toInt(),
            panelBackground = 0xFF0A0A0A.toInt(),
            panelHeader = 0xFF141414.toInt(),
            insetBackground = 0xFF050505.toInt(),
            fieldBackground = 0xFF000000.toInt(),
            textPrimary = 0xFFFFFFFF.toInt(),
            textSecondary = 0xFFB8B8B8.toInt(),
            textDisabled = 0xFF6E6E6E.toInt(),
            accent = 0xFFFFFFFF.toInt(),
            accentText = 0xFF000000.toInt(),
            selectionBackground = 0xFF262626.toInt(),
            selectionBorder = 0xFFFFFFFF.toInt(),
            success = 0xFF9BE29B.toInt(),
            warning = 0xFFFFD479.toInt(),
            error = 0xFFFF8A80.toInt(),
            info = 0xFFA8C8EC.toInt(),
        )

    public val classicDark: StudioThemeSpec =
        StudioThemeSpec(
            id = StudioThemeId.CLASSIC_DARK,
            windowBackground = 0xFF14171C.toInt(),
            panelBackground = 0xFF1C2027.toInt(),
            panelHeader = 0xFF232833.toInt(),
            insetBackground = 0xFF171B21.toInt(),
            fieldBackground = 0xFF101318.toInt(),
            textPrimary = 0xFFE6E9EF.toInt(),
            textSecondary = 0xFF9AA5B5.toInt(),
            textDisabled = 0xFF5C6675.toInt(),
            accent = 0xFFF0A840.toInt(),
            accentText = 0xFF1A1408.toInt(),
            selectionBackground = 0xFF3D3423.toInt(),
            selectionBorder = 0xFFF0A840.toInt(),
            success = 0xFF7BC47F.toInt(),
            warning = 0xFFE8C468.toInt(),
            error = 0xFFE06C5F.toInt(),
            info = 0xFF6FA8D8.toInt(),
        )

    public val highContrast: StudioThemeSpec =
        StudioThemeSpec(
            id = StudioThemeId.HIGH_CONTRAST,
            windowBackground = 0xFF000000.toInt(),
            panelBackground = 0xFF000000.toInt(),
            panelHeader = 0xFF1A1A1A.toInt(),
            insetBackground = 0xFF000000.toInt(),
            fieldBackground = 0xFF000000.toInt(),
            textPrimary = 0xFFFFFFFF.toInt(),
            textSecondary = 0xFFE8E8E8.toInt(),
            textDisabled = 0xFF9A9A9A.toInt(),
            accent = 0xFFFFFF00.toInt(),
            accentText = 0xFF000000.toInt(),
            selectionBackground = 0xFF333300.toInt(),
            selectionBorder = 0xFFFFFF00.toInt(),
            success = 0xFF00FF88.toInt(),
            warning = 0xFFFFCC00.toInt(),
            error = 0xFFFF6666.toInt(),
            info = 0xFF66CCFF.toInt(),
        )

    public val all: List<StudioThemeSpec> = listOf(d2Mono, classicDark, highContrast)

    public fun spec(id: StudioThemeId): StudioThemeSpec = all.first { it.id == id }

    /** Default theme: the D2 identity Emanuel chose. */
    public val default: StudioThemeSpec = d2Mono
}

/** Density of editor chrome rows. */
public enum class StudioDensity(
    public val rowHeightDp: Float,
    public val fontScale: Float,
) {
    COMPACT(20f, 0.92f),
    COMFORTABLE(24f, 1f),
    SPACIOUS(30f, 1.12f),
    ;

    public companion object {
        public fun fromName(name: String): StudioDensity? = entries.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
    }
}

/** Kind of one preference, for the generic preferences panel. */
public enum class PreferenceKind {
    BOOLEAN,
    FLOAT,
    INT,
    CHOICE,
    TEXT,
}

/** Descriptor for one Studio preference. */
public data class PreferenceDescriptor(
    public val key: String,
    public val labelKey: String,
    public val category: String,
    public val kind: PreferenceKind,
    public val defaultText: String,
    public val choices: List<String> = emptyList(),
    public val minValue: Double = 0.0,
    public val maxValue: Double = 0.0,
    public val helpKey: String = "",
) {
    init {
        require(key.isNotBlank()) { "preference key must not be blank" }
        if (kind == PreferenceKind.CHOICE) {
            require(choices.isNotEmpty() && defaultText in choices) {
                "choice preference '$key' needs its default among choices"
            }
        }
    }

    /** Validates raw text; returns the normalised value or throws. */
    public fun validate(raw: String): String {
        val trimmed = raw.trim()
        return when (kind) {
            PreferenceKind.BOOLEAN ->
                when (trimmed.lowercase()) {
                    "true", "1", "on", "yes" -> "true"
                    "false", "0", "off", "no" -> "false"
                    else -> throw IllegalArgumentException("$key expects true/false, got '$raw'")
                }
            PreferenceKind.FLOAT -> {
                val value =
                    trimmed.toDoubleOrNull()?.takeIf { it.isFinite() }
                        ?: throw IllegalArgumentException("$key expects a number, got '$raw'")
                if (maxValue > minValue) {
                    require(value in minValue..maxValue) {
                        "$key must be within $minValue..$maxValue, was $value"
                    }
                }
                value.toString()
            }
            PreferenceKind.INT -> {
                val value =
                    trimmed.toLongOrNull()
                        ?: throw IllegalArgumentException("$key expects an integer, got '$raw'")
                if (maxValue > minValue) {
                    require(value.toDouble() in minValue..maxValue) {
                        "$key must be within ${minValue.toLong()}..${maxValue.toLong()}, was $value"
                    }
                }
                value.toString()
            }
            PreferenceKind.CHOICE -> {
                val match =
                    choices.firstOrNull { it.equals(trimmed, ignoreCase = true) }
                        ?: throw IllegalArgumentException(
                            "$key must be one of ${choices.joinToString()}, got '$raw'",
                        )
                match
            }
            PreferenceKind.TEXT -> trimmed
        }
    }
}

/**
 * Studio-wide preferences (appearance, locale, profiler, assets,
 * inspector, play). Viewport-feel preferences stay in the GUI layer;
 * these are the ones panels and models share. Values are stored as
 * validated text keyed by descriptor, with typed accessors on top.
 */
public class StudioPreferences(
    initial: Map<String, String> = emptyMap(),
) {
    private val values = LinkedHashMap<String, String>()

    init {
        for (descriptor in DESCRIPTORS) {
            values[descriptor.key] = descriptor.defaultText
        }
        for ((key, raw) in initial) {
            val descriptor = descriptor(key) ?: continue
            runCatching { values[key] = descriptor.validate(raw) }
        }
    }

    public fun get(key: String): String =
        values[key] ?: descriptor(key)?.defaultText
            ?: throw IllegalArgumentException("unknown preference '$key'")

    /** Sets a preference through its descriptor; returns normalised text. */
    public fun set(
        key: String,
        raw: String,
    ): String {
        val descriptor =
            descriptor(key)
                ?: throw IllegalArgumentException("unknown preference '$key'")
        val normalised = descriptor.validate(raw)
        values[key] = normalised
        return normalised
    }

    public fun getBoolean(key: String): Boolean = get(key) == "true"

    public fun getFloat(key: String): Float = get(key).toFloat()

    public fun getInt(key: String): Int = get(key).toInt()

    public fun setBoolean(
        key: String,
        value: Boolean,
    ) {
        set(key, value.toString())
    }

    public fun setFloat(
        key: String,
        value: Float,
    ) {
        set(key, value.toString())
    }

    public fun setInt(
        key: String,
        value: Int,
    ) {
        set(key, value.toString())
    }

    /** True when [key] differs from its descriptor default. */
    public fun isModified(key: String): Boolean = descriptor(key)?.let { get(key) != it.defaultText } ?: false

    public fun modifiedKeys(): List<String> = DESCRIPTORS.map { it.key }.filter { isModified(it) }

    public fun reset(key: String) {
        descriptor(key)?.let { values[key] = it.defaultText }
    }

    public fun resetAll() {
        for (descriptor in DESCRIPTORS) values[descriptor.key] = descriptor.defaultText
    }

    public fun resetCategory(category: String) {
        for (descriptor in DESCRIPTORS.filter { it.category == category }) {
            values[descriptor.key] = descriptor.defaultText
        }
    }

    // ----- typed views used across Studio -----

    public var theme: StudioThemeId
        get() = StudioThemeId.fromName(get(KEY_THEME)) ?: StudioThemeId.D2_MONO
        set(value) {
            set(KEY_THEME, value.name)
        }

    public var locale: StudioLocale
        get() = StudioLocale.fromTag(get(KEY_LOCALE))
        set(value) {
            set(KEY_LOCALE, value.tag)
        }

    public var density: StudioDensity
        get() = StudioDensity.fromName(get(KEY_DENSITY)) ?: StudioDensity.COMFORTABLE
        set(value) {
            set(KEY_DENSITY, value.name)
        }

    public val uiScale: Float get() = getFloat(KEY_UI_SCALE)
    public val profilerBudgetMs: Double get() = getFloat(KEY_PROFILER_BUDGET).toDouble()
    public val profilerAutoRecord: Boolean get() = getBoolean(KEY_PROFILER_AUTO)
    public val assetThumbnailPx: Int get() = getInt(KEY_ASSET_THUMB)
    public val assetGridByDefault: Boolean get() = getBoolean(KEY_ASSET_GRID)
    public val inspectorShowAdvanced: Boolean get() = getBoolean(KEY_INSPECTOR_ADVANCED)
    public val autosaveSeconds: Int get() = getInt(KEY_AUTOSAVE)
    public val confirmDelete: Boolean get() = getBoolean(KEY_CONFIRM_DELETE)
    public val reducedMotion: Boolean get() = getBoolean(KEY_REDUCED_MOTION)
    public val largeTargets: Boolean get() = getBoolean(KEY_LARGE_TARGETS)
    public val layoutPresetId: String get() = get(KEY_LAYOUT)

    /** Accessibility settings view of the relevant preferences. */
    public fun accessibility(): AccessibilitySettings =
        AccessibilitySettings(
            reducedMotion = reducedMotion,
            largeTargets = largeTargets,
            textScale = uiScale.coerceIn(0.8f, 1.5f),
            highContrast = theme == StudioThemeId.HIGH_CONTRAST,
            locale = locale,
        )

    /** `key=value` lines for modified preferences only (stable diffs). */
    public fun encode(): String = modifiedKeys().joinToString("\n") { key -> "$key=${get(key)}" }

    /** Full encoding including defaults (export / debugging). */
    public fun encodeAll(): String =
        DESCRIPTORS.joinToString("\n") { descriptor ->
            "${descriptor.key}=${get(descriptor.key)}"
        }

    public fun copy(): StudioPreferences = StudioPreferences(values.toMap())

    /** Keys whose value differs from [other] (dirty check for Apply). */
    public fun diffKeys(other: StudioPreferences): List<String> = DESCRIPTORS.map { it.key }.filter { get(it) != other.get(it) }

    public companion object {
        public const val KEY_THEME: String = "studio.theme"
        public const val KEY_LOCALE: String = "studio.locale"
        public const val KEY_DENSITY: String = "studio.density"
        public const val KEY_UI_SCALE: String = "studio.uiScale"
        public const val KEY_PROFILER_BUDGET: String = "profiler.budgetMs"
        public const val KEY_PROFILER_AUTO: String = "profiler.autoRecord"
        public const val KEY_ASSET_THUMB: String = "assets.thumbnailPx"
        public const val KEY_ASSET_GRID: String = "assets.gridByDefault"
        public const val KEY_INSPECTOR_ADVANCED: String = "inspector.showAdvanced"
        public const val KEY_AUTOSAVE: String = "studio.autosaveSeconds"
        public const val KEY_CONFIRM_DELETE: String = "studio.confirmDelete"
        public const val KEY_REDUCED_MOTION: String = "a11y.reducedMotion"
        public const val KEY_LARGE_TARGETS: String = "a11y.largeTargets"
        public const val KEY_LAYOUT: String = "studio.layoutPreset"

        public val DESCRIPTORS: List<PreferenceDescriptor> =
            listOf(
                PreferenceDescriptor(
                    KEY_THEME,
                    "prefs.theme",
                    "Appearance",
                    PreferenceKind.CHOICE,
                    StudioThemeId.D2_MONO.name,
                    choices = StudioThemeId.entries.map { it.name },
                    helpKey = "prefs.theme.help",
                ),
                PreferenceDescriptor(
                    KEY_LOCALE,
                    "prefs.locale",
                    "Appearance",
                    PreferenceKind.CHOICE,
                    StudioLocale.EN.tag,
                    choices = StudioLocale.entries.map { it.tag },
                    helpKey = "prefs.locale.help",
                ),
                PreferenceDescriptor(
                    KEY_DENSITY,
                    "prefs.density",
                    "Appearance",
                    PreferenceKind.CHOICE,
                    StudioDensity.COMFORTABLE.name,
                    choices = StudioDensity.entries.map { it.name },
                ),
                PreferenceDescriptor(
                    KEY_UI_SCALE,
                    "prefs.uiScale",
                    "Appearance",
                    PreferenceKind.FLOAT,
                    "1.0",
                    minValue = 0.75,
                    maxValue = 1.5,
                ),
                PreferenceDescriptor(
                    KEY_LAYOUT,
                    "prefs.layout",
                    "Workspace",
                    PreferenceKind.TEXT,
                    LayoutPresets.DEFAULT_ID,
                ),
                PreferenceDescriptor(
                    KEY_AUTOSAVE,
                    "prefs.autosave",
                    "Workspace",
                    PreferenceKind.INT,
                    "120",
                    minValue = 0.0,
                    maxValue = 3600.0,
                    helpKey = "prefs.autosave.help",
                ),
                PreferenceDescriptor(
                    KEY_CONFIRM_DELETE,
                    "prefs.confirmDelete",
                    "Workspace",
                    PreferenceKind.BOOLEAN,
                    "true",
                ),
                PreferenceDescriptor(
                    KEY_PROFILER_BUDGET,
                    "prefs.profilerBudget",
                    "Profiler",
                    PreferenceKind.FLOAT,
                    "16.7",
                    minValue = 4.0,
                    maxValue = 100.0,
                ),
                PreferenceDescriptor(
                    KEY_PROFILER_AUTO,
                    "prefs.profilerAuto",
                    "Profiler",
                    PreferenceKind.BOOLEAN,
                    "true",
                    helpKey = "prefs.profilerAuto.help",
                ),
                PreferenceDescriptor(
                    KEY_ASSET_THUMB,
                    "prefs.assetThumb",
                    "Assets",
                    PreferenceKind.INT,
                    "96",
                    minValue = 32.0,
                    maxValue = 256.0,
                ),
                PreferenceDescriptor(
                    KEY_ASSET_GRID,
                    "prefs.assetGrid",
                    "Assets",
                    PreferenceKind.BOOLEAN,
                    "true",
                ),
                PreferenceDescriptor(
                    KEY_INSPECTOR_ADVANCED,
                    "prefs.inspectorAdvanced",
                    "Inspector",
                    PreferenceKind.BOOLEAN,
                    "false",
                ),
                PreferenceDescriptor(
                    KEY_REDUCED_MOTION,
                    "prefs.reducedMotion",
                    "Accessibility",
                    PreferenceKind.BOOLEAN,
                    "false",
                ),
                PreferenceDescriptor(
                    KEY_LARGE_TARGETS,
                    "prefs.largeTargets",
                    "Accessibility",
                    PreferenceKind.BOOLEAN,
                    "false",
                ),
            )

        public fun descriptor(key: String): PreferenceDescriptor? = DESCRIPTORS.firstOrNull { it.key == key }

        /** Categories in declaration order (preferences panel sections). */
        public fun categories(): List<String> = DESCRIPTORS.map { it.category }.distinct()

        public fun descriptorsIn(category: String): List<PreferenceDescriptor> = DESCRIPTORS.filter { it.category == category }

        /**
         * Parses [encode] output. Unknown keys and invalid values become
         * warnings, never a startup crash.
         */
        public fun decode(text: String): Pair<StudioPreferences, List<String>> {
            val preferences = StudioPreferences()
            val warnings = mutableListOf<String>()
            for ((index, rawLine) in text.lines().withIndex()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val eq = line.indexOf('=')
                if (eq <= 0) {
                    warnings.add("line ${index + 1}: expected key=value")
                    continue
                }
                val key = line.substring(0, eq).trim()
                val value = line.substring(eq + 1).trim()
                try {
                    preferences.set(key, value)
                } catch (e: IllegalArgumentException) {
                    warnings.add("line ${index + 1}: ${e.message}")
                }
            }
            return preferences to warnings
        }
    }
}

/**
 * One named workspace layout: which panels show, which bottom tab is
 * active, and the split ratios the GUI applies to its dock tree.
 * Panel ids match the GUI catalogue (`hierarchy`, `viewport`, …).
 */
public data class LayoutPreset(
    public val id: String,
    public val titleKey: String,
    public val visiblePanels: List<String>,
    public val activeBottomTab: String,
    public val leftRatio: Float = 0.17f,
    public val rightRatio: Float = 0.72f,
    public val bottomRatio: Float = 0.76f,
) {
    init {
        require(id.isNotBlank()) { "layout id must not be blank" }
        require("viewport" in visiblePanels) { "every layout keeps the viewport" }
        require(leftRatio in 0.05f..0.6f && rightRatio in 0.3f..0.95f) {
            "layout ratios out of range"
        }
        require(bottomRatio in 0.3f..0.95f) { "bottom ratio out of range" }
    }

    public fun shows(panelId: String): Boolean = panelId in visiblePanels
}

/** Built-in layout presets (View menu + preferences). */
public object LayoutPresets {
    public const val DEFAULT_ID: String = "default"

    public val default: LayoutPreset =
        LayoutPreset(
            id = DEFAULT_ID,
            titleKey = "layout.default",
            visiblePanels =
                listOf(
                    "hierarchy",
                    "viewport",
                    "inspector",
                    "console",
                    "timeline",
                    "material",
                    "visualScript",
                    "history",
                ),
            activeBottomTab = "console",
        )

    public val levelDesign: LayoutPreset =
        LayoutPreset(
            id = "level-design",
            titleKey = "layout.levelDesign",
            visiblePanels =
                listOf(
                    "hierarchy",
                    "viewport",
                    "inspector",
                    "deepInspector",
                    "diagnostics",
                    "assets",
                    "assetInsights",
                    "console",
                ),
            activeBottomTab = "assets",
            leftRatio = 0.2f,
            rightRatio = 0.68f,
            bottomRatio = 0.7f,
        )

    public val visualScript: LayoutPreset =
        LayoutPreset(
            id = "visual-script",
            titleKey = "layout.visualScript",
            visiblePanels =
                listOf(
                    "hierarchy",
                    "viewport",
                    "inspector",
                    "visualScript",
                    "visualSync",
                    "history",
                    "console",
                ),
            activeBottomTab = "visualScript",
            bottomRatio = 0.55f,
        )

    public val animation: LayoutPreset =
        LayoutPreset(
            id = "animation",
            titleKey = "layout.animation",
            visiblePanels =
                listOf(
                    "hierarchy",
                    "viewport",
                    "inspector",
                    "timeline",
                    "material",
                    "console",
                ),
            activeBottomTab = "timeline",
            bottomRatio = 0.62f,
        )

    public val profiling: LayoutPreset =
        LayoutPreset(
            id = "profiling",
            titleKey = "layout.profiling",
            visiblePanels =
                listOf(
                    "hierarchy",
                    "viewport",
                    "profiler",
                    "frame-profiler",
                    "profilerDeep",
                    "diagnostics",
                    "console",
                    "history",
                ),
            activeBottomTab = "frame-profiler",
            rightRatio = 0.62f,
            bottomRatio = 0.6f,
        )

    public val compact: LayoutPreset =
        LayoutPreset(
            id = "compact",
            titleKey = "layout.compact",
            visiblePanels = listOf("viewport", "inspector", "console"),
            activeBottomTab = "console",
            leftRatio = 0.05f,
            rightRatio = 0.75f,
            bottomRatio = 0.82f,
        )

    public val all: List<LayoutPreset> =
        listOf(
            default,
            levelDesign,
            visualScript,
            animation,
            profiling,
            compact,
        )

    public fun byId(id: String): LayoutPreset? = all.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }

    /** Preset for [id], falling back to [default] (saved prefs survive). */
    public fun resolve(id: String): LayoutPreset = byId(id) ?: default
}

/** One shortcut conflict found by [ShortcutAudit]. */
public data class ShortcutConflict(
    public val chordText: String,
    public val actionIds: List<String>,
    public val context: String,
)

/**
 * Audits a shortcut catalogue: same chord bound twice in one context,
 * and bindings whose label key has no string in either locale. The
 * preferences panel shows this so remapping never silently breaks.
 */
public object ShortcutAudit {
    public fun conflicts(catalog: ShortcutCatalog): List<ShortcutConflict> {
        val byChordAndContext =
            catalog.bindings().groupBy { binding ->
                binding.context to binding.chordText()
            }
        return byChordAndContext.entries
            .filter { (_, bindings) -> bindings.size > 1 }
            .map { (key, bindings) ->
                ShortcutConflict(
                    chordText = key.second,
                    actionIds = bindings.map { it.actionId }.sorted(),
                    context = key.first,
                )
            }.sortedBy { it.chordText }
    }

    /** Action ids whose label key is missing from the string table. */
    public fun missingLabels(catalog: ShortcutCatalog): List<String> =
        catalog
            .bindings()
            .filter { StudioStrings.text(StudioLocale.EN, it.labelKey) == it.labelKey }
            .map { it.actionId }
            .sorted()

    /** Bindings grouped by context, for the shortcuts preferences tab. */
    public fun byContext(catalog: ShortcutCatalog): List<Pair<String, List<ShortcutBinding>>> =
        catalog
            .bindings()
            .groupBy { it.context }
            .entries
            .sortedBy { it.key }
            .map { it.key to it.value.sortedBy { binding -> binding.actionId } }
}
