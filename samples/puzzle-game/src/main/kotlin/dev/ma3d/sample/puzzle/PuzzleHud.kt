package dev.ma3d.sample.puzzle

/*
 * HUD DSL and screens for the 2D flagship, in Kotlin for the shell and
 * mirrored by `puzzle/puzzle.rot` for the script path.
 *
 * The DSL is deliberately small — panels, bars, text, icons, rows and
 * columns with anchors — because HUD logic must be testable headlessly:
 * a screen is a pure function from state to [DrawCommand2d] list. Layout
 * is computed here (no engine UI toolkit), with a theme that supports
 * the high-contrast accessibility setting.
 *
 * Example:
 * ```
 * val commands = hud(theme) {
 *     panel(anchor = Anchor.TOP_LEFT, x = 16f, y = 16f, width = 300f, height = 84f) {
 *         text("LEVEL 3", size = 20f)
 *         bar(fraction = 0.6f, color = theme.accent)
 *     }
 * }
 * ```
 */

/** Screen anchor a panel is positioned from. */
public enum class Anchor {
    TOP_LEFT,
    TOP_CENTER,
    TOP_RIGHT,
    CENTER,
    BOTTOM_LEFT,
    BOTTOM_CENTER,
    BOTTOM_RIGHT,
}

/** HUD palette; high contrast swaps in maximum-legibility colors. */
public data class HudTheme(
    public val panel: String,
    public val panelEdge: String,
    public val text: String,
    public val muted: String,
    public val accent: String,
    public val good: String,
    public val danger: String,
    public val barBackground: String,
) {
    public companion object {
        public val DEFAULT: HudTheme =
            HudTheme(
                panel = "#cc1b1628",
                panelEdge = "#ffb347",
                text = "#f4ead8",
                muted = "#a99bc4",
                accent = "#ffd24d",
                good = "#5aff8a",
                danger = "#ff5a5a",
                barBackground = "#2a2340",
            )

        public val HIGH_CONTRAST: HudTheme =
            HudTheme(
                panel = "#f0000000",
                panelEdge = "#ffffff",
                text = "#ffffff",
                muted = "#e8e8e8",
                accent = "#ffff00",
                good = "#00ff66",
                danger = "#ff3333",
                barBackground = "#333333",
            )

        public fun forSettings(settings: PuzzleSettings): HudTheme = if (settings.highContrast) HIGH_CONTRAST else DEFAULT
    }
}

/** Builder scope for one panel's stacked content. */
public class HudPanelBuilder internal constructor(
    private val theme: HudTheme,
    private val originX: Float,
    private val originY: Float,
    private val width: Float,
    private val commands: MutableList<DrawCommand2d>,
    private val layer: Int,
) {
    private var cursorY: Float = originY + PADDING

    /** One line of text; advances the stack. */
    public fun text(
        value: String,
        size: Float = 18f,
        color: String = theme.text,
        centered: Boolean = false,
    ) {
        val x =
            if (centered) {
                originX + (width - estimateTextWidth(value, size)) / 2f
            } else {
                originX + PADDING
            }
        commands += DrawCommand2d.Text(x, cursorY + size, value, size, color, layer)
        cursorY += size + LINE_GAP
    }

    /** A fraction bar with optional label; advances the stack. */
    public fun bar(
        fraction: Float,
        color: String = theme.accent,
        height: Float = 12f,
        label: String? = null,
    ) {
        if (label != null) {
            text(label, size = 15f, color = theme.muted)
        }
        val barWidth = width - PADDING * 2f
        commands +=
            DrawCommand2d.Rect(
                originX + PADDING,
                cursorY,
                barWidth,
                height,
                theme.barBackground,
                layer,
            )
        commands +=
            DrawCommand2d.Rect(
                originX + PADDING,
                cursorY,
                barWidth * fraction.coerceIn(0f, 1f),
                height,
                color,
                layer,
            )
        cursorY += height + LINE_GAP
    }

    /** A row of icon + count pairs (stars, keys, deaths...). */
    public fun iconRow(items: List<Pair<String, String>>) {
        var x = originX + PADDING
        for ((icon, label) in items) {
            commands +=
                DrawCommand2d.Sprite(
                    name = icon,
                    x = x,
                    y = cursorY,
                    width = 22f,
                    height = 22f,
                    flipX = false,
                    tint = theme.accent,
                    layer = layer,
                )
            commands +=
                DrawCommand2d.Text(x + 27f, cursorY + 18f, label, 17f, theme.text, layer)
            x += 27f + estimateTextWidth(label, 17f) + 26f
        }
        cursorY += 22f + LINE_GAP
    }

    /** Vertical space without content. */
    public fun spacer(height: Float) {
        cursorY += height
    }

    /** Horizontal divider line. */
    public fun divider() {
        commands +=
            DrawCommand2d.Rect(
                originX + PADDING,
                cursorY,
                width - PADDING * 2f,
                2f,
                theme.muted,
                layer,
            )
        cursorY += 2f + LINE_GAP
    }

    private companion object {
        const val PADDING: Float = 14f
        const val LINE_GAP: Float = 8f
    }
}

