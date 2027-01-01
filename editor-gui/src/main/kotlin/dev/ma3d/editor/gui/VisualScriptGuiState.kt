package dev.ma3d.editor.gui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import dev.ma3d.editor.AccessibilitySettings
import dev.ma3d.editor.ConnectVerdict
import dev.ma3d.editor.GraphAlign
import dev.ma3d.editor.GraphCamera
import dev.ma3d.editor.GraphPoint
import dev.ma3d.editor.GraphRect
import dev.ma3d.editor.HotReloadTracker
import dev.ma3d.editor.InspectorCurve
import dev.ma3d.editor.InspectorGradient
import dev.ma3d.editor.LiveProfiler
import dev.ma3d.editor.NodePaletteNavigator
import dev.ma3d.editor.PaletteKey
import dev.ma3d.editor.PlayDebugger
import dev.ma3d.editor.PlaySession
import dev.ma3d.editor.PortType
import dev.ma3d.editor.ProfilerRecorder
import dev.ma3d.editor.Rgba
import dev.ma3d.editor.ShortcutCatalog
import dev.ma3d.editor.StudioLocale
import dev.ma3d.editor.StudioStrings
import dev.ma3d.editor.VisualGraphEditSession
import dev.ma3d.editor.VisualGraphIssue
import dev.ma3d.editor.VisualGraphTransforms
import dev.ma3d.editor.VisualLink
import dev.ma3d.editor.VisualNodeCatalog
import dev.ma3d.editor.VisualNodeGeometry
import dev.ma3d.editor.VisualNodeKind
import dev.ma3d.editor.VisualNodeUsage
import dev.ma3d.editor.VisualScriptParser
import dev.ma3d.editor.VisualTemplates

/**
 * Observable state for the Visual Script panel and the Studio surfaces
 * around it (history, live profiler, deep inspector, play session).
 *
 * Same rules as [EditorGuiState]: a [revision] counter drives
 * recomposition, edits go through the pure [VisualGraphEditSession] so
 * they are undoable, and failures land in [statusMessage] instead of
 * throwing through Compose. The Rotlang preview is regenerated from the
 * graph value after every edit — the graph and the text can never drift,
 * which is the whole point of the round-trip design.
 */
@Suppress("TooManyFunctions") // one facade over graph/camera/play/profiler by design
public class VisualScriptGuiState {
    /** Undoable graph editing session (selection, clipboard, history). */
    public val session: VisualGraphEditSession =
        VisualGraphEditSession(VisualTemplates.demoGraph())

    /** Palette recents/favourites. */
    public val usage: VisualNodeUsage = VisualNodeUsage()

    /** Shortcut catalog shown by the overlay and used by key handling. */
    public val shortcuts: ShortcutCatalog = ShortcutCatalog()

    /** Locale + accessibility preferences for Studio surfaces. */
    public var accessibility: AccessibilitySettings = AccessibilitySettings()
        private set

    /**
     * Live profiler window drawn by the profiler panel. Starts empty:
     * frames arrive from real work through [profilerRecorder] (viewport
     * renders, play steps), never from a seeded demo window.
     */
    public val liveProfiler: LiveProfiler = LiveProfiler()

    /** Producer feeding [liveProfiler] with measured frames. */
    public val profilerRecorder: ProfilerRecorder = ProfilerRecorder(liveProfiler)

    /** Keyboard navigation state for the node palette. */
    public val paletteNavigator: NodePaletteNavigator = NodePaletteNavigator()

    /** Play-in-editor transport (play/pause/step/time scale). */
    public val playSession: PlaySession = PlaySession()

    /** Watches + visual-node breakpoints for play mode. */
    public val debugger: PlayDebugger = PlayDebugger()

    /** Hot-reload diff tracker for edits made while playing. */
    public val hotReload: HotReloadTracker = HotReloadTracker()

    /** Deep-inspector demo values (curve/gradient/colour edited live). */
    public var inspectorCurve: InspectorCurve = InspectorCurve.easeInOut()
        private set
    public var inspectorGradient: InspectorGradient = InspectorGradient.sunset()
        private set
    public var inspectorColor: Rgba = Rgba(0.94f, 0.66f, 0.25f)
        private set
    public var inspectorRoughness: Float = 0.42f
        private set

    /** Canvas camera; starts framing the demo graph. */
    public var camera: GraphCamera =
        GraphCamera(centerX = 620f, centerY = 190f, zoom = 0.72f)
        private set

    /** Node-search text in the palette. */
    public var paletteQuery: String = ""
        private set

    /** Whether the node palette popup is open. */
    public var paletteOpen: Boolean = false
        private set

    /** Graph position where the next palette node will drop. */
    public var paletteDropPoint: GraphPoint = GraphPoint(120f, 120f)
        private set

