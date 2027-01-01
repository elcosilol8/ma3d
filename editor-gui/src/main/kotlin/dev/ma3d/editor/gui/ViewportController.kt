package dev.ma3d.editor.gui

import dev.ma3d.core.SceneNode
import dev.ma3d.editor.GizmoAxis
import dev.ma3d.editor.GizmoMode
import dev.ma3d.editor.MultiTransform
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs

/*
 * Viewport input controller: the gesture state machine between raw pointer
 * events and editor operations, plus the frame bridge that feeds the
 * embedded renderer.
 *
 * Gesture map (left button unless noted):
 * - click node            select (Ctrl toggles, Shift adds)
 * - click empty           clear selection (Ctrl/Shift keep it)
 * - drag gizmo handle     transform selection (one undo step on release)
 * - drag selected node    transform selection via centre handle
 * - drag empty            orbit (Shift: pan, Alt: orbit even over nodes)
 * - Ctrl+drag             marquee selection (Shift adds to selection)
 * - middle drag           pan; right drag: orbit
 * - wheel                 dolly (Ctrl+wheel: FOV)
 *
 * The controller is deliberately Compose-free: the panel translates
 * pointer events into these calls, tests drive it directly, and every
 * mutation lands in EditorGuiState/session so undo/redo just works.
 */

/** Pointer buttons the viewport distinguishes. */
public enum class ViewportButton {
    PRIMARY,
    MIDDLE,
    SECONDARY,
}

/** Modifier snapshot for one pointer/key event. */
public data class ViewportModifiers(
    public val ctrl: Boolean = false,
    public val shift: Boolean = false,
    public val alt: Boolean = false,
)

/** What the controller is currently doing (for cursor/overlay feedback). */
public enum class ViewportGesture {
    IDLE,
    MAYBE_CLICK,
    ORBIT,
    PAN,
    GIZMO_DRAG,
    MARQUEE,
}

/**
 * Frame bridge owned by the editor state: holds the active frame source
 * (software fallback until the integrator connects the GPU renderer), the
 * latest-frame mailbox, and the request builder. Rendering is synchronous
 * and demand-driven: the panel asks for a frame when size/camera/scene
 * changed, which keeps captures deterministic and idle CPU at zero.
 */
public class ViewportBridge(
    initialSource: ViewportFrameSource = SoftwareFrameSource(),
) {
    /** Active frame source. Swapping resets the mailbox. */
    public var source: ViewportFrameSource = initialSource
        private set

    /** Latest-frame mailbox + frame-time history. */
    public val mailbox: FrameMailbox = FrameMailbox()

    /** Last render failure, if any (source threw); cleared on success. */
    public var lastError: String? = null
        private set

    private var lastRequestKey: String? = null

    /** Connects a new frame source (e.g. the GPU renderer adapter). */
    public fun connectSource(newSource: ViewportFrameSource) {
        if (newSource === source) return
        source.close()
        source = newSource
        mailbox.reset()
        lastRequestKey = null
        lastError = null
    }

    /**
     * Renders a frame if anything relevant changed since the last one
     * (size, camera, scene revision, selection, grid, play state).
     * Returns true when a new frame was produced. Failures are captured
     * into [lastError] and reported as false — a broken GPU source must
     * not take the editor down; the last good frame stays up.
     */
    public fun renderIfNeeded(
        state: EditorGuiState,
        widthDp: Float,
        heightDp: Float,
        densityScale: Float,
    ): Boolean {
        val prefs = state.preferences
        val physical =
            ViewportSizing.physicalSize(widthDp, heightDp, densityScale, prefs.renderScale)
        val key = requestKey(state, physical)
        if (key == lastRequestKey && mailbox.latest != null) return false
        val requestId = mailbox.beginRequest(physical.widthPx, physical.heightPx)
        val request =
            ViewportFrameRequest(
                requestId = requestId,
                sceneRevision = state.revision,
                camera = state.camera,
                widthPx = physical.widthPx,
                heightPx = physical.heightPx,
                densityScale = physical.effectiveScale,
                nodes = frameNodeBoxes(state.session.scene.root, state.selection()),
                showGrid = state.showGrid,
                playing = state.session.playState == dev.ma3d.editor.PlayState.Playing,
            )
        return try {
            val frame = source.render(request)
            val accepted = mailbox.offer(frame)
            if (accepted) {
                lastRequestKey = key
                lastError = null
                state.recordViewportFrame(
                    renderMillis = frame.stats.renderMillis,
                    drawCalls = frame.stats.drawCalls,
                    triangles = frame.stats.triangles,
                )
            }
            accepted
        } catch (e: RuntimeException) {
            lastError = "${source.name}: ${e.message}"
            false
        }
    }

    /** Forces the next [renderIfNeeded] to render even if nothing changed. */
    public fun invalidate() {
        lastRequestKey = null
    }

    private fun requestKey(
        state: EditorGuiState,
        physical: ViewportSizing.PhysicalSize,
    ): String {
        val camera = state.camera
        return buildString {
            append(physical.widthPx).append('x').append(physical.heightPx)
            append('|').append(state.revision)
            append('|').append(camera.target)
            append('|').append(camera.yawDegrees)
            append('|').append(camera.pitchDegrees)
            append('|').append(camera.distance)
            append('|').append(camera.fovDegrees)
            append('|').append(state.showGrid)
            append('|').append(state.session.playState)
            append('|').append(source.name)
        }
    }
}