/** Root HUD builder: anchored panels over a viewport. */
public class HudBuilder internal constructor(
    private val theme: HudTheme,
    private val viewportWidth: Float,
    private val viewportHeight: Float,
) {
    private val commands: MutableList<DrawCommand2d> = mutableListOf()

    public fun panel(
        anchor: Anchor = Anchor.TOP_LEFT,
        x: Float = 0f,
        y: Float = 0f,
        width: Float = 320f,
        height: Float = 120f,
        layer: Int = 20,
        content: HudPanelBuilder.() -> Unit,
    ) {
        val (originX, originY) = anchorOrigin(anchor, x, y, width, height)
        commands += DrawCommand2d.Rect(originX, originY, width, height, theme.panel, layer)
        commands += DrawCommand2d.Rect(originX, originY, width, 4f, theme.panelEdge, layer)
        HudPanelBuilder(theme, originX, originY, width, commands, layer + 1).content()
    }

    /** Full-screen dim behind menus. */
    public fun dim(color: String = "#aa000000") {
        commands += DrawCommand2d.Rect(0f, 0f, viewportWidth, viewportHeight, color, 18)
    }

    /** Free text at an absolute position (titles, prompts). */
    public fun textAt(
        x: Float,
        y: Float,
        value: String,
        size: Float = 24f,
        color: String = theme.text,
        layer: Int = 22,
    ) {
        commands += DrawCommand2d.Text(x, y, value, size, color, layer)
    }

    internal fun build(): List<DrawCommand2d> = commands.sortedBy { it.layer }

    private fun anchorOrigin(
        anchor: Anchor,
        x: Float,
        y: Float,
        width: Float,
        height: Float,
    ): Pair<Float, Float> =
        when (anchor) {
            Anchor.TOP_LEFT -> x to y
            Anchor.TOP_CENTER -> (viewportWidth - width) / 2f + x to y
            Anchor.TOP_RIGHT -> viewportWidth - width - x to y
            Anchor.CENTER ->
                (viewportWidth - width) / 2f + x to (viewportHeight - height) / 2f + y
            Anchor.BOTTOM_LEFT -> x to viewportHeight - height - y
            Anchor.BOTTOM_CENTER ->
                (viewportWidth - width) / 2f + x to viewportHeight - height - y
            Anchor.BOTTOM_RIGHT ->
                viewportWidth - width - x to viewportHeight - height - y
        }
}

/** Builds a HUD draw list with the DSL. */
public fun hud(
    theme: HudTheme = HudTheme.DEFAULT,
    viewportWidth: Float = 1280f,
    viewportHeight: Float = 720f,
    content: HudBuilder.() -> Unit,
): List<DrawCommand2d> = HudBuilder(theme, viewportWidth, viewportHeight).apply(content).build()

/** Rough monospace-ish text width estimate for centering (shell replaces). */
public fun estimateTextWidth(
    text: String,
    size: Float,
): Float = text.length * size * 0.58f

/** Formats ticks as m:ss.t for HUD timers and results. */
public fun formatTicks(ticks: Long): String {
    val totalSeconds = ticks / 60.0
    val minutes = (totalSeconds / 60).toInt()
    val seconds = totalSeconds - minutes * 60
    val secondsText = "%.1f".format(seconds).padStart(4, '0')
    return "$minutes:$secondsText"
}