    /** Port type filter while dragging a wire to empty canvas, if any. */
    public var palettePortFilter: PortType? = null
        private set

    /** Whether the Rotlang preview pane is visible. */
    public var showPreview: Boolean = true
        private set

    /** Whether node dragging snaps to the grid. */
    public var snapEnabled: Boolean = true
        private set

    /** Grid step in graph units when snapping. */
    public val snapGrid: Float = 20f

    /** Last action result, shown in the panel status line. */
    public var statusMessage: String = StudioStrings.text(StudioLocale.EN, "status.ready")
        private set

    /** Wire currently being dragged: source node/port + cursor (graph). */
    public var wireDrag: WireDrag? = null
        private set

    /** Marquee rectangle while box-selecting, in graph units. */
    public var marquee: GraphRect? = null
        private set

    /** Keyboard modifiers, fed by the panel's key handler for gestures. */
    public var shiftDown: Boolean = false
    public var altDown: Boolean = false
    public var ctrlDown: Boolean = false

    /** Monotonic change counter; reading it subscribes a composable. */
    public var revision: Int by mutableIntStateOf(0)
        private set

    private var cachedPreview: String = ""
    private var cachedIssues: List<VisualGraphIssue> = emptyList()
    private var cacheRevision: Int = -1

    /** One in-progress wire drag. */
    public data class WireDrag(
        public val fromNode: String,
        public val fromPort: String,
        public val fromIsInput: Boolean,
        public val cursor: GraphPoint,
    )

    private fun bump(message: String? = null) {
        if (message != null) statusMessage = message
        revision++
    }

    public fun locale(): StudioLocale = accessibility.locale

    public fun text(
        key: String,
        args: Map<String, Any> = emptyMap(),
    ): String = StudioStrings.text(locale(), key, args)

    public fun setLocale(locale: StudioLocale) {
        accessibility = accessibility.copy(locale = locale)
        bump()
    }

    public fun setAccessibility(settings: AccessibilitySettings) {
        accessibility = settings
        bump()
    }

    /** Generated Rotlang, cached per revision. */
    public fun rotlangPreview(): String {
        refreshCache()
        return cachedPreview
    }

    public fun issues(): List<VisualGraphIssue> {
        refreshCache()
        return cachedIssues
    }

    public fun errorCount(): Int = issues().count { it.isError }

    private fun refreshCache() {
        if (cacheRevision == revision) return
        cacheRevision = revision
        cachedIssues = session.issues()
        cachedPreview =
            try {
                session.rotlangPreview()
            } catch (e: IllegalStateException) {
                "// ${e.message}\n"
            } catch (e: IllegalArgumentException) {
                "// ${e.message}\n"
            }
    }

    // ----- palette -----

    public fun openPalette(
        dropPoint: GraphPoint,
        portFilter: PortType? = null,
    ) {
        paletteDropPoint = dropPoint
        palettePortFilter = portFilter
        paletteOpen = true
        paletteQuery = ""
        paletteNavigator.onQueryChanged(paletteResults())
        bump()
    }

    public fun closePalette() {
        paletteOpen = false
        palettePortFilter = null
        bump()
    }

    public fun setPaletteQuery(query: String) {
        paletteQuery = query
        paletteNavigator.onQueryChanged(paletteResults())
        bump()
    }

    /** Highlighted palette row index (-1 when there are no results). */
    public fun paletteHighlightedIndex(): Int {
        paletteNavigator.setResults(paletteResults())
        return paletteNavigator.navigator.highlightedIndex
    }

    /**
     * Palette keyboard handling: arrows/PageUp/PageDown/Home/End move
     * the highlight, Tab jumps category, Enter drops the highlighted
     * node, Escape closes, F toggles the highlighted favourite.
     * Returns true when the key was consumed.
     */
    public fun handlePaletteKey(key: PaletteKey): Boolean {
        if (!paletteOpen) return false
        paletteNavigator.setResults(paletteResults())
        return when (key) {
            PaletteKey.ENTER -> {
                val kind = paletteNavigator.highlightedKind() ?: return true
                addNodeFromPalette(kind)
                true
            }
            PaletteKey.ESCAPE -> {
                closePalette()
                true
            }
            PaletteKey.TAB -> {
                paletteNavigator.jumpToNextCategory()
                bump()
                true
            }
            PaletteKey.FAVOURITE -> {
                val kind = paletteNavigator.highlightedKind() ?: return true
                usage.toggleFavourite(kind)
                bump()
                true
            }
            else -> {
                val consumed = paletteNavigator.navigator.handleKey(key)
                if (consumed) bump()
                consumed
            }
        }
    }

    /** Palette rows honouring search text and the wire-drag port filter. */
    public fun paletteResults(): List<dev.ma3d.editor.VisualNodeDescriptor> {
        val searched = usage.search(paletteQuery)
        val filter = palettePortFilter ?: return searched
        val compatible = VisualNodeCatalog.compatibleWith(filter, asInput = true).map { it.kind }.toSet()
        return searched.filter { it.kind in compatible }
    }

