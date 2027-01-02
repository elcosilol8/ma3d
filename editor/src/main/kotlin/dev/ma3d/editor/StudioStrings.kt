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
            "panel.diagnostics" to "Diagnostics",
            "panel.search" to "Search",
            "panel.profilerDeep" to "Profiler+",
            "panel.assetInsights" to "Asset Insights",
            "panel.visualSync" to "Visual Sync",
            "diag.reportTitle" to "Session diagnostics — {scene}",
            "diag.project" to "Project",
            "diag.health" to "Health",
            "diag.nodes" to "Nodes",
            "diag.leaves" to "leaves",
            "diag.maxDepth" to "Max depth",
            "diag.components" to "Components",
            "diag.selection" to "Selection",
            "diag.undo" to "Undo",
            "diag.redo" to "Redo",
            "diag.bounds" to "Bounds size",
            "diag.issues" to "Issues",
            "diag.noIssues" to "No issues — the session is clean.",
            "diag.largestSubtrees" to "Largest subtrees",
            "diag.diffSummary" to "+{added} added, -{removed} removed, {changed} changed",
            "diag.issue.largeScene" to "Scene has {count} nodes; consider splitting it.",
            "diag.issue.duplicateName" to "Name '{name}' is used by {count} nodes.",
            "diag.issue.nonFinite" to "{path} has a non-finite transform.",
            "diag.issue.zeroScale" to "{path} has zero scale on an axis.",
            "diag.issue.tinyScale" to "{path} has a near-zero scale.",
            "diag.issue.hugeScale" to "{path} has an extreme scale.",
            "diag.issue.negativeScale" to "{path} has negative scale (mirrored).",
            "diag.issue.farFromOrigin" to "{path} is {distance} units from the origin.",
            "diag.issue.deepHierarchy" to "{path} sits at depth {depth}.",
            "diag.issue.wideNode" to "{path} has {count} direct children.",
            "diag.issue.orphanedComponents" to "{count} component owner(s) left the scene.",
            "diag.issue.unknownComponent" to "{path} has unknown component '{name}'.",
            "diag.issue.dirtyScript" to "Script {path} has unsaved changes.",
            "diag.issue.dirtyScene" to "Scene '{scene}' has unsaved changes.",
            "diag.snapshot" to "Snapshot",
            "diag.compareSnapshot" to "Compare with snapshot",
            "diag.copyReport" to "Copy report",
            "diag.depthHistogram" to "Depth histogram",
            "diag.duplicateNames" to "Duplicate names",
            "diag.entityNodes" to "Nodes with entity",
            "diag.dirty" to "Unsaved",
            "diag.clean" to "Saved",
            "diag.playing" to "Playing",
            "diag.stopped" to "Stopped",
            "search.kind.node" to "Nodes",
            "search.kind.asset" to "Assets",
            "search.kind.command" to "Commands",
            "search.kind.visualNode" to "Visual nodes",
            "search.kind.script" to "Scripts",
            "search.kind.component" to "Components",
            "search.kind.panel" to "Panels",
            "search.placeholder" to "Search nodes, assets, commands…",
            "search.allKinds" to "All",
            "search.noResults" to "No results for '{query}'",
            "search.recent" to "Recent",
            "search.results" to "{count} result(s)",
            "search.indexed" to "{count} indexed from the live session",
            "search.refresh" to "Refresh",
            "diag.primary" to "Primary",
            "bundle.reportTitle" to "Studio report — {scene}",
            "bundle.surfaces" to "Surfaces",
            "bundle.recommendations" to "Recommendations",
            "bundle.headline.diagnostics" to "{nodes} nodes, {issues} issue(s)",
            "bundle.headline.profiler" to "{frames} frames, p95 {p95} ms",
            "bundle.headline.assets" to "{count} assets, {broken} broken",
            "bundle.headline.visual" to "{nodes} nodes, {issues} issue(s)",
            "bundle.issue.visualErrors" to "Visual graph has {count} error(s).",
            "bundle.issue.unreachable" to "Statement {node} is unreachable.",
            "bundle.rec.fixBrokenAssets" to "Fix {count} broken asset reference(s) first.",
            "bundle.rec.fixVisualErrors" to "Fix {count} visual graph error(s); Rotlang cannot generate cleanly.",
            "bundle.rec.fixSceneErrors" to "Fix {count} scene error(s) in Diagnostics.",
            "bundle.rec.profilerOverBudget" to "{percent}% of frames bust the budget; hottest scope: {scope}.",
            "bundle.rec.profilerStreak" to "Longest over-budget streak is {count} frames; look for hitches.",
            "bundle.rec.dedupeAssets" to "Deduplicate identical assets to reclaim {bytes}.",
            "bundle.rec.reviewOrphans" to "Review {count} orphan asset candidate(s).",
            "bundle.rec.saveWork" to "Save the scene and {count} dirty script(s).",
            "bundle.rec.recordProfiler" to "Record real profiler frames to get a performance verdict.",
            "bundle.rec.unusedVariables" to "Variables written but never read: {names}.",
            "bundle.copyReport" to "Copy studio report",
            "bundle.overall" to "Overall health",
            "visualSync.editText" to "Edit Rotlang (commit to stage)",
            "profilerDeep.reportTitle" to "Profiler deep report",
            "profilerDeep.frames" to "Frames",
            "profilerDeep.mean" to "Mean",
            "profilerDeep.stability" to "Stability",
            "profilerDeep.suggestedBudget" to "Suggested budget",
            "profilerDeep.longestStreak" to "Longest over-budget streak",
            "profilerDeep.scopes" to "Scopes",
            "profilerDeep.correlations" to "Correlations with frame time",
            "profilerDeep.splitHalf" to "First half -> second half",
            "profilerDeep.stability.noData" to "No data",
            "profilerDeep.stability.locked" to "Locked",
            "profilerDeep.stability.stable" to "Stable",
            "profilerDeep.stability.jittery" to "Jittery",
            "profilerDeep.stability.spiky" to "Spiky",
            "profilerDeep.stability.overBudget" to "Over budget",
            "profilerDeep.corrStrong" to "strong",
            "profilerDeep.corrModerate" to "moderate",
            "profilerDeep.corrWeak" to "weak",
            "profilerDeep.corrNone" to "none",
            "profilerDeep.corrUndefined" to "undefined (constant)",
            "profilerDeep.histogram" to "Frame-time histogram",
            "profilerDeep.headroom" to "Headroom",
            "profilerDeep.unattributed" to "Unattributed",
            "profilerDeep.memory" to "Memory",
            "profilerDeep.gc" to "GC",
            "profilerDeep.drawCalls" to "Draw calls",
            "profilerDeep.triangles" to "Triangles",
            "profilerDeep.tailScope" to "Tail scope",
            "profilerDeep.copyReport" to "Copy report",
            "assetsDeep.reportTitle" to "Asset insights",
            "assetsDeep.total" to "Total assets",
            "assetsDeep.dirty" to "Needs reimport",
            "assetsDeep.broken" to "Broken",
            "assetsDeep.orphans" to "Orphan candidates",
            "assetsDeep.duplicates" to "Duplicate waste",
            "assetsDeep.byKind" to "By kind",
            "assetsDeep.byFolder" to "By folder",
            "assetsDeep.largest" to "Largest",
            "assetsDeep.reimportOrder" to "Reimport order",
            "assetsDeep.mostReferenced" to "Most referenced",
            "assetsDeep.deepest" to "Deepest chains",
            "assetsDeep.copyReport" to "Copy report",
            "assetsDeep.issue.broken" to "{path} misses {count} dependency(ies).",
            "assetsDeep.issue.cycle" to "Dependency cycle: {path}",
            "assetsDeep.issue.duplicate" to "{count} identical assets waste {bytes}.",
            "assetsDeep.issue.orphan" to "{path} is referenced by nothing.",
            "assetsDeep.issue.unknownKind" to "{path} has an unknown asset kind.",
            "assetsDeep.issue.dirty" to "{count} asset(s) need reimport.",
            "visualSync.verify" to "Verify Round Trip",
            "visualSync.inSync" to "Graph and Rotlang in sync",
            "visualSync.graphDirty" to "Graph edited — regenerate Rotlang",
            "visualSync.textDirty" to "Rotlang edited — re-open as graph",
            "visualSync.conflict" to "Both sides edited — resolve the conflict",
            "visualSync.textInvalid" to "Rotlang does not parse: {error}",
            "visualSync.roundTripExact" to "Round trip exact: generate/parse/generate is a fixed point",
            "visualSync.roundTripDrift" to "Round trip drift: {count} change(s)",
            "visualSync.roundTripError" to "Round trip failed: {error}",
            "visualSync.diffSummary" to "+{added} nodes, -{removed} nodes, {changed} changed, {links} link change(s)",
            "visualSync.syncFromGraph" to "Graph -> Rotlang",
            "visualSync.syncFromText" to "Rotlang -> Graph",
            "visualSync.keepGraph" to "Keep graph",
            "visualSync.keepText" to "Keep Rotlang",
            "visualSync.metrics" to "Complexity",
            "visualSync.cyclomatic" to "Cyclomatic",
            "visualSync.maxDepth" to "Max exec depth",
            "visualSync.unreachable" to "Unreachable statements",
            "visualSync.variables" to "Variables",
            "visualSync.fingerprint" to "Fingerprint",
            "visualSync.generated" to "Generated Rotlang",
            "visualSync.noAi" to "Deterministic codegen — no AI in Studio",
            "palette.ready" to "Ready",
            "palette.saveScripts" to "Save Dirty Scripts",
            "palette.category.file" to "File",
            "palette.category.edit" to "Edit",
            "palette.category.view" to "View",
            "palette.category.play" to "Play",
            "palette.category.profiler" to "Profiler",
            "palette.category.assets" to "Assets",
            "palette.category.visual" to "Visual Script",
            "palette.blocked.noSelection" to "Select something first",
            "palette.blocked.alreadyPlaying" to "Already playing",
            "palette.blocked.notPlaying" to "Not playing",
            "palette.blocked.sceneClean" to "Scene already saved",
            "palette.blocked.nothingToUndo" to "Nothing to undo",
            "palette.blocked.nothingToRedo" to "Nothing to redo",
            "palette.blocked.noProfilerFrames" to "No profiler frames recorded yet",
            "palette.blocked.noAssets" to "No assets in the project",
            "palette.blocked.noBrokenAssets" to "No broken assets",
            "palette.blocked.noDirtyScripts" to "No dirty scripts",
            "palette.pinned" to "Pinned",
            "palette.pin" to "Pin",
            "palette.unpin" to "Unpin",
            "a11y.diagnostic" to "{severity}: {message}",
            "a11y.searchHit" to "{title}, {kind}",
            "a11y.histogramBucket" to "{from} to {to} ms: {count} frames",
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
            "panel.diagnostics" to "Diagnóstico",
            "panel.search" to "Buscar",
            "panel.profilerDeep" to "Perfilador+",
            "panel.assetInsights" to "Recursos en detalle",
            "panel.visualSync" to "Sync visual",
            "diag.reportTitle" to "Diagnóstico de sesión — {scene}",
            "diag.project" to "Proyecto",
            "diag.health" to "Salud",
            "diag.nodes" to "Nodos",
            "diag.leaves" to "hojas",
            "diag.maxDepth" to "Profundidad máxima",
            "diag.components" to "Componentes",
            "diag.selection" to "Selección",
            "diag.undo" to "Deshacer",
            "diag.redo" to "Rehacer",
            "diag.bounds" to "Tamaño de límites",
            "diag.issues" to "Problemas",
            "diag.noIssues" to "Sin problemas: la sesión está limpia.",
            "diag.largestSubtrees" to "Subárboles más grandes",
            "diag.diffSummary" to "+{added} agregados, -{removed} borrados, {changed} cambiados",
            "diag.issue.largeScene" to "La escena tiene {count} nodos; considerá dividirla.",
            "diag.issue.duplicateName" to "El nombre '{name}' lo usan {count} nodos.",
            "diag.issue.nonFinite" to "{path} tiene una transformación no finita.",
            "diag.issue.zeroScale" to "{path} tiene escala cero en un eje.",
            "diag.issue.tinyScale" to "{path} tiene una escala casi cero.",
            "diag.issue.hugeScale" to "{path} tiene una escala extrema.",
            "diag.issue.negativeScale" to "{path} tiene escala negativa (espejado).",
            "diag.issue.farFromOrigin" to "{path} está a {distance} unidades del origen.",
            "diag.issue.deepHierarchy" to "{path} está a profundidad {depth}.",
            "diag.issue.wideNode" to "{path} tiene {count} hijos directos.",
            "diag.issue.orphanedComponents" to "{count} dueño(s) de componentes salieron de la escena.",
            "diag.issue.unknownComponent" to "{path} tiene el componente desconocido '{name}'.",
            "diag.issue.dirtyScript" to "El script {path} tiene cambios sin guardar.",
            "diag.issue.dirtyScene" to "La escena '{scene}' tiene cambios sin guardar.",
            "diag.snapshot" to "Capturar estado",
            "diag.compareSnapshot" to "Comparar con la captura",
            "diag.copyReport" to "Copiar reporte",
            "diag.depthHistogram" to "Histograma de profundidad",
            "diag.duplicateNames" to "Nombres duplicados",
            "diag.entityNodes" to "Nodos con entidad",
            "diag.dirty" to "Sin guardar",
            "diag.clean" to "Guardado",
            "diag.playing" to "Reproduciendo",
            "diag.stopped" to "Detenido",
            "search.kind.node" to "Nodos",
            "search.kind.asset" to "Recursos",
            "search.kind.command" to "Comandos",
            "search.kind.visualNode" to "Nodos visuales",
            "search.kind.script" to "Scripts",
            "search.kind.component" to "Componentes",
            "search.kind.panel" to "Paneles",
            "search.placeholder" to "Buscar nodos, recursos, comandos…",
            "search.allKinds" to "Todo",
            "search.noResults" to "Sin resultados para '{query}'",
            "search.recent" to "Recientes",
            "search.results" to "{count} resultado(s)",
            "search.indexed" to "{count} indexados desde la sesión real",
            "search.refresh" to "Actualizar",
            "diag.primary" to "Principal",
            "bundle.reportTitle" to "Reporte de Studio — {scene}",
            "bundle.surfaces" to "Superficies",
            "bundle.recommendations" to "Recomendaciones",
            "bundle.headline.diagnostics" to "{nodes} nodos, {issues} problema(s)",
            "bundle.headline.profiler" to "{frames} frames, p95 {p95} ms",
            "bundle.headline.assets" to "{count} recursos, {broken} rotos",
            "bundle.headline.visual" to "{nodes} nodos, {issues} problema(s)",
            "bundle.issue.visualErrors" to "El grafo visual tiene {count} error(es).",
            "bundle.issue.unreachable" to "La sentencia {node} es inalcanzable.",
            "bundle.rec.fixBrokenAssets" to "Arreglá primero {count} referencia(s) de recursos rotas.",
            "bundle.rec.fixVisualErrors" to "Arreglá {count} error(es) del grafo visual; el Rotlang no genera limpio.",
            "bundle.rec.fixSceneErrors" to "Arreglá {count} error(es) de escena en Diagnóstico.",
            "bundle.rec.profilerOverBudget" to "El {percent}% de los frames supera el presupuesto; scope más caro: {scope}.",
            "bundle.rec.profilerStreak" to "La racha más larga sobre presupuesto es de {count} frames; buscá tirones.",
            "bundle.rec.dedupeAssets" to "Deduplicá recursos idénticos para recuperar {bytes}.",
            "bundle.rec.reviewOrphans" to "Revisá {count} candidato(s) a recurso huérfano.",
            "bundle.rec.saveWork" to "Guardá la escena y {count} script(s) sucios.",
            "bundle.rec.recordProfiler" to "Grabá frames reales del perfilador para un veredicto de rendimiento.",
            "bundle.rec.unusedVariables" to "Variables escritas pero nunca leídas: {names}.",
            "bundle.copyReport" to "Copiar reporte de Studio",
            "bundle.overall" to "Salud general",
            "visualSync.editText" to "Editar Rotlang (confirmar para preparar)",
            "profilerDeep.reportTitle" to "Reporte profundo del perfilador",
            "profilerDeep.frames" to "Frames",
            "profilerDeep.mean" to "Media",
            "profilerDeep.stability" to "Estabilidad",
            "profilerDeep.suggestedBudget" to "Presupuesto sugerido",
            "profilerDeep.longestStreak" to "Racha más larga sobre presupuesto",
            "profilerDeep.scopes" to "Scopes",
            "profilerDeep.correlations" to "Correlaciones con el tiempo de frame",
            "profilerDeep.splitHalf" to "Primera mitad -> segunda mitad",
            "profilerDeep.stability.noData" to "Sin datos",
            "profilerDeep.stability.locked" to "Bloqueado",
            "profilerDeep.stability.stable" to "Estable",
            "profilerDeep.stability.jittery" to "Irregular",
            "profilerDeep.stability.spiky" to "Con picos",
            "profilerDeep.stability.overBudget" to "Sobre presupuesto",
            "profilerDeep.corrStrong" to "fuerte",
            "profilerDeep.corrModerate" to "moderada",
            "profilerDeep.corrWeak" to "débil",
            "profilerDeep.corrNone" to "nula",
            "profilerDeep.corrUndefined" to "indefinida (constante)",
            "profilerDeep.histogram" to "Histograma de tiempos",
            "profilerDeep.headroom" to "Margen",
            "profilerDeep.unattributed" to "Sin atribuir",
            "profilerDeep.memory" to "Memoria",
            "profilerDeep.gc" to "GC",
            "profilerDeep.drawCalls" to "Draw calls",
            "profilerDeep.triangles" to "Triángulos",
            "profilerDeep.tailScope" to "Scope de la cola",
            "profilerDeep.copyReport" to "Copiar reporte",
            "assetsDeep.reportTitle" to "Recursos en detalle",
            "assetsDeep.total" to "Recursos totales",
            "assetsDeep.dirty" to "Necesita reimportación",
            "assetsDeep.broken" to "Rotos",
            "assetsDeep.orphans" to "Candidatos huérfanos",
            "assetsDeep.duplicates" to "Desperdicio por duplicados",
            "assetsDeep.byKind" to "Por tipo",
            "assetsDeep.byFolder" to "Por carpeta",
            "assetsDeep.largest" to "Más grandes",
            "assetsDeep.reimportOrder" to "Orden de reimportación",
            "assetsDeep.mostReferenced" to "Más referenciados",
            "assetsDeep.deepest" to "Cadenas más profundas",
            "assetsDeep.copyReport" to "Copiar reporte",
            "assetsDeep.issue.broken" to "A {path} le faltan {count} dependencia(s).",
            "assetsDeep.issue.cycle" to "Ciclo de dependencias: {path}",
            "assetsDeep.issue.duplicate" to "{count} recursos idénticos desperdician {bytes}.",
            "assetsDeep.issue.orphan" to "Nada referencia a {path}.",
            "assetsDeep.issue.unknownKind" to "{path} tiene un tipo de recurso desconocido.",
            "assetsDeep.issue.dirty" to "{count} recurso(s) necesitan reimportación.",
            "visualSync.verify" to "Verificar ida y vuelta",
            "visualSync.inSync" to "Grafo y Rotlang en sync",
            "visualSync.graphDirty" to "Grafo editado: regenerá el Rotlang",
            "visualSync.textDirty" to "Rotlang editado: reabrilo como grafo",
            "visualSync.conflict" to "Ambos lados editados: resolvé el conflicto",
            "visualSync.textInvalid" to "El Rotlang no parsea: {error}",
            "visualSync.roundTripExact" to "Ida y vuelta exacta: generar/parsear/generar es punto fijo",
            "visualSync.roundTripDrift" to "Deriva en la ida y vuelta: {count} cambio(s)",
            "visualSync.roundTripError" to "Falló la ida y vuelta: {error}",
            "visualSync.diffSummary" to "+{added} nodos, -{removed} nodos, {changed} cambiados, {links} cambio(s) de cables",
            "visualSync.syncFromGraph" to "Grafo -> Rotlang",
            "visualSync.syncFromText" to "Rotlang -> Grafo",
            "visualSync.keepGraph" to "Quedarse con el grafo",
            "visualSync.keepText" to "Quedarse con el Rotlang",
            "visualSync.metrics" to "Complejidad",
            "visualSync.cyclomatic" to "Ciclomática",
            "visualSync.maxDepth" to "Profundidad exec máxima",
            "visualSync.unreachable" to "Sentencias inalcanzables",
            "visualSync.variables" to "Variables",
            "visualSync.fingerprint" to "Huella",
            "visualSync.generated" to "Rotlang generado",
            "visualSync.noAi" to "Codegen determinista: sin IA en Studio",
            "palette.ready" to "Listo",
            "palette.saveScripts" to "Guardar scripts sucios",
            "palette.category.file" to "Archivo",
            "palette.category.edit" to "Editar",
            "palette.category.view" to "Vista",
            "palette.category.play" to "Reproducción",
            "palette.category.profiler" to "Perfilador",
            "palette.category.assets" to "Recursos",
            "palette.category.visual" to "Script visual",
            "palette.blocked.noSelection" to "Seleccioná algo primero",
            "palette.blocked.alreadyPlaying" to "Ya está reproduciendo",
            "palette.blocked.notPlaying" to "No está reproduciendo",
            "palette.blocked.sceneClean" to "La escena ya está guardada",
            "palette.blocked.nothingToUndo" to "Nada para deshacer",
            "palette.blocked.nothingToRedo" to "Nada para rehacer",
            "palette.blocked.noProfilerFrames" to "Todavía no hay frames del perfilador",
            "palette.blocked.noAssets" to "No hay recursos en el proyecto",
            "palette.blocked.noBrokenAssets" to "No hay recursos rotos",
            "palette.blocked.noDirtyScripts" to "No hay scripts sucios",
            "palette.pinned" to "Fijado",
            "palette.pin" to "Fijar",
            "palette.unpin" to "Desfijar",
            "a11y.diagnostic" to "{severity}: {message}",
            "a11y.searchHit" to "{title}, {kind}",
            "a11y.histogramBucket" to "{from} a {to} ms: {count} frames",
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
