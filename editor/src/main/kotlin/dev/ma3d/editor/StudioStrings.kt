package dev.ma3d.editor

/*
 * Studio localisation, keyboard-shortcut catalog and accessibility labels.
 *
 * Emanuel's decision: localisation and accessibility are first-class, docs
 * in English with Spanish as a first-class language. So every panel title,
 * action and status message the new Studio surfaces show goes through
 * [StudioStrings] with English and Spanish tables of identical key sets
 * (the tests pin parity), and every interactive element can ask
 * [AccessibilityLabels] for a screen-reader description in the same locale.
 *
 * Shortcuts live in one catalog so the shortcuts overlay, the menus and
 * conflict detection can never disagree; user remaps are data, validated
 * against the catalog before they apply.
 */

/** Locales Studio ships; [EN] is the fallback for any missing key. */
public enum class StudioLocale(
    public val tag: String,
    public val displayName: String,
) {
    EN("en", "English"),
    ES("es", "Español"),
    ;

    public companion object {
        /** Best match for a BCP-47-ish tag ("es-AR" → [ES], unknown → [EN]). */
        public fun fromTag(tag: String): StudioLocale {
            val language =
                tag
                    .trim()
                    .lowercase()
                    .substringBefore('-')
                    .substringBefore('_')
            return entries.firstOrNull { it.tag == language } ?: EN
        }
    }
}