    /** Drops a node from the palette at the recorded drop point. */
    public fun addNodeFromPalette(kind: VisualNodeKind): String {
        val id = session.addNode(kind, paletteDropPoint.x, paletteDropPoint.y)
        usage.record(kind)
        paletteOpen = false
        palettePortFilter = null
        val title = VisualNodeCatalog.descriptor(kind).title
        bump(text("visual.added", mapOf("title" to title)))
        return id
    }

    public fun loadTemplate(templateId: String) {
        val template = VisualTemplates.byId(templateId) ?: return
        session.load(template.graph)
        frameAll(viewportWidth = 1200f, viewportHeight = 700f)
        bump(template.title)
    }

    // ----- selection & editing -----

    public fun clickNode(
        nodeId: String?,
        additive: Boolean,
    ) {
        when {
            nodeId == null && !additive -> session.clearSelection()
            nodeId != null && additive -> session.toggleSelect(nodeId)
            nodeId != null -> session.select(setOf(nodeId))
        }
        bump()
    }

    public fun marqueeSelect(
        rect: GraphRect,
        additive: Boolean,
    ) {
        val ids = VisualNodeGeometry.nodesIn(session.graph, rect).map { it.id }.toSet()
        session.select(ids, additive = additive)
        marquee = null
        bump()
    }

    public fun setMarquee(rect: GraphRect?) {
        marquee = rect
        bump()
    }

    public fun beginNodeDrag() {
        session.beginDrag()
    }

    public fun dragNodesBy(
        graphDx: Float,
        graphDy: Float,
    ) {
        session.dragSelectionBy(graphDx, graphDy, if (snapEnabled) snapGrid else 0f)
        bump()
    }

    public fun endNodeDrag() {
        session.endDrag()
        bump()
    }

    public fun deleteSelection() {
        val count = session.deleteSelection()
        if (count > 0) bump(text("visual.deleted", mapOf("count" to count)))
    }

    public fun duplicateSelection() {
        val pasted = session.duplicateSelection()
        if (pasted.isNotEmpty()) bump()
    }

    public fun copySelection() {
        session.copySelection()
        bump()
    }

    public fun paste() {
        if (session.paste().isNotEmpty()) bump()
    }

    public fun selectAll() {
        session.selectAll()
        bump()
    }

    public fun alignSelection(align: GraphAlign) {
        session.alignSelection(align)
        bump()
    }

    public fun autoLayout() {
        session.autoLayout()
        bump()
    }

    public fun setParam(
        nodeId: String,
        name: String,
        value: String,
    ) {
        val error = session.setParam(nodeId, name, value)
        bump(error)
    }

    public fun undo() {
        val label = session.undo()
        if (label != null) bump("Undo: $label")
    }

    public fun redo() {
        val label = session.redo()
        if (label != null) bump("Redo: $label")
    }

    /** History-panel jump: negative steps undo, positive redo. */
    public fun jumpHistory(steps: Int) {
        if (session.jumpHistory(steps) != 0) bump()
    }

    // ----- wires -----

    public fun beginWireDrag(
        nodeId: String,
        portName: String,
        isInput: Boolean,
        cursor: GraphPoint,
    ) {
        wireDrag = WireDrag(nodeId, portName, isInput, cursor)
        bump()
    }

    public fun updateWireDrag(cursor: GraphPoint) {
        wireDrag = wireDrag?.copy(cursor = cursor)
        bump()
    }

    /**
     * Completes a wire drag on [target] (null = empty canvas, which opens
     * the palette filtered to compatible nodes). Returns the verdict text.
     */
    public fun endWireDrag(target: dev.ma3d.editor.PortHit?): String {
        val drag = wireDrag ?: return statusMessage
        wireDrag = null
        if (target == null) {
            val source = session.graph.node(drag.fromNode)
            val portType =
                if (source == null) {
                    null
                } else {
                    val ports =
                        if (drag.fromIsInput) {
                            dev.ma3d.editor.VisualNodePorts
                                .inputs(source)
                        } else {
                            dev.ma3d.editor.VisualNodePorts
                                .outputs(source)
                        }
                    ports.firstOrNull { it.name == drag.fromPort }?.type
                }
            openPalette(drag.cursor, portType)
            return statusMessage
        }
        val verdict =
            if (drag.fromIsInput) {
                session.connect(target.nodeId, target.port.name, drag.fromNode, drag.fromPort)
            } else {
                session.connect(drag.fromNode, drag.fromPort, target.nodeId, target.port.name)
            }
        val message =
            when (verdict) {
                is ConnectVerdict.Allowed ->
                    text(
                        "visual.connected",
                        mapOf("from" to drag.fromNode, "to" to target.nodeId),
                    )
                is ConnectVerdict.Refused -> verdict.message
            }
        bump(message)
        return message
    }