/**
 * Screen builders: pure functions from game state to draw lists. The
 * shell shows one at a time; tests assert on the text they contain.
 */
public object PuzzleScreens {
    /** In-level HUD: level, stars, keys, timer, deaths, hint. */
    public fun levelHud(
        level: PuzzleLevel,
        campaignLevel: CampaignLevel,
        theme: HudTheme = HudTheme.DEFAULT,
    ): List<DrawCommand2d> =
        hud(theme) {
            panel(Anchor.TOP_LEFT, x = 16f, y = 16f, width = 340f, height = 118f) {
                text(
                    "WORLD ${campaignLevel.world} — ${campaignLevel.name}",
                    size = 19f,
                    color = theme.accent,
                )
                iconRow(
                    listOf(
                        "star" to "${level.starsCollected}/${level.starsTotal}",
                        "key" to "${level.keysHeld}",
                        "hero-idle-0" to "${level.deaths}",
                    ),
                )
                bar(
                    fraction =
                        if (level.starsTotal == 0) {
                            1f
                        } else {
                            level.starsCollected.toFloat() / level.starsTotal
                        },
                    color = theme.good,
                    label =
                        "TIME ${formatTicks(level.tick)}  PAR " +
                            formatTicks(campaignLevel.definition.parTicks.toLong()),
                )
            }
            panel(Anchor.BOTTOM_CENTER, y = 14f, width = 640f, height = 52f) {
                text(campaignLevel.hint, size = 17f, color = theme.muted, centered = true)
            }
            if (level.doorsOpen) {
                textAt(16f, 160f, "DOOR OPEN", size = 17f, color = theme.good)
            }
            if (level.bridgeActive) {
                textAt(16f, 184f, "BRIDGE ACTIVE", size = 17f, color = theme.good)
            }
        }

    /** Title screen with campaign summary. */
    public fun title(
        progress: PuzzleProgress,
        theme: HudTheme = HudTheme.DEFAULT,
    ): List<DrawCommand2d> =
        hud(theme) {
            dim("#66000000")
            panel(Anchor.CENTER, width = 640f, height = 420f) {
                spacer(18f)
                text("PUZZLE PLATFORMS", size = 46f, color = theme.accent, centered = true)
                text(
                    "The 2D flagship — twelve levels, three worlds",
                    size = 19f,
                    color = theme.muted,
                    centered = true,
                )
                spacer(16f)
                divider()
                iconRow(
                    listOf(
                        "star" to "${progress.totalStars()}/${PuzzleCampaign.totalStarsAvailable()}",
                        "goal" to "${progress.unlockedLevels}/${PuzzleCampaign.levelCount()} unlocked",
                    ),
                )
                spacer(10f)
                text("ENTER — play", size = 24f, centered = true)
                text("L — level select     S — settings", size = 19f, centered = true)
                text(
                    "Arrows move, SPACE jumps. Coyote time included.",
                    size = 16f,
                    color = theme.muted,
                    centered = true,
                )
            }
        }

    /** Level select grid with lock/star-gate state per level. */
    public fun levelSelect(
        progress: PuzzleProgress,
        selectedIndex: Int,
        theme: HudTheme = HudTheme.DEFAULT,
    ): List<DrawCommand2d> =
        hud(theme) {
            dim()
            panel(Anchor.CENTER, width = 860f, height = 560f) {
                text("LEVEL SELECT", size = 34f, color = theme.accent, centered = true)
                divider()
                for ((index, level) in PuzzleCampaign.LEVELS.withIndex()) {
                    val enterable = PuzzleCampaign.isEnterable(index, progress)
                    val marker = if (index == selectedIndex) ">" else " "
                    val stars = progress.starsFor(index)
                    val best = progress.bestTicksFor(index)
                    val state =
                        when {
                            !progress.isUnlocked(index) -> "LOCKED"
                            !enterable -> "NEEDS ${level.starGate} STARS"
                            best != null -> "BEST ${formatTicks(best.toLong())}"
                            else -> "NEW"
                        }
                    val color =
                        when {
                            index == selectedIndex -> theme.accent
                            enterable -> theme.text
                            else -> theme.muted
                        }
                    text(
                        "$marker ${index + 1}. ${level.name}  [$state]  stars $stars",
                        size = 19f,
                        color = color,
                    )
                }
                spacer(8f)
                text(
                    "ENTER — play selected     ESC — back",
                    size = 17f,
                    color = theme.muted,
                    centered = true,
                )
            }
        }