/** String table with `{name}` placeholders and plural selection. */
public object StudioStrings {
    private val en: Map<String, String> =
        mapOf(
            "panel.hierarchy" to "Hierarchy",
            "panel.viewport" to "Viewport",
            "panel.inspector" to "Inspector",
            "panel.console" to "Console",
            "panel.timeline" to "Timeline",
            "panel.material" to "Material Graph",
            "panel.project" to "Project",
            "panel.profiler" to "Profiler",
            "panel.assets" to "Assets",
            "panel.frameProfiler" to "Frame Profiler",
            "panel.visualScript" to "Visual Script",
            "panel.history" to "History",
            "panel.deepInspector" to "Inspector+",
            "action.play" to "Play",
            "action.pause" to "Pause",
            "action.stop" to "Stop",
            "action.stepFrame" to "Step Frame",
            "action.undo" to "Undo",
            "action.redo" to "Redo",
            "action.save" to "Save",
            "action.addNode" to "Add Node",
            "action.deleteSelection" to "Delete Selection",
            "action.duplicate" to "Duplicate",
            "action.copy" to "Copy",
            "action.paste" to "Paste",
            "action.frameAll" to "Frame All",
            "action.frameSelection" to "Frame Selection",
            "action.autoLayout" to "Auto-Layout",
            "action.searchNodes" to "Search nodes…",
            "action.searchAssets" to "Search assets…",
            "action.searchConsole" to "Filter console…",
            "visual.nodes" to "{count} nodes",
            "visual.links" to "{count} links",
            "visual.issues" to "{count} issues",
            "visual.noIssues" to "No issues — Rotlang is up to date",
            "visual.preview" to "Generated Rotlang",
            "visual.minimap" to "Minimap",
            "visual.zoom" to "Zoom {percent}%",
            "visual.connected" to "Connected {from} → {to}",
            "visual.deleted" to "Deleted {count} node(s)",
            "visual.added" to "Added {title}",
            "profiler.frameTime" to "Frame {ms} ms",
            "profiler.drawCalls" to "{count} draw calls",
            "profiler.memory" to "{mb} MB",
            "profiler.hitch" to "Hitch: {ms} ms at frame {frame}",
            "profiler.budget" to "Budget {ms} ms",
            "history.current" to "Current state",
            "history.jump" to "Jump to “{label}”",
            "inspector.mixed" to "Mixed values",
            "inspector.curve" to "Curve",
            "inspector.gradient" to "Gradient",
            "inspector.color" to "Colour",
            "assets.importSettings" to "Import Settings",
            "assets.reimport" to "Reimport",
            "assets.thumbnail" to "Thumbnail",
            "play.hotReloaded" to "Hot-reloaded {count} change(s)",
            "play.paused" to "Paused at frame {frame}",
            "play.stepped" to "Stepped to frame {frame}",
            "status.ready" to "Ready",
            "a11y.node" to "{title} node, {inputs} inputs, {outputs} outputs",
            "a11y.port" to "{name} port, {type}, {direction}",
            "a11y.wire" to "Wire from {from} to {to}",
            "a11y.panel" to "{title} panel",
            "a11y.slider" to "{label}: {percent}%",
            "a11y.curveKey" to "Curve key at {x}, {y}",
            "a11y.gradientStop" to "Gradient stop at {percent}%",
            "a11y.historyEntry" to "{label}, {position} of {total}",
            "plural.node.one" to "{count} node",
            "plural.node.other" to "{count} nodes",
            "plural.issue.one" to "{count} issue",
            "plural.issue.other" to "{count} issues",
            "plural.change.one" to "{count} change",
            "plural.change.other" to "{count} changes",
            "panel.preferences" to "Preferences",
            "panel.commandPalette" to "Command Palette",
            "action.openCommandPalette" to "Open Command Palette",
            "action.preferences" to "Preferences",
            "action.resetLayout" to "Reset Layout",
            "action.applyLayout" to "Apply Layout",
            "action.addComponent" to "Add Component",
            "action.removeComponent" to "Remove Component",
            "action.resetField" to "Reset to Default",
            "action.recordProfiler" to "Record",
            "action.pauseProfiler" to "Pause Recording",
            "action.clearProfiler" to "Clear",
            "action.exportProfiler" to "Export JSON",
            "action.saveBaseline" to "Save Baseline",
            "profiler.empty" to "No frames recorded yet — play the scene or move the viewport.",
            "profiler.recording" to "Recording real frames",
            "profiler.paused" to "Recording paused",
            "profiler.worstFrame" to "Worst frame {ms} ms",
            "profiler.hottestScope" to "Hottest scope: {scope}",
            "profiler.pacing" to "Pacing jitter {ms} ms",
            "profiler.baseline" to "Baseline: {summary}",
            "profiler.noBaseline" to "No baseline saved",
            "inspector.noSelection" to "Select an entity to inspect its components.",
            "inspector.noComponents" to "No components yet — add one below.",
            "inspector.components" to "{count} component(s)",
            "inspector.overridden" to "{count} overridden field(s)",
            "inspector.searchFields" to "Search fields…",
            "inspector.showAdvanced" to "Advanced",
            "inspector.rotlang" to "Rotlang for this entity",
            "inspector.presentOn" to "on {present} of {total} selected",
            "assets.grid" to "Grid",
            "assets.list" to "List",
            "assets.tree" to "Tree",
            "assets.broken" to "Broken references",
            "assets.dependencies" to "Dependencies",
            "assets.dependents" to "Used by",
            "assets.noSelection" to "Select an asset to see import settings.",
            "assets.applyImport" to "Apply Import Settings",
            "assets.revertImport" to "Revert",
            "assets.rename" to "Rename",
            "assets.delete" to "Delete",
            "assets.favourites" to "Favourites",
            "assets.recents" to "Recent",
            "assets.dirty" to "Needs reimport",
            "assets.allKinds" to "All",
            "palette.hint" to "↑↓ navigate · Enter confirm · Esc close",
            "palette.position" to "{position} of {total}",
            "palette.noMatches" to "No matches for “{query}”",
            "command.search" to "Type a command…",
            "prefs.theme" to "Theme",
            "prefs.theme.help" to "D2 is white on black, the Ma3d identity.",
            "prefs.locale" to "Language",
            "prefs.locale.help" to "English and Spanish are first-class.",
            "prefs.density" to "Density",
            "prefs.uiScale" to "UI Scale",
            "prefs.layout" to "Layout Preset",
            "prefs.autosave" to "Autosave (seconds)",
            "prefs.autosave.help" to "0 disables autosave.",
            "prefs.confirmDelete" to "Confirm Before Delete",
            "prefs.profilerBudget" to "Frame Budget (ms)",
            "prefs.profilerAuto" to "Record Profiler Automatically",
            "prefs.profilerAuto.help" to "Frames come from the real viewport and play loop.",
            "prefs.assetThumb" to "Thumbnail Size (px)",
            "prefs.assetGrid" to "Assets Grid by Default",
            "prefs.inspectorAdvanced" to "Show Advanced Fields",
            "prefs.reducedMotion" to "Reduced Motion",
            "prefs.largeTargets" to "Large Targets",
            "prefs.shortcuts" to "Keyboard Shortcuts",
            "prefs.resetCategory" to "Reset Section",
            "prefs.modified" to "{count} modified setting(s)",
            "layout.default" to "Default",
            "layout.levelDesign" to "Level Design",
            "layout.visualScript" to "Visual Script",
            "layout.animation" to "Animation",
            "layout.profiling" to "Profiling",
            "layout.compact" to "Compact",
            "a11y.paletteRow" to "{title}, {position} of {total}",
            "a11y.assetTile" to "{name}, {kind}, {size}",
            "a11y.component" to "{title} component, {fields} fields",
            "plural.asset.one" to "{count} asset",
            "plural.asset.other" to "{count} assets",
            "plural.frame.one" to "{count} frame",
            "plural.frame.other" to "{count} frames",
        )