    public fun cancelWireDrag() {
        wireDrag = null
        bump()
    }

    public fun deleteLink(link: VisualLink) {
        session.deleteLink(link)
        bump()
    }

    /** Nearest wire to a graph point within [threshold], for alt-click cut. */
    public fun linkNear(
        point: GraphPoint,
        threshold: Float = 10f,
    ): VisualLink? =
        session.graph.links
            .mapNotNull { link ->
                val curve =
                    dev.ma3d.editor.WireCurve
                        .of(session.graph, link) ?: return@mapNotNull null
                val distance = curve.distanceTo(point)
                if (distance <= threshold) link to distance else null
            }.minByOrNull { it.second }
            ?.first

    // ----- camera -----

    public fun panBy(
        screenDx: Float,
        screenDy: Float,
    ) {
        camera = camera.pannedBy(screenDx, screenDy)
        bump()
    }

    public fun zoomAt(
        factor: Float,
        screenFocus: GraphPoint,
        viewportWidth: Float,
        viewportHeight: Float,
    ) {
        camera = camera.zoomedAt(factor, screenFocus, viewportWidth, viewportHeight)
        bump()
    }

    public fun frameAll(
        viewportWidth: Float,
        viewportHeight: Float,
    ) {
        val bounds = VisualNodeGeometry.bounds(session.graph) ?: return
        camera = GraphCamera.framing(bounds, viewportWidth, viewportHeight)
        bump()
    }

    public fun frameSelection(
        viewportWidth: Float,
        viewportHeight: Float,
    ) {
        val nodes = session.graph.nodes.filter { it.id in session.selection }
        if (nodes.isEmpty()) {
            frameAll(viewportWidth, viewportHeight)
            return
        }
        val bounds =
            nodes.map { VisualNodeGeometry.rect(it) }.reduce { acc, next -> acc.union(next) }
        camera = GraphCamera.framing(bounds, viewportWidth, viewportHeight)
        bump()
    }

    /** Centres the camera on a node (minimap click, issue click, find). */
    public fun focusNode(nodeId: String) {
        val node = session.graph.node(nodeId) ?: return
        val rect = VisualNodeGeometry.rect(node)
        camera = camera.copy(centerX = rect.centerX, centerY = rect.centerY)
        session.select(setOf(nodeId))
        bump()
    }

    public fun findNodes(query: String): List<String> = VisualGraphTransforms.find(session.graph, query).map { it.id }

    // ----- preview / round-trip -----

    public fun togglePreview() {
        showPreview = !showPreview
        bump()
    }

    public fun toggleSnap() {
        snapEnabled = !snapEnabled
        bump()
    }

    /**
     * Parses edited Rotlang back into the graph (the round-trip promise):
     * hand-tweaked literals show up as nodes again. Returns error or null.
     */
    public fun applyRotlangText(text: String): String? =
        try {
            val parsed = VisualScriptParser.parse(text, graphName = session.graph.name)
            session.load(parsed)
            bump()
            null
        } catch (e: Exception) {
            bump(e.message ?: "Parse failed")
            e.message
        }

    // ----- play / profiler / inspector -----

    public fun togglePlay() {
        playSession.togglePlayPause()
        bump(
            if (playSession.isPlaying) {
                text("action.play")
            } else {
                text("play.paused", mapOf("frame" to playSession.frame))
            },
        )
    }

    public fun stepFrame() {
        // Timed for real: the profiler shows what a fixed step costs.
        profilerRecorder.measureFrame("play-step") {
            playSession.stepOnce()
            playSession.advance(0.0)
        }
        bump(text("play.stepped", mapOf("frame" to playSession.frame)))
    }

    /** Advances play by a wall-clock delta, timing the fixed steps. */
    public fun advancePlay(wallDeltaSeconds: Double): Int {
        if (!playSession.isPlaying) return 0
        var steps = 0
        profilerRecorder.measureFrame("play") {
            steps = playSession.advance(wallDeltaSeconds)
        }
        if (steps > 0) bump()
        return steps
    }

    public fun stopPlay() {
        playSession.stop()
        bump(text("action.stop"))
    }

    public fun setCurve(curve: InspectorCurve) {
        inspectorCurve = curve
        bump()
    }

    public fun setGradient(gradient: InspectorGradient) {
        inspectorGradient = gradient
        bump()
    }

    public fun setInspectorColor(color: Rgba) {
        inspectorColor = color
        bump()
    }

    public fun setInspectorRoughness(value: Float) {
        inspectorRoughness = value.coerceIn(0f, 1f)
        bump()
    }

    /** Forces recomposition after an external model change. */
    public fun refresh() {
        bump()
    }
}
