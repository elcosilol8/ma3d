package dev.ma3d.editor

import kotlin.math.exp
import kotlin.math.ln

/*
 * Command-palette depth (wave 8).
 *
 * Wave 7 shipped the palette model (fuzzy score, navigator, recents).
 * This layer adds what a palette needs to stay trustworthy at Studio
 * scale:
 *
 * - Availability with reasons: a command that cannot run now (nothing
 *   selected, already playing, no profiler frames, clean scene) says
 *   *why*, localised, instead of silently doing nothing or vanishing.
 *   The context is measured from the live session each time the
 *   palette opens — [PaletteContext.fromSession] — never assumed.
 * - Bilingual keywords: every built-in command carries English and
 *   Spanish search terms, so "guardar", "deshacer" and "reproducir"
 *   find Save/Undo/Play in either locale.
 * - Frecency: usage counts decay with age (injected clock, so tests
 *   are exact), pinned commands float first, and the whole usage
 *   state persists in a compact workspace string.
 * - Category browsing and a shortcut-conflict audit hook, so the
 *   palette doubles as the discoverable command catalogue.
 *
 * No AI: ranking is score + frecency + pin, all inspectable.
 */

/** Measured session facts that gate command availability. */
public data class PaletteContext(
    public val hasSelection: Boolean = false,
    public val selectionCount: Int = 0,
    public val isPlaying: Boolean = false,
    public val isSceneDirty: Boolean = false,
    public val canUndo: Boolean = false,
    public val canRedo: Boolean = false,
    public val profilerFrameCount: Int = 0,
    public val assetCount: Int = 0,
    public val brokenAssetCount: Int = 0,
    public val dirtyScriptCount: Int = 0,
    public val visualIssueCount: Int = 0,
) {
    public companion object {
        /** Measures the context from live models; all inputs optional. */
        public fun fromSession(
            session: EditorSession? = null,
            profiler: LiveProfiler? = null,
            assets: AssetStudioSession? = null,
            visualGraph: VisualGraph? = null,
        ): PaletteContext =
            PaletteContext(
                hasSelection = session?.selection?.isNotEmpty() ?: false,
                selectionCount = session?.selection?.size ?: 0,
                isPlaying = session?.playState == PlayState.Playing,
                isSceneDirty = session?.isSceneDirty() ?: false,
                canUndo = session?.canUndo ?: false,
                canRedo = session?.canRedo ?: false,
                profilerFrameCount = profiler?.size ?: 0,
                assetCount = assets?.allAssets()?.size ?: 0,
                brokenAssetCount = assets?.brokenAssets()?.size ?: 0,
                dirtyScriptCount =
                    session?.scriptPaths()?.count { session.script(it)?.isDirty == true } ?: 0,
                visualIssueCount = visualGraph?.validate()?.size ?: 0,
            )
    }
}

/** Why a command cannot run right now; [messageKey] localises it. */
public enum class CommandBlocker(
    public val messageKey: String,
) {
    NONE("palette.ready"),
    NO_SELECTION("palette.blocked.noSelection"),
    ALREADY_PLAYING("palette.blocked.alreadyPlaying"),
    NOT_PLAYING("palette.blocked.notPlaying"),
    SCENE_CLEAN("palette.blocked.sceneClean"),
    NOTHING_TO_UNDO("palette.blocked.nothingToUndo"),
    NOTHING_TO_REDO("palette.blocked.nothingToRedo"),
    NO_PROFILER_FRAMES("palette.blocked.noProfilerFrames"),
    NO_ASSETS("palette.blocked.noAssets"),
    NO_BROKEN_ASSETS("palette.blocked.noBrokenAssets"),
    NO_DIRTY_SCRIPTS("palette.blocked.noDirtyScripts"),
}

/**
 * One catalogue command: identity, localised title key, category,
 * bilingual keywords and the availability rule as data ([requires]),
 * so the GUI, console completion and tests share one definition.
 */