    private val es: Map<String, String> =
        mapOf(
            "panel.hierarchy" to "Jerarquía",
            "panel.viewport" to "Vista",
            "panel.inspector" to "Inspector",
            "panel.console" to "Consola",
            "panel.timeline" to "Línea de tiempo",
            "panel.material" to "Grafo de materiales",
            "panel.project" to "Proyecto",
            "panel.profiler" to "Perfilador",
            "panel.assets" to "Recursos",
            "panel.frameProfiler" to "Perfilador de frames",
            "panel.visualScript" to "Script visual",
            "panel.history" to "Historial",
            "panel.deepInspector" to "Inspector+",
            "action.play" to "Reproducir",
            "action.pause" to "Pausar",
            "action.stop" to "Detener",
            "action.stepFrame" to "Avanzar un frame",
            "action.undo" to "Deshacer",
            "action.redo" to "Rehacer",
            "action.save" to "Guardar",
            "action.addNode" to "Agregar nodo",
            "action.deleteSelection" to "Borrar selección",
            "action.duplicate" to "Duplicar",
            "action.copy" to "Copiar",
            "action.paste" to "Pegar",
            "action.frameAll" to "Encuadrar todo",
            "action.frameSelection" to "Encuadrar selección",
            "action.autoLayout" to "Organizar automáticamente",
            "action.searchNodes" to "Buscar nodos…",
            "action.searchAssets" to "Buscar recursos…",
            "action.searchConsole" to "Filtrar consola…",
            "visual.nodes" to "{count} nodos",
            "visual.links" to "{count} conexiones",
            "visual.issues" to "{count} problemas",
            "visual.noIssues" to "Sin problemas: el Rotlang está al día",
            "visual.preview" to "Rotlang generado",
            "visual.minimap" to "Minimapa",
            "visual.zoom" to "Zoom {percent}%",
            "visual.connected" to "Conectado {from} → {to}",
            "visual.deleted" to "Se borraron {count} nodo(s)",
            "visual.added" to "Se agregó {title}",
            "profiler.frameTime" to "Frame {ms} ms",
            "profiler.drawCalls" to "{count} draw calls",
            "profiler.memory" to "{mb} MB",
            "profiler.hitch" to "Tirón: {ms} ms en el frame {frame}",
            "profiler.budget" to "Presupuesto {ms} ms",
            "history.current" to "Estado actual",
            "history.jump" to "Ir a «{label}»",
            "inspector.mixed" to "Valores mixtos",
            "inspector.curve" to "Curva",
            "inspector.gradient" to "Gradiente",
            "inspector.color" to "Color",
            "assets.importSettings" to "Ajustes de importación",
            "assets.reimport" to "Reimportar",
            "assets.thumbnail" to "Miniatura",
            "play.hotReloaded" to "Recarga en caliente: {count} cambio(s)",
            "play.paused" to "Pausado en el frame {frame}",
            "play.stepped" to "Avanzó al frame {frame}",
            "status.ready" to "Listo",
            "a11y.node" to "Nodo {title}, {inputs} entradas, {outputs} salidas",
            "a11y.port" to "Puerto {name}, {type}, {direction}",
            "a11y.wire" to "Cable de {from} a {to}",
            "a11y.panel" to "Panel {title}",
            "a11y.slider" to "{label}: {percent}%",
            "a11y.curveKey" to "Clave de curva en {x}, {y}",
            "a11y.gradientStop" to "Parada de gradiente al {percent}%",
            "a11y.historyEntry" to "{label}, {position} de {total}",
            "plural.node.one" to "{count} nodo",
            "plural.node.other" to "{count} nodos",
            "plural.issue.one" to "{count} problema",
            "plural.issue.other" to "{count} problemas",
            "plural.change.one" to "{count} cambio",
            "plural.change.other" to "{count} cambios",
            "panel.preferences" to "Preferencias",
            "panel.commandPalette" to "Paleta de comandos",
            "action.openCommandPalette" to "Abrir paleta de comandos",
            "action.preferences" to "Preferencias",
            "action.resetLayout" to "Restablecer layout",
            "action.applyLayout" to "Aplicar layout",
            "action.addComponent" to "Agregar componente",
            "action.removeComponent" to "Quitar componente",
            "action.resetField" to "Restablecer valor",
            "action.recordProfiler" to "Grabar",
            "action.pauseProfiler" to "Pausar grabación",
            "action.clearProfiler" to "Limpiar",
            "action.exportProfiler" to "Exportar JSON",
            "action.saveBaseline" to "Guardar línea base",
            "profiler.empty" to "Todavía no hay frames: reproducí la escena o mové la vista.",
            "profiler.recording" to "Grabando frames reales",
            "profiler.paused" to "Grabación pausada",
            "profiler.worstFrame" to "Peor frame {ms} ms",
            "profiler.hottestScope" to "Scope más caro: {scope}",
            "profiler.pacing" to "Jitter de pacing {ms} ms",
            "profiler.baseline" to "Línea base: {summary}",
            "profiler.noBaseline" to "Sin línea base guardada",
            "inspector.noSelection" to "Seleccioná una entidad para ver sus componentes.",
            "inspector.noComponents" to "Sin componentes todavía: agregá uno abajo.",
            "inspector.components" to "{count} componente(s)",
            "inspector.overridden" to "{count} campo(s) modificado(s)",
            "inspector.searchFields" to "Buscar campos…",
            "inspector.showAdvanced" to "Avanzados",
            "inspector.rotlang" to "Rotlang de esta entidad",
            "inspector.presentOn" to "en {present} de {total} seleccionados",
            "assets.grid" to "Grilla",
            "assets.list" to "Lista",
            "assets.tree" to "Árbol",
            "assets.broken" to "Referencias rotas",
            "assets.dependencies" to "Dependencias",
            "assets.dependents" to "Usado por",
            "assets.noSelection" to "Seleccioná un recurso para ver su importación.",
            "assets.applyImport" to "Aplicar importación",
            "assets.revertImport" to "Revertir",
            "assets.rename" to "Renombrar",
            "assets.delete" to "Borrar",
            "assets.favourites" to "Favoritos",
            "assets.recents" to "Recientes",
            "assets.dirty" to "Necesita reimportación",
            "assets.allKinds" to "Todos",
            "palette.hint" to "↑↓ navegar · Enter confirmar · Esc cerrar",
            "palette.position" to "{position} de {total}",
            "palette.noMatches" to "Sin resultados para «{query}»",
            "command.search" to "Escribí un comando…",
            "prefs.theme" to "Tema",
            "prefs.theme.help" to "D2 es blanco sobre negro, la identidad Ma3d.",
            "prefs.locale" to "Idioma",
            "prefs.locale.help" to "Inglés y español son de primera clase.",
            "prefs.density" to "Densidad",
            "prefs.uiScale" to "Escala de UI",
            "prefs.layout" to "Layout",
            "prefs.autosave" to "Autoguardado (segundos)",
            "prefs.autosave.help" to "0 desactiva el autoguardado.",
            "prefs.confirmDelete" to "Confirmar antes de borrar",
            "prefs.profilerBudget" to "Presupuesto de frame (ms)",
            "prefs.profilerAuto" to "Grabar profiler automáticamente",
            "prefs.profilerAuto.help" to "Los frames vienen de la vista y del play reales.",
            "prefs.assetThumb" to "Tamaño de miniatura (px)",
            "prefs.assetGrid" to "Recursos en grilla por defecto",
            "prefs.inspectorAdvanced" to "Mostrar campos avanzados",
            "prefs.reducedMotion" to "Movimiento reducido",
            "prefs.largeTargets" to "Objetivos grandes",
            "prefs.shortcuts" to "Atajos de teclado",
            "prefs.resetCategory" to "Restablecer sección",
            "prefs.modified" to "{count} ajuste(s) modificado(s)",
            "layout.default" to "Predeterminado",
            "layout.levelDesign" to "Diseño de niveles",
            "layout.visualScript" to "Script visual",
            "layout.animation" to "Animación",
            "layout.profiling" to "Perfilado",
            "layout.compact" to "Compacto",
            "a11y.paletteRow" to "{title}, {position} de {total}",
            "a11y.assetTile" to "{name}, {kind}, {size}",
            "a11y.component" to "Componente {title}, {fields} campos",
            "plural.asset.one" to "{count} recurso",
            "plural.asset.other" to "{count} recursos",
            "plural.frame.one" to "{count} frame",
            "plural.frame.other" to "{count} frames",
        )