/**
 * Gesture state machine for one viewport. One instance per editor window,
 * owned by [EditorGuiState]; the panel forwards pointer events with the
 * viewport's current pixel size.
 */
public class ViewportController(
    private val state: EditorGuiState,
) {
    /** Current gesture. */
    public var gesture: ViewportGesture = ViewportGesture.IDLE
        private set

    /** Gizmo handle under the pointer (hover) or being dragged. */
    public var activeHandle: GizmoHandle = GizmoHandle.NONE
        private set

    /** Node under the pointer (hover highlight), if any. */
    public var hoverNode: SceneNode? = null
        private set

    /** Live marquee rectangle while marquee-dragging. */
    public var marquee: ScreenRect? = null
        private set

    /** Live gizmo delta while dragging (overlay readout + preview). */
    public var dragDelta: Vec3? = null
        private set

    private var startX: Float = 0f
    private var startY: Float = 0f
    private var lastX: Float = 0f
    private var lastY: Float = 0f
    private var moved: Boolean = false
    private var downModifiers: ViewportModifiers = ViewportModifiers()
    private var downHit: PickHit? = null
    private var dragSession: GizmoDragSession? = null
    private var dragNodes: List<SceneNode> = emptyList()
    private var dragStartTransforms: List<Transform> = emptyList()
    private var dragPivot: Vec3 = Vec3.ZERO
    private var orbitVelocityYaw: Float = 0f
    private var orbitVelocityPitch: Float = 0f

    /** Camera bookmarks by slot (1..9). */
    public val bookmarks: MutableMap<Int, CameraBookmark> = mutableMapOf()

    // ----- pointer -----

    /**
     * Pointer pressed at ([x], [y]) in a [width]x[height] viewport.
     * Decides the gesture from what is under the pointer.
     */
    public fun onPointerDown(
        x: Float,
        y: Float,
        button: ViewportButton,
        modifiers: ViewportModifiers,
        width: Float,
        height: Float,
    ) {
        startX = x
        startY = y
        lastX = x
        lastY = y
        moved = false
        downModifiers = modifiers
        dragDelta = null
        marquee = null
        orbitVelocityYaw = 0f
        orbitVelocityPitch = 0f
        val projector = Projector(state.camera, width, height)
        val ray = projector.rayThrough(x, y)
        downHit = ScenePicker.pick(state.session.scene.root, ray)
        gesture =
            when {
                button == ViewportButton.MIDDLE -> ViewportGesture.PAN
                button == ViewportButton.SECONDARY -> ViewportGesture.ORBIT
                modifiers.alt -> ViewportGesture.ORBIT
                modifiers.ctrl || modifiers.shift -> ViewportGesture.MAYBE_CLICK
                else -> {
                    val handle = pickGizmoHandle(projector, x, y)
                    when {
                        handle != GizmoHandle.NONE -> {
                            beginGizmoDrag(handle, ray)
                            ViewportGesture.GIZMO_DRAG
                        }
                        downHit != null && state.isSelected(downHit!!.node) -> {
                            beginGizmoDrag(GizmoHandle.CENTER, ray)
                            ViewportGesture.GIZMO_DRAG
                        }
                        else -> ViewportGesture.MAYBE_CLICK
                    }
                }
            }
        if (gesture == ViewportGesture.GIZMO_DRAG) {
            state.refresh()
        }
    }

    /** Pointer moved to ([x], [y]); applies the active gesture. */
    public fun onPointerMove(
        x: Float,
        y: Float,
        width: Float,
        height: Float,
    ) {
        if (gesture == ViewportGesture.IDLE) {
            updateHover(x, y, width, height)
            return
        }
        val deltaX = x - lastX
        val deltaY = y - lastY
        lastX = x
        lastY = y
        if (abs(x - startX) + abs(y - startY) > CLICK_THRESHOLD_PX) {
            moved = true
        }
        if (!moved) return
        val prefs = state.preferences
        when (gesture) {
            ViewportGesture.MAYBE_CLICK -> {
                gesture =
                    when {
                        downModifiers.ctrl -> ViewportGesture.MARQUEE
                        downModifiers.shift -> ViewportGesture.PAN
                        else -> ViewportGesture.ORBIT
                    }
                onPointerMove(x, y, width, height)
            }
            ViewportGesture.ORBIT -> {
                val invert = if (prefs.invertOrbitY) -1f else 1f
                val yawDelta = -deltaX * prefs.orbitDegreesPerPixel
                val pitchDelta = deltaY * prefs.orbitDegreesPerPixel * invert
                orbitVelocityYaw = yawDelta
                orbitVelocityPitch = pitchDelta
                state.setCamera(state.camera.orbit(yawDelta, pitchDelta))
            }
            ViewportGesture.PAN -> {
                val projector = Projector(state.camera, width, height)
                val scale = projector.worldPerPixel(state.camera.distance) * prefs.panSpeed
                state.setCamera(state.camera.pan(-deltaX * scale, deltaY * scale))
            }
            ViewportGesture.GIZMO_DRAG -> {
                val session = dragSession ?: return
                val projector = Projector(state.camera, width, height)
                dragDelta = session.deltaFor(projector.rayThrough(x, y))
                state.refresh()
            }
            ViewportGesture.MARQUEE -> {
                marquee = ScreenRect(startX, startY, x, y)
                state.refresh()
            }
            ViewportGesture.IDLE -> Unit
        }
    }

    /**
     * Pointer released at ([x], [y]). Commits clicks, gizmo drags (one
     * undo step) and marquee selections. Returns a short description of
     * what happened, for the status bar / tests.
     */
    public fun onPointerUp(
        x: Float,
        y: Float,
        width: Float,
        height: Float,
    ): String {
        val finished = gesture
        gesture = ViewportGesture.IDLE
        val result =
            when (finished) {
                ViewportGesture.MAYBE_CLICK -> finishClick()
                ViewportGesture.GIZMO_DRAG -> finishGizmoDrag(x, y, width, height)
                ViewportGesture.MARQUEE -> finishMarquee(width, height)
                ViewportGesture.ORBIT -> "orbit"
                ViewportGesture.PAN -> "pan"
                ViewportGesture.IDLE -> "idle"
            }
        marquee = null
        dragDelta = null
        dragSession = null
        activeHandle = GizmoHandle.NONE
        state.refresh()
        return result
    }

    /** Wheel scroll: dolly, or FOV with Ctrl. [deltaY] > 0 = scroll down. */
    public fun onWheel(
        deltaY: Float,
        modifiers: ViewportModifiers,
    ) {
        if (deltaY == 0f) return
        val prefs = state.preferences
        if (modifiers.ctrl) {
            val fov = (state.camera.fovDegrees + deltaY * 2f).coerceIn(10f, 120f)
            state.setCamera(state.camera.copy(fovDegrees = fov))
        } else {
            val factor = if (deltaY > 0f) 1.12f else 0.89f
            val adjusted = 1f + (factor - 1f) * prefs.dollySpeed
            state.setCamera(state.camera.dolly(adjusted))
        }
    }

    /** Hover tracking when no gesture is active. */
    public fun updateHover(
        x: Float,
        y: Float,
        width: Float,
        height: Float,
    ) {
        val projector = Projector(state.camera, width, height)
        val handle = pickGizmoHandle(projector, x, y)
        val node =
            if (handle == GizmoHandle.NONE) {
                ScenePicker.pick(state.session.scene.root, projector.rayThrough(x, y))?.node
            } else {
                null
            }
        if (handle != activeHandle || node !== hoverNode) {
            activeHandle = handle
            hoverNode = node
            state.refresh()
        }
    }

    // ----- camera keys / presets / bookmarks -----

    /**
     * Camera keyboard control. Returns true when [key] was consumed:
     * WASD/QE fly, arrows orbit, +/- dolly, Home reset, 1..9 bookmarks
     * (Ctrl stores). Tool/selection keys stay with the action system.
     */
    public fun onCameraKey(
        key: String,
        modifiers: ViewportModifiers,
    ): Boolean {
        val camera = state.camera
        val digit = key.toIntOrNull()
        if (digit != null && digit in 1..9) {
            return bookmarkKey(digit, modifiers)
        }
        if (modifiers.alt && key.startsWith("arrow")) {
            val yaw =
                when (key) {
                    "arrowleft" -> -5f
                    "arrowright" -> 5f
                    else -> 0f
                }
            val pitch =
                when (key) {
                    "arrowup" -> 5f
                    "arrowdown" -> -5f
                    else -> 0f
                }
            state.setCamera(camera.orbit(yaw, pitch))
            return true
        }
        when (key) {
            "+", "=" -> state.setCamera(camera.dolly(0.85f))
            "-" -> state.setCamera(camera.dolly(1.18f))
            "home" -> state.setCamera(OrbitCamera())
            else -> return flyMove(key, modifiers)
        }
        return true
    }

    private fun bookmarkKey(
        digit: Int,
        modifiers: ViewportModifiers,
    ): Boolean {
        if (modifiers.ctrl) {
            bookmarks[digit] = CameraBookmark(digit, state.camera)
            state.console.info("Camera bookmark $digit stored")
            state.refresh()
            return true
        }
        val bookmark = bookmarks[digit] ?: return false
        state.setCamera(bookmark.camera)
        return true
    }

    private fun flyMove(
        key: String,
        modifiers: ViewportModifiers,
    ): Boolean {
        val camera = state.camera
        val basis = camera.basis()
        val step = state.preferences.flySpeed * 0.25f * (if (modifiers.shift) 3f else 1f)
        val move =
            when (key) {
                "w" -> basis.forward * step
                "s" -> basis.forward * -step
                "a" -> basis.right * -step
                "d" -> basis.right * step
                "e", "pageup" -> Vec3.UP * step
                "q", "pagedown" -> Vec3.UP * -step
                else -> return false
            }
        state.setCamera(camera.copy(target = camera.target + move))
        return true
    }

    /** Axis-aligned preset views (front/back/left/right/top/bottom). */
    public fun presetView(name: String): Boolean {
        val camera = state.camera
        val preset =
            when (name.lowercase()) {
                "front" -> camera.copy(yawDegrees = 0f, pitchDegrees = 0f)
                "back" -> camera.copy(yawDegrees = 180f, pitchDegrees = 0f)
                "left" -> camera.copy(yawDegrees = -90f, pitchDegrees = 0f)
                "right" -> camera.copy(yawDegrees = 90f, pitchDegrees = 0f)
                "top" -> camera.copy(yawDegrees = 0f, pitchDegrees = 89f)
                "bottom" -> camera.copy(yawDegrees = 0f, pitchDegrees = -89f)
                "perspective", "iso" -> camera.copy(yawDegrees = -38f, pitchDegrees = 26f)
                else -> return false
            }
        state.setCamera(preset)
        return true
    }

    /**
     * Orbit inertia tick: after a fast orbit drag, the camera keeps
     * gliding with decay. Call once per frame with elapsed seconds;
     * returns true while still gliding.
     */
    public fun tickInertia(elapsedSeconds: Float): Boolean {
        if (gesture != ViewportGesture.IDLE) return false
        if (abs(orbitVelocityYaw) < 0.01f && abs(orbitVelocityPitch) < 0.01f) {
            orbitVelocityYaw = 0f
            orbitVelocityPitch = 0f
            return false
        }
        val frames = (elapsedSeconds * 60f).coerceIn(0.1f, 4f)
        state.setCamera(
            state.camera.orbit(orbitVelocityYaw * frames, orbitVelocityPitch * frames),
        )
        val decay = 0.88f
        orbitVelocityYaw *= decay
        orbitVelocityPitch *= decay
        return true
    }

    /** Gizmo rig for the current selection, or null when nothing to drag. */
    public fun gizmoRig(): GizmoRig? {
        val selected = MultiTransform.targets(state.session)
        if (selected.isEmpty() || !state.preferences.showGizmos) return null
        return GizmoRig(selectionCentroid(selected), state.tool())
    }

    /** Preview offset for the selection while gizmo-dragging (translate). */
    public fun previewOffset(): Vec3? {
        if (gesture != ViewportGesture.GIZMO_DRAG) return null
        if (state.tool() != GizmoMode.TRANSLATE) return null
        return dragDelta
    }

    // ----- internals -----

    private fun pickGizmoHandle(
        projector: Projector,
        x: Float,
        y: Float,
    ): GizmoHandle {
        val rig = gizmoRig() ?: return GizmoHandle.NONE
        return rig.pickHandle(projector, x, y)
    }

    private fun beginGizmoDrag(
        handle: GizmoHandle,
        ray: ViewportRay,
    ) {
        val rig = gizmoRig() ?: return
        activeHandle = handle
        dragNodes = MultiTransform.targets(state.session)
        dragStartTransforms = snapshotTransforms(dragNodes)
        dragPivot = rig.centre
        dragSession =
            GizmoDragSession(rig, handle, ray, state.camera.basis().forward)
    }

    private fun finishClick(): String {
        val hit = downHit
        return when {
            hit == null -> {
                if (!downModifiers.ctrl && !downModifiers.shift) {
                    state.clearSelection()
                    "clear-selection"
                } else {
                    "keep-selection"
                }
            }
            downModifiers.ctrl -> {
                state.toggleNode(hit.node)
                "toggle:${hit.node.name}"
            }
            downModifiers.shift -> {
                state.selectNode(hit.node, additive = true)
                "add:${hit.node.name}"
            }
            else -> {
                state.selectNode(hit.node)
                "select:${hit.node.name}"
            }
        }
    }

    private fun finishGizmoDrag(
        x: Float,
        y: Float,
        width: Float,
        height: Float,
    ): String {
        val session = dragSession ?: return "gizmo-cancelled"
        if (!moved) {
            // Click on a handle/node without dragging: treat as click pick
            // when the press landed on a node, else nothing.
            val hit = downHit
            if (hit != null && !state.isSelected(hit.node)) {
                state.selectNode(hit.node, additive = downModifiers.shift)
                return "select:${hit.node.name}"
            }
            return "gizmo-click"
        }
        val projector = Projector(state.camera, width, height)
        val delta = session.deltaFor(projector.rayThrough(x, y))
        val applied =
            state.applyGizmoDragSelection(
                nodes = dragNodes,
                startTransforms = dragStartTransforms,
                axis = activeHandle.axis,
                delta = delta,
                pivotWorld = dragPivot,
            )
        return if (applied > 0) "gizmo-drag:$applied" else "gizmo-noop"
    }

    private fun finishMarquee(
        width: Float,
        height: Float,
    ): String {
        val rect = marquee ?: return "marquee-empty"
        if (!rect.isMarquee) {
            // Ctrl+click without a drag toggles the node under the pointer.
            val hit = downHit
            return if (hit != null) {
                state.toggleNode(hit.node)
                "toggle:${hit.node.name}"
            } else {
                "marquee-empty"
            }
        }
        val projector = Projector(state.camera, width, height)
        val picked =
            MarqueeSelection.select(
                root = state.session.scene.root,
                projector = projector,
                rect = rect,
                directionSensitive = state.preferences.marqueeDirectionSensitive,
            )
        state.selectNodesUi(picked, additive = downModifiers.shift)
        return "marquee:${picked.size}"
    }

    private companion object {
        const val CLICK_THRESHOLD_PX: Float = 4f
    }
}

/** Axis of a gizmo handle for MultiTransform (re-exported for panels). */
public fun GizmoHandle.toAxis(): GizmoAxis = axis