public data class CatalogCommand(
    public val id: String,
    public val titleKey: String,
    public val categoryKey: String,
    public val keywordsEn: List<String> = emptyList(),
    public val keywordsEs: List<String> = emptyList(),
    public val requires: CommandBlocker = CommandBlocker.NONE,
    public val shortcutText: String = "",
) {
    init {
        require(id.isNotBlank()) { "command id must not be blank" }
    }

    public fun title(locale: StudioLocale): String = StudioStrings.text(locale, titleKey)

    public fun category(locale: StudioLocale): String = StudioStrings.text(locale, categoryKey)

    /** All keywords in both languages (search works in either locale). */
    public val allKeywords: List<String> get() = keywordsEn + keywordsEs

    /** Blocker for [context], or [CommandBlocker.NONE] when runnable. */
    public fun blocker(context: PaletteContext): CommandBlocker =
        when (requires) {
            CommandBlocker.NONE -> CommandBlocker.NONE
            CommandBlocker.NO_SELECTION ->
                if (context.hasSelection) CommandBlocker.NONE else CommandBlocker.NO_SELECTION
            CommandBlocker.ALREADY_PLAYING ->
                if (context.isPlaying) CommandBlocker.ALREADY_PLAYING else CommandBlocker.NONE
            CommandBlocker.NOT_PLAYING ->
                if (context.isPlaying) CommandBlocker.NONE else CommandBlocker.NOT_PLAYING
            CommandBlocker.SCENE_CLEAN ->
                if (context.isSceneDirty) CommandBlocker.NONE else CommandBlocker.SCENE_CLEAN
            CommandBlocker.NOTHING_TO_UNDO ->
                if (context.canUndo) CommandBlocker.NONE else CommandBlocker.NOTHING_TO_UNDO
            CommandBlocker.NOTHING_TO_REDO ->
                if (context.canRedo) CommandBlocker.NONE else CommandBlocker.NOTHING_TO_REDO
            CommandBlocker.NO_PROFILER_FRAMES ->
                if (context.profilerFrameCount > 0) {
                    CommandBlocker.NONE
                } else {
                    CommandBlocker.NO_PROFILER_FRAMES
                }
            CommandBlocker.NO_ASSETS ->
                if (context.assetCount > 0) CommandBlocker.NONE else CommandBlocker.NO_ASSETS
            CommandBlocker.NO_BROKEN_ASSETS ->
                if (context.brokenAssetCount > 0) {
                    CommandBlocker.NONE
                } else {
                    CommandBlocker.NO_BROKEN_ASSETS
                }
            CommandBlocker.NO_DIRTY_SCRIPTS ->
                if (context.dirtyScriptCount > 0) {
                    CommandBlocker.NONE
                } else {
                    CommandBlocker.NO_DIRTY_SCRIPTS
                }
        }

    public fun isAvailable(context: PaletteContext): Boolean = blocker(context) == CommandBlocker.NONE

    /** Adapts to the wave-7 palette row, availability included. */
    public fun toStudioCommand(
        locale: StudioLocale,
        context: PaletteContext,
    ): StudioCommand =
        StudioCommand(
            id = id,
            title = title(locale),
            category = category(locale),
            shortcutText = shortcutText,
            keywords = allKeywords,
            enabled = isAvailable(context),
        )
}

/** Usage record for frecency: count plus last-used timestamp (ms). */
public data class CommandUsage(
    public val commandId: String,
    public val count: Int,
    public val lastUsedMs: Long,
)

/**
 * Frecency + pins over command ids, with an injected clock so decay is
 * deterministic in tests. Score = ln(1 + count) * exp(-age / halfLife):
 * frequent *and* recent wins; a command used 50 times last year does
 * not bury one used twice today.
 */