    private fun table(locale: StudioLocale): Map<String, String> = if (locale == StudioLocale.ES) es else en

    /** All keys, for parity checks and translation tooling. */
    public fun keys(): Set<String> = en.keys

    public fun keysFor(locale: StudioLocale): Set<String> = table(locale).keys

    /** Localised text; unknown keys echo the key so gaps are visible in UI. */
    public fun text(
        locale: StudioLocale,
        key: String,
        args: Map<String, Any> = emptyMap(),
    ): String {
        var result = table(locale)[key] ?: en[key] ?: return key
        for ((name, value) in args) {
            result = result.replace("{$name}", value.toString())
        }
        return result
    }

    /** Plural-aware text: `plural.node` with count 1 vs anything else. */
    public fun plural(
        locale: StudioLocale,
        baseKey: String,
        count: Int,
    ): String {
        val suffix = if (count == 1) "one" else "other"
        return text(locale, "$baseKey.$suffix", mapOf("count" to count))
    }

    /** Panel title for a docking panel id, localised. */
    public fun panelTitle(
        locale: StudioLocale,
        panelId: String,
    ): String = text(locale, "panel.$panelId")
}

/** Screen-reader descriptions built from the same string table. */
public object AccessibilityLabels {
    public fun node(
        locale: StudioLocale,
        node: VisualNode,
        selected: Boolean,
    ): String {
        val descriptor = VisualNodeCatalog.descriptor(node.kind)
        val base =
            StudioStrings.text(
                locale,
                "a11y.node",
                mapOf(
                    "title" to descriptor.titleFor(node),
                    "inputs" to VisualNodePorts.inputs(node).size,
                    "outputs" to VisualNodePorts.outputs(node).size,
                ),
            )
        return if (selected) "$base, selected" else base
    }