    /** Pause overlay. */
    public fun pause(
        level: PuzzleLevel,
        campaignLevel: CampaignLevel,
        theme: HudTheme = HudTheme.DEFAULT,
    ): List<DrawCommand2d> =
        hud(theme) {
            dim()
            panel(Anchor.CENTER, width = 520f, height = 340f) {
                text("PAUSED", size = 40f, centered = true)
                text(campaignLevel.name, size = 20f, color = theme.muted, centered = true)
                divider()
                text(
                    "Time ${formatTicks(level.tick)}   Deaths ${level.deaths}",
                    size = 19f,
                    centered = true,
                )
                text(
                    "Stars ${level.starsCollected}/${level.starsTotal}",
                    size = 19f,
                    centered = true,
                )
                spacer(12f)
                text("ESC — resume", size = 21f, color = theme.accent, centered = true)
                text("R — restart level     Q — quit to title", size = 18f, centered = true)
            }
        }

    /** Level-complete results with par comparison and unlock note. */
    public fun results(
        result: LevelResult,
        progress: PuzzleProgress,
        theme: HudTheme = HudTheme.DEFAULT,
    ): List<DrawCommand2d> =
        hud(theme) {
            dim()
            panel(Anchor.CENTER, width = 600f, height = 400f) {
                text(
                    if (result.completed) "LEVEL COMPLETE" else "LEVEL FAILED",
                    size = 38f,
                    color = if (result.completed) theme.good else theme.danger,
                    centered = true,
                )
                text(result.levelName, size = 21f, color = theme.muted, centered = true)
                divider()
                iconRow(
                    listOf(
                        "star" to "${result.starsCollected}/${result.starsTotal}",
                        "hero-idle-0" to "${result.deaths} deaths",
                    ),
                )
                text(
                    "Time ${formatTicks(result.ticks.toLong())}" +
                        if (result.beatPar) "  — under par!" else "",
                    size = 21f,
                    centered = true,
                )
                bar(
                    fraction =
                        if (result.starsTotal == 0) {
                            1f
                        } else {
                            result.starsCollected.toFloat() / result.starsTotal
                        },
                    color = theme.accent,
                    label = "TOTAL STARS ${progress.totalStars()}",
                )
                spacer(10f)
                text(
                    "ENTER — next level     ESC — level select",
                    size = 19f,
                    color = theme.accent,
                    centered = true,
                )
            }
        }

    /** Settings screen (values from [PuzzleSettings]). */
    public fun settings(
        settings: PuzzleSettings,
        theme: HudTheme = HudTheme.DEFAULT,
    ): List<DrawCommand2d> =
        hud(theme) {
            dim()
            panel(Anchor.CENTER, width = 620f, height = 480f) {
                text("SETTINGS", size = 34f, color = theme.accent, centered = true)
                divider()
                bar(settings.masterVolume, label = "MASTER VOLUME")
                bar(settings.musicVolume, label = "MUSIC VOLUME")
                text(
                    "High contrast: ${if (settings.highContrast) "ON" else "OFF"}",
                    size = 19f,
                )
                text(
                    "Reduced shake: ${if (settings.reducedShake) "ON" else "OFF"}",
                    size = 19f,
                )
                text(
                    "Show ghost: ${if (settings.showGhost) "ON" else "OFF"}",
                    size = 19f,
                )
                divider()
                for ((action, key) in settings.bindings.toSortedMap()) {
                    text("$action — $key", size = 18f, color = theme.muted)
                }
                spacer(8f)
                text(
                    "ESC — back (settings save automatically)",
                    size = 16f,
                    color = theme.muted,
                    centered = true,
                )
            }
        }
}