public class CommandUsageTracker(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    public val halfLifeMs: Long = 7L * 24 * 3600 * 1000,
) {
    private val usage = LinkedHashMap<String, CommandUsage>()
    private val pins = LinkedHashSet<String>()

    init {
        require(halfLifeMs > 0) { "half life must be positive" }
    }

    public fun record(commandId: String) {
        val now = clockMs()
        val previous = usage[commandId]
        usage[commandId] = CommandUsage(commandId, (previous?.count ?: 0) + 1, now)
    }

    public fun usageOf(commandId: String): CommandUsage? = usage[commandId]

    public fun frecency(commandId: String): Double {
        val record = usage[commandId] ?: return 0.0
        val ageMs = maxOf(0L, clockMs() - record.lastUsedMs)
        return ln(1.0 + record.count) * exp(-ageMs.toDouble() / halfLifeMs)
    }

    public fun togglePin(commandId: String): Boolean =
        if (commandId in pins) {
            pins.remove(commandId)
            false
        } else {
            pins.add(commandId)
            true
        }

    public fun isPinned(commandId: String): Boolean = commandId in pins

    public fun pinnedIds(): List<String> = pins.toList()

    /** Most frecent ids first; pinned ids always lead, in pin order. */
    public fun rankedIds(limit: Int = 12): List<String> {
        val byFrecency =
            usage.keys
                .filter { it !in pins }
                .sortedWith(compareByDescending<String> { frecency(it) }.thenBy { it })
        return (pins.toList() + byFrecency).take(limit)
    }

    public fun clear() {
        usage.clear()
        pins.clear()
    }

    /** `pin:a,b;use:id=count@ms,…` workspace persistence form. */
    public fun encode(): String {
        val pinPart = "pin=" + pins.joinToString(",")
        val usePart =
            "use=" +
                usage.values.joinToString(",") { "${it.commandId}=${it.count}@${it.lastUsedMs}" }
        return "$pinPart;$usePart"
    }

    public fun decode(text: String) {
        clear()
        for (part in text.split(';')) {
            val fields = part.split('=', limit = 2)
            if (fields.size != 2) continue
            when (fields[0].trim()) {
                "pin" ->
                    fields[1]
                        .split(',')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .forEach { pins.add(it) }
                "use" ->
                    for (entry in fields[1].split(',')) {
                        val halves = entry.split('=', limit = 2)
                        if (halves.size != 2) continue
                        val numbers = halves[1].split('@')
                        val count = numbers.getOrNull(0)?.toIntOrNull() ?: continue
                        val lastUsed = numbers.getOrNull(1)?.toLongOrNull() ?: continue
                        usage[halves[0].trim()] = CommandUsage(halves[0].trim(), count, lastUsed)
                    }
            }
        }
    }
}

/** One ranked palette row: command, availability and total score. */
public data class RankedCommand(
    public val command: CatalogCommand,
    public val blocker: CommandBlocker,
    public val score: Double,
    public val pinned: Boolean,
) {
    public val isAvailable: Boolean get() = blocker == CommandBlocker.NONE

    public fun blockerMessage(locale: StudioLocale): String = StudioStrings.text(locale, blocker.messageKey)
}

/**
 * The built-in catalogue plus search/ranking over it. The GUI merges
 * these with its action/layout/theme/panel commands; ids here use the
 * `studio:` prefix so dispatch never collides with `action:` ids.
 */