    public fun port(
        locale: StudioLocale,
        port: VisualPort,
        connected: Boolean,
    ): String {
        val base =
            StudioStrings.text(
                locale,
                "a11y.port",
                mapOf(
                    "name" to port.name,
                    "type" to port.type.name.lowercase(),
                    "direction" to if (port.isInput) "input" else "output",
                ),
            )
        return if (connected) "$base, connected" else base
    }

    public fun panel(
        locale: StudioLocale,
        panelId: String,
    ): String =
        StudioStrings.text(
            locale,
            "a11y.panel",
            mapOf("title" to StudioStrings.panelTitle(locale, panelId)),
        )

    public fun slider(
        locale: StudioLocale,
        label: String,
        normalized: Float,
    ): String =
        StudioStrings.text(
            locale,
            "a11y.slider",
            mapOf("label" to label, "percent" to (normalized.coerceIn(0f, 1f) * 100).toInt()),
        )
}

/** One bindable Studio action with its default chord. */
public data class ShortcutBinding(
    public val actionId: String,
    public val labelKey: String,
    public val chord: KeyChord,
    public val context: String = "global",
) {
    /** Human form, e.g. `Ctrl+Shift+Z`. */
    public fun chordText(): String =
        buildString {
            if (chord.ctrl) append("Ctrl+")
            if (chord.alt) append("Alt+")
            if (chord.shift) append("Shift+")
            append(chord.key.uppercase())
        }
}

/**
 * The shortcut catalog: defaults, remapping, conflict detection and a
 * compact persistence format. Contexts keep viewport keys (W/E/R tools)
 * from conflicting with text-field typing.
 */
public class ShortcutCatalog(
    bindings: List<ShortcutBinding> = defaultBindings(),
) {
    private val byAction: LinkedHashMap<String, ShortcutBinding> =
        LinkedHashMap(bindings.associateBy { it.actionId })

    public fun bindings(): List<ShortcutBinding> = byAction.values.toList()

    public fun binding(actionId: String): ShortcutBinding? = byAction[actionId]

    /** Action bound to [chord] in [context] (or global), if any. */
    public fun actionFor(
        chord: KeyChord,
        context: String = "global",
    ): String? =
        byAction.values
            .firstOrNull {
                it.chord == chord && (it.context == context || it.context == "global")
            }?.actionId

    /** Bindings that collide with [candidate] in an overlapping context. */
    public fun conflicts(candidate: ShortcutBinding): List<ShortcutBinding> =
        byAction.values.filter { existing ->
            existing.actionId != candidate.actionId &&
                existing.chord == candidate.chord &&
                (
                    existing.context == candidate.context ||
                        existing.context == "global" ||
                        candidate.context == "global"
                )
        }

    /**
     * Remaps [actionId] to [chord]. Returns the conflicting action ids;
     * when non-empty nothing changes unless [force] steals the chord.
     */
    public fun remap(
        actionId: String,
        chord: KeyChord,
        force: Boolean = false,
    ): List<String> {
        val existing = byAction[actionId] ?: return listOf(actionId)
        val candidate = existing.copy(chord = chord)
        val clashes = conflicts(candidate)
        if (clashes.isNotEmpty() && !force) return clashes.map { it.actionId }
        byAction[actionId] = candidate
        return emptyList()
    }

    public fun resetToDefaults() {
        byAction.clear()
        for (binding in defaultBindings()) byAction[binding.actionId] = binding
    }

    /** `action=ctrl+shift+z;…` — only non-default bindings are written. */
    public fun encodeOverrides(): String {
        val defaults = defaultBindings().associateBy { it.actionId }
        return byAction.values
            .filter { defaults[it.actionId]?.chord != it.chord }
            .joinToString(";") { binding ->
                val parts = mutableListOf<String>()
                if (binding.chord.ctrl) parts.add("ctrl")
                if (binding.chord.alt) parts.add("alt")
                if (binding.chord.shift) parts.add("shift")
                parts.add(binding.chord.key.lowercase())
                "${binding.actionId}=${parts.joinToString("+")}"
            }
    }

    public companion object {
        public fun defaultBindings(): List<ShortcutBinding> =
            listOf(
                ShortcutBinding("play.toggle", "action.play", KeyChord("f5")),
                ShortcutBinding("play.pause", "action.pause", KeyChord("f6")),
                ShortcutBinding("play.step", "action.stepFrame", KeyChord("f10")),
                ShortcutBinding("edit.undo", "action.undo", KeyChord("z", ctrl = true)),
                ShortcutBinding("edit.redo", "action.redo", KeyChord("z", ctrl = true, shift = true)),
                ShortcutBinding("file.save", "action.save", KeyChord("s", ctrl = true)),
                ShortcutBinding("graph.addNode", "action.addNode", KeyChord("a", shift = true), context = "visual"),
                ShortcutBinding("graph.delete", "action.deleteSelection", KeyChord("delete"), context = "visual"),
                ShortcutBinding("graph.duplicate", "action.duplicate", KeyChord("d", ctrl = true), context = "visual"),
                ShortcutBinding("graph.copy", "action.copy", KeyChord("c", ctrl = true), context = "visual"),
                ShortcutBinding("graph.paste", "action.paste", KeyChord("v", ctrl = true), context = "visual"),
                ShortcutBinding("graph.frameAll", "action.frameAll", KeyChord("f"), context = "visual"),
                ShortcutBinding("graph.autoLayout", "action.autoLayout", KeyChord("l", ctrl = true), context = "visual"),
                ShortcutBinding("graph.search", "action.searchNodes", KeyChord("k", ctrl = true), context = "visual"),
                ShortcutBinding("viewport.frameSelection", "action.frameSelection", KeyChord("f"), context = "viewport"),
                ShortcutBinding("viewport.translate", "action.play", KeyChord("w"), context = "viewport"),
                ShortcutBinding("viewport.rotate", "action.play", KeyChord("e"), context = "viewport"),
                ShortcutBinding("viewport.scale", "action.play", KeyChord("r"), context = "viewport"),
            )

        /** Applies [encodeOverrides] text onto a fresh catalog. */
        public fun decodeOverrides(text: String): ShortcutCatalog {
            val catalog = ShortcutCatalog()
            for (part in text.split(';')) {
                val fields = part.split('=', limit = 2)
                if (fields.size != 2) continue
                val tokens = fields[1].split('+').map { it.trim().lowercase() }
                val key = tokens.lastOrNull { it !in setOf("ctrl", "alt", "shift") } ?: continue
                catalog.remap(
                    fields[0].trim(),
                    KeyChord(
                        key = key,
                        ctrl = "ctrl" in tokens,
                        shift = "shift" in tokens,
                        alt = "alt" in tokens,
                    ),
                    force = true,
                )
            }
            return catalog
        }
    }
}