public class CommandCatalog(
    commands: List<CatalogCommand> = builtInCommands(),
    public val usage: CommandUsageTracker = CommandUsageTracker(),
) {
    private val byId: Map<String, CatalogCommand> = commands.associateBy { it.id }

    public fun commands(): List<CatalogCommand> = byId.values.toList()

    public fun command(id: String): CatalogCommand? = byId[id]

    public fun categories(locale: StudioLocale): List<String> =
        byId.values
            .map { it.category(locale) }
            .distinct()
            .sorted()

    public fun inCategory(
        locale: StudioLocale,
        category: String,
    ): List<CatalogCommand> =
        byId.values
            .filter { it.category(locale) == category }
            .sortedBy { it.title(locale).lowercase() }

    /**
     * Ranked search: text score (title/keyword, accent-folded) plus
     * frecency, pinned first on empty query, unavailable commands
     * demoted but still shown with their blocker reason.
     */
    public fun search(
        query: String,
        locale: StudioLocale,
        context: PaletteContext,
        limit: Int = 20,
        includeUnavailable: Boolean = true,
    ): List<RankedCommand> {
        val needle = StudioSearchIndex.fold(query.trim())
        val ranked =
            byId.values.mapNotNull { command ->
                val textScore = textScore(command, locale, needle) ?: return@mapNotNull null
                val blocker = command.blocker(context)
                if (!includeUnavailable && blocker != CommandBlocker.NONE) {
                    return@mapNotNull null
                }
                val availabilityPenalty = if (blocker == CommandBlocker.NONE) 0.0 else -500.0
                val pinBoost = if (usage.isPinned(command.id)) 100.0 else 0.0
                RankedCommand(
                    command = command,
                    blocker = blocker,
                    score = textScore + usage.frecency(command.id) * 40.0 + pinBoost + availabilityPenalty,
                    pinned = usage.isPinned(command.id),
                )
            }
        return ranked
            .sortedWith(
                compareByDescending<RankedCommand> { it.score }
                    .thenBy { it.command.title(locale).lowercase() }
                    .thenBy { it.command.id },
            ).take(limit)
    }

    private fun textScore(
        command: CatalogCommand,
        locale: StudioLocale,
        needle: String,
    ): Double? {
        if (needle.isEmpty()) return 0.0
        val title = StudioSearchIndex.fold(command.title(locale))
        val otherTitle =
            StudioSearchIndex.fold(
                command.title(if (locale == StudioLocale.ES) StudioLocale.EN else StudioLocale.ES),
            )
        val keywords = command.allKeywords.map { StudioSearchIndex.fold(it) }
        val tokens = needle.split(Regex("\\s+")).filter { it.isNotEmpty() }
        var weakest = Double.MAX_VALUE
        for (token in tokens) {
            val score =
                when {
                    title == token || otherTitle == token -> 1000.0
                    title.startsWith(token) || otherTitle.startsWith(token) -> 800.0
                    title.split(' ').any { it.startsWith(token) } -> 650.0
                    token in title || token in otherTitle -> 500.0
                    keywords.any { it == token || it.startsWith(token) } -> 420.0
                    keywords.any { token in it } -> 240.0
                    StudioSearchIndex.isSubsequence(token, title) -> 150.0
                    else -> return null
                }
            weakest = minOf(weakest, score)
        }
        return weakest
    }

    public companion object {
        /**
         * Built-in Studio commands with bilingual keywords. Titles and
         * categories resolve through [StudioStrings]; ids are stable
         * dispatch keys for the GUI (`studio:diagnostics`, …).
         */
        @Suppress("LongMethod") // catalogue table: one entry per command
        public fun builtInCommands(): List<CatalogCommand> =
            listOf(
                CatalogCommand(
                    "studio:saveScene",
                    "action.save",
                    "palette.category.file",
                    listOf("save", "scene", "write"),
                    listOf("guardar", "escena"),
                    CommandBlocker.SCENE_CLEAN,
                    "Ctrl+S",
                ),
                CatalogCommand(
                    "studio:undo",
                    "action.undo",
                    "palette.category.edit",
                    listOf("undo", "revert"),
                    listOf("deshacer", "revertir"),
                    CommandBlocker.NOTHING_TO_UNDO,
                    "Ctrl+Z",
                ),
                CatalogCommand(
                    "studio:redo",
                    "action.redo",
                    "palette.category.edit",
                    listOf("redo"),
                    listOf("rehacer"),
                    CommandBlocker.NOTHING_TO_REDO,
                    "Ctrl+Shift+Z",
                ),
                CatalogCommand(
                    "studio:deleteSelection",
                    "action.deleteSelection",
                    "palette.category.edit",
                    listOf("delete", "remove"),
                    listOf("borrar", "eliminar", "quitar"),
                    CommandBlocker.NO_SELECTION,
                    "Delete",
                ),
                CatalogCommand(
                    "studio:duplicateSelection",
                    "action.duplicate",
                    "palette.category.edit",
                    listOf("duplicate", "clone", "copy"),
                    listOf("duplicar", "clonar", "copiar"),
                    CommandBlocker.NO_SELECTION,
                    "Ctrl+D",
                ),
                CatalogCommand(
                    "studio:frameSelection",
                    "action.frameSelection",
                    "palette.category.view",
                    listOf("frame", "focus", "zoom"),
                    listOf("encuadrar", "enfocar"),
                    CommandBlocker.NO_SELECTION,
                    "F",
                ),
                CatalogCommand(
                    "studio:frameAll",
                    "action.frameAll",
                    "palette.category.view",
                    listOf("frame", "all", "fit"),
                    listOf("encuadrar", "todo"),
                ),
                CatalogCommand(
                    "studio:play",
                    "action.play",
                    "palette.category.play",
                    listOf("play", "run", "start"),
                    listOf("reproducir", "jugar", "iniciar"),
                    CommandBlocker.ALREADY_PLAYING,
                    "F5",
                ),
                CatalogCommand(
                    "studio:stop",
                    "action.stop",
                    "palette.category.play",
                    listOf("stop", "halt"),
                    listOf("detener", "parar"),
                    CommandBlocker.NOT_PLAYING,
                ),
                CatalogCommand(
                    "studio:stepFrame",
                    "action.stepFrame",
                    "palette.category.play",
                    listOf("step", "frame", "advance"),
                    listOf("avanzar", "paso"),
                    CommandBlocker.NOT_PLAYING,
                    "F10",
                ),
                CatalogCommand(
                    "studio:diagnostics",
                    "panel.diagnostics",
                    "palette.category.view",
                    listOf("diagnostics", "health", "issues"),
                    listOf("diagnostico", "salud", "problemas"),
                ),
                CatalogCommand(
                    "studio:globalSearch",
                    "panel.search",
                    "palette.category.view",
                    listOf("search", "find", "global"),
                    listOf("buscar", "busqueda", "encontrar"),
                    CommandBlocker.NONE,
                    "Ctrl+Shift+F",
                ),
                CatalogCommand(
                    "studio:profilerDeep",
                    "panel.profilerDeep",
                    "palette.category.view",
                    listOf("profiler", "frames", "performance"),
                    listOf("perfilador", "rendimiento"),
                ),
                CatalogCommand(
                    "studio:exportProfiler",
                    "action.exportProfiler",
                    "palette.category.profiler",
                    listOf("export", "json", "profiler"),
                    listOf("exportar", "perfilador"),
                    CommandBlocker.NO_PROFILER_FRAMES,
                ),
                CatalogCommand(
                    "studio:saveBaseline",
                    "action.saveBaseline",
                    "palette.category.profiler",
                    listOf("baseline", "compare"),
                    listOf("linea", "base", "comparar"),
                    CommandBlocker.NO_PROFILER_FRAMES,
                ),
                CatalogCommand(
                    "studio:clearProfiler",
                    "action.clearProfiler",
                    "palette.category.profiler",
                    listOf("clear", "profiler"),
                    listOf("limpiar", "perfilador"),
                    CommandBlocker.NO_PROFILER_FRAMES,
                ),
                CatalogCommand(
                    "studio:assetInsights",
                    "panel.assetInsights",
                    "palette.category.assets",
                    listOf("assets", "insights", "duplicates"),
                    listOf("recursos", "duplicados"),
                    CommandBlocker.NO_ASSETS,
                ),
                CatalogCommand(
                    "studio:showBrokenAssets",
                    "assets.broken",
                    "palette.category.assets",
                    listOf("broken", "references"),
                    listOf("rotas", "referencias"),
                    CommandBlocker.NO_BROKEN_ASSETS,
                ),
                CatalogCommand(
                    "studio:reimportDirty",
                    "assets.reimport",
                    "palette.category.assets",
                    listOf("reimport", "cook", "dirty"),
                    listOf("reimportar", "cocinar"),
                    CommandBlocker.NO_ASSETS,
                ),
                CatalogCommand(
                    "studio:visualSync",
                    "panel.visualSync",
                    "palette.category.visual",
                    listOf("visual", "rotlang", "sync", "roundtrip"),
                    listOf("visual", "rotlang", "sincronizar"),
                ),
                CatalogCommand(
                    "studio:verifyRoundTrip",
                    "visualSync.verify",
                    "palette.category.visual",
                    listOf("verify", "roundtrip", "generate"),
                    listOf("verificar", "generar"),
                ),
                CatalogCommand(
                    "studio:saveScripts",
                    "palette.saveScripts",
                    "palette.category.file",
                    listOf("save", "scripts", "rotlang"),
                    listOf("guardar", "scripts"),
                    CommandBlocker.NO_DIRTY_SCRIPTS,
                ),
                CatalogCommand(
                    "studio:preferences",
                    "action.preferences",
                    "palette.category.view",
                    listOf("preferences", "settings", "theme"),
                    listOf("preferencias", "ajustes", "tema"),
                ),
                CatalogCommand(
                    "studio:resetLayout",
                    "action.resetLayout",
                    "palette.category.view",
                    listOf("layout", "reset", "panels"),
                    listOf("layout", "restablecer", "paneles"),
                ),
                CatalogCommand(
                    "studio:addComponent",
                    "action.addComponent",
                    "palette.category.edit",
                    listOf("component", "add", "attach"),
                    listOf("componente", "agregar"),
                    CommandBlocker.NO_SELECTION,
                ),
                CatalogCommand(
                    "studio:commandPalette",
                    "action.openCommandPalette",
                    "palette.category.view",
                    listOf("command", "palette"),
                    listOf("comandos", "paleta"),
                    CommandBlocker.NONE,
                    "Ctrl+Alt+P",
                ),
            )
    }
}