/**
 * Reduced-motion / density preferences the GUI honours: animation durations
 * collapse to zero, hit targets grow, and text scales — accessibility as
 * settings, not afterthoughts.
 */
public data class AccessibilitySettings(
    public val reducedMotion: Boolean = false,
    public val largeTargets: Boolean = false,
    public val textScale: Float = 1f,
    public val highContrast: Boolean = false,
    public val locale: StudioLocale = StudioLocale.EN,
) {
    init {
        require(textScale in 0.8f..1.6f) { "text scale must be within 0.8..1.6" }
    }

    /** Animation duration after the reduced-motion preference. */
    public fun animationMillis(baseMillis: Int): Int = if (reducedMotion) 0 else baseMillis

    /** Minimum interactive size in dp (WCAG target guidance when large). */
    public fun minTargetDp(baseDp: Float): Float = if (largeTargets) maxOf(baseDp, 40f) else baseDp

    public fun encode(): String =
        "motion=${if (reducedMotion) 0 else 1};targets=${if (largeTargets) 1 else 0};" +
            "scale=$textScale;contrast=${if (highContrast) 1 else 0};locale=${locale.tag}"

    public companion object {
        public fun decode(text: String): AccessibilitySettings {
            val values =
                text
                    .split(';')
                    .mapNotNull { part ->
                        val fields = part.split('=', limit = 2)
                        if (fields.size == 2) fields[0].trim() to fields[1].trim() else null
                    }.toMap()
            return AccessibilitySettings(
                reducedMotion = values["motion"] == "0",
                largeTargets = values["targets"] == "1",
                textScale = values["scale"]?.toFloatOrNull()?.coerceIn(0.8f, 1.6f) ?: 1f,
                highContrast = values["contrast"] == "1",
                locale = StudioLocale.fromTag(values["locale"] ?: "en"),
            )
        }
    }
}
