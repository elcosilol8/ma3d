package dev.ma3d.editor.gui

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/*
 * Editor preferences + workspace persistence.
 *
 * Layout already serialised (GuiDockLayout.serialize); what was missing is
 * everything around it: user preferences (grid/labels/snap/camera speed/
 * render scale/frame budget/…), camera bookmarks, recent scenes, and a
 * versioned on-disk format that survives upgrades. The format is a plain
 * `key=value` text file with a version header: diffable, hand-editable,
 * and parseable without a JSON library. Unknown keys are preserved on
 * round-trip (forward compatibility), invalid values fall back to
 * defaults with a warning list instead of crashing the editor on startup,
 * and writes are atomic (temp file + move) so a crash mid-save cannot
 * truncate the user's workspace.
 */

/** User preferences for the editor window. */
public data class EditorPreferences(
    public val showGrid: Boolean = true,
    public val showLabels: Boolean = true,
    public val snapEnabled: Boolean = false,
    public val snapStep: Float = 0.25f,
    public val angleSnapDegrees: Float = 15f,
    public val orbitDegreesPerPixel: Float = 0.35f,
    public val panSpeed: Float = 1f,
    public val dollySpeed: Float = 1f,
    public val flySpeed: Float = 6f,
    public val invertOrbitY: Boolean = false,
    public val renderScale: Float = 1f,
    public val targetFps: Double = 60.0,
    public val showFrameStats: Boolean = true,
    public val showGizmos: Boolean = true,
    public val marqueeDirectionSensitive: Boolean = true,
    public val consoleHistoryCapacity: Int = 200,
    public val autosaveLayout: Boolean = true,
) {
    init {
        require(snapStep > 0f) { "snapStep must be positive" }
        require(angleSnapDegrees > 0f) { "angleSnapDegrees must be positive" }
        require(orbitDegreesPerPixel > 0f) { "orbit speed must be positive" }
        require(renderScale in 0.25f..2f) { "renderScale must be in 0.25..2" }
        require(targetFps in 10.0..360.0) { "targetFps must be in 10..360" }
        require(consoleHistoryCapacity >= 1) { "history capacity must be >= 1" }
    }

    /** Frame budget implied by [targetFps], in milliseconds. */
    public val frameBudgetMillis: Double
        get() = 1000.0 / targetFps

    /**
     * Sets one preference by its persisted key name (console `set`).
     * Returns the updated preferences, or null for an unknown key.
     * Throws [IllegalArgumentException] for a malformed value.
     */
    public fun withKey(
        key: String,
        value: String,
    ): EditorPreferences? =
        when (key.lowercase()) {
            "showgrid" -> copy(showGrid = parseBoolean(key, value))
            "showlabels" -> copy(showLabels = parseBoolean(key, value))
            "snap" -> copy(snapEnabled = parseBoolean(key, value))
            "snapstep" -> copy(snapStep = parseFloat(key, value))
            "anglesnap" -> copy(angleSnapDegrees = parseFloat(key, value))
            "orbitspeed" -> copy(orbitDegreesPerPixel = parseFloat(key, value))
            "panspeed" -> copy(panSpeed = parseFloat(key, value))
            "dollyspeed" -> copy(dollySpeed = parseFloat(key, value))
            "flyspeed" -> copy(flySpeed = parseFloat(key, value))
            "invertorbity" -> copy(invertOrbitY = parseBoolean(key, value))
            "renderscale" -> copy(renderScale = parseFloat(key, value))
            "targetfps" -> copy(targetFps = parseDouble(key, value))
            "framestats" -> copy(showFrameStats = parseBoolean(key, value))
            "gizmos" -> copy(showGizmos = parseBoolean(key, value))
            "marqueedirection" -> copy(marqueeDirectionSensitive = parseBoolean(key, value))
            "historycapacity" -> copy(consoleHistoryCapacity = parseInt(key, value))
            "autosavelayout" -> copy(autosaveLayout = parseBoolean(key, value))
            else -> null
        }

    /** Current value of a persisted key as text, or null when unknown. */
    public fun valueOf(key: String): String? =
        when (key.lowercase()) {
            "showgrid" -> showGrid.toString()
            "showlabels" -> showLabels.toString()
            "snap" -> snapEnabled.toString()
            "snapstep" -> snapStep.toString()
            "anglesnap" -> angleSnapDegrees.toString()
            "orbitspeed" -> orbitDegreesPerPixel.toString()
            "panspeed" -> panSpeed.toString()
            "dollyspeed" -> dollySpeed.toString()
            "flyspeed" -> flySpeed.toString()
            "invertorbity" -> invertOrbitY.toString()
            "renderscale" -> renderScale.toString()
            "targetfps" -> targetFps.toString()
            "framestats" -> showFrameStats.toString()
            "gizmos" -> showGizmos.toString()
            "marqueedirection" -> marqueeDirectionSensitive.toString()
            "historycapacity" -> consoleHistoryCapacity.toString()
            "autosavelayout" -> autosaveLayout.toString()
            else -> null
        }

    public companion object {
        /** All persisted preference keys, sorted (console completion). */
        public val KEYS: List<String> =
            listOf(
                "anglesnap",
                "autosavelayout",
                "dollyspeed",
                "flyspeed",
                "framestats",
                "gizmos",
                "historycapacity",
                "invertorbity",
                "marqueedirection",
                "orbitspeed",
                "panspeed",
                "renderscale",
                "showgrid",
                "showlabels",
                "snap",
                "snapstep",
                "targetfps",
            )

        private fun parseBoolean(
            key: String,
            value: String,
        ): Boolean =
            when (value.lowercase()) {
                "true", "1", "on", "yes" -> true
                "false", "0", "off", "no" -> false
                else -> throw IllegalArgumentException("$key expects true/false, got '$value'")
            }

        private fun parseFloat(
            key: String,
            value: String,
        ): Float =
            value.toFloatOrNull()
                ?: throw IllegalArgumentException("$key expects a number, got '$value'")

        private fun parseDouble(
            key: String,
            value: String,
        ): Double =
            value.toDoubleOrNull()
                ?: throw IllegalArgumentException("$key expects a number, got '$value'")

        private fun parseInt(
            key: String,
            value: String,
        ): Int =
            value.toIntOrNull()
                ?: throw IllegalArgumentException("$key expects an integer, got '$value'")
    }
}

/** A saved camera bookmark (Ctrl+1..9 store, 1..9 recall). */
public data class CameraBookmark(
    public val slot: Int,
    public val camera: OrbitCamera,
    public val label: String = "",
) {
    init {
        require(slot in 1..9) { "bookmark slot must be in 1..9" }
    }

    /** Serialised form: `tx,ty,tz,yaw,pitch,distance,fov`. */
    public fun serialize(): String {
        val target = camera.target
        return listOf(
            target.x,
            target.y,
            target.z,
            camera.yawDegrees,
            camera.pitchDegrees,
            camera.distance,
            camera.fovDegrees,
        ).joinToString(",") { formatFloat(it) }
    }

    public companion object {
        /** Parses [serialize] output; null when malformed. */
        public fun parse(
            slot: Int,
            text: String,
        ): CameraBookmark? {
            val parts = text.split(',').map { it.trim().toFloatOrNull() }
            if (parts.size != 7 || parts.any { it == null }) return null
            val values = parts.filterNotNull()
            return try {
                CameraBookmark(
                    slot = slot,
                    camera =
                        OrbitCamera(
                            target = dev.ma3d.math.Vec3(values[0], values[1], values[2]),
                            yawDegrees = values[3],
                            pitchDegrees = values[4],
                            distance = values[5],
                            fovDegrees = values[6],
                        ),
                )
            } catch (e: IllegalArgumentException) {
                null
            }
        }
    }
}

/**
 * Everything that persists between editor sessions: preferences, dock
 * layout text, camera, bookmarks, recent scene files, console history.
 * Unknown keys from newer versions ride along in [extraKeys].
 */
public data class EditorWorkspace(
    public val preferences: EditorPreferences = EditorPreferences(),
    public val layoutText: String? = null,
    public val camera: OrbitCamera? = null,
    public val bookmarks: Map<Int, CameraBookmark> = emptyMap(),
    public val recentScenes: List<String> = emptyList(),
    public val consoleHistory: List<String> = emptyList(),
    public val extraKeys: Map<String, String> = emptyMap(),
) {
    /** Adds [path] to recents (front, de-duplicated, capped). */
    public fun withRecentScene(
        path: String,
        cap: Int = MAX_RECENT_SCENES,
    ): EditorWorkspace {
        val updated = (listOf(path) + recentScenes.filter { it != path }).take(cap)
        return copy(recentScenes = updated)
    }

    public companion object {
        public const val MAX_RECENT_SCENES: Int = 12
        public const val FORMAT_VERSION: Int = 1
    }
}

/** Result of parsing a workspace file: value plus non-fatal warnings. */
public data class WorkspaceParseResult(
    public val workspace: EditorWorkspace,
    public val warnings: List<String>,
)

/**
 * Versioned `key=value` persistence for [EditorWorkspace]. Parsing never
 * throws on bad values: each problem becomes a warning and the default
 * wins, so a hand-edited or future-version file still opens the editor.
 */
public object WorkspaceStore {
    private const val HEADER: String = "# ma3d editor workspace"

    /** Serialises [workspace] deterministically (sorted keys per section). */
    public fun serialize(workspace: EditorWorkspace): String {
        val builder = StringBuilder()
        builder.append(HEADER).append('\n')
        builder.append("version=").append(EditorWorkspace.FORMAT_VERSION).append('\n')
        val prefs = workspace.preferences
        for (key in EditorPreferences.KEYS) {
            builder.append("pref.").append(key).append('=')
            builder.append(prefs.valueOf(key)).append('\n')
        }
        workspace.layoutText?.let { layout ->
            builder.append("layout=").append(layout).append('\n')
        }
        workspace.camera?.let { camera ->
            builder.append("camera=")
            builder.append(CameraBookmark(1, camera).serialize()).append('\n')
        }
        for ((slot, bookmark) in workspace.bookmarks.entries.sortedBy { it.key }) {
            builder.append("bookmark.").append(slot).append('=')
            builder.append(bookmark.serialize()).append('\n')
            if (bookmark.label.isNotEmpty()) {
                builder.append("bookmark.").append(slot).append(".label=")
                builder.append(escape(bookmark.label)).append('\n')
            }
        }
        workspace.recentScenes.forEachIndexed { index, path ->
            builder.append("recent.").append(index).append('=')
            builder.append(escape(path)).append('\n')
        }
        workspace.consoleHistory.forEachIndexed { index, line ->
            builder.append("history.").append(index).append('=')
            builder.append(escape(line)).append('\n')
        }
        for ((key, value) in workspace.extraKeys.entries.sortedBy { it.key }) {
            builder
                .append(key)
                .append('=')
                .append(escape(value))
                .append('\n')
        }
        return builder.toString()
    }

    /** Parses workspace [text]; bad lines become warnings, never throws. */
    public fun parse(text: String): WorkspaceParseResult {
        val warnings = mutableListOf<String>()
        var preferences = EditorPreferences()
        var layoutText: String? = null
        var camera: OrbitCamera? = null
        val bookmarks = mutableMapOf<Int, CameraBookmark>()
        val bookmarkLabels = mutableMapOf<Int, String>()
        val recents = sortedMapOf<Int, String>()
        val history = sortedMapOf<Int, String>()
        val extra = mutableMapOf<String, String>()
        for ((lineNumber, raw) in text.lines().withIndex()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val separator = line.indexOf('=')
            if (separator <= 0) {
                warnings += "line ${lineNumber + 1}: ignored malformed line '$line'"
                continue
            }
            val key = line.substring(0, separator).trim()
            val value = line.substring(separator + 1).trim()
            when {
                key == "version" -> {
                    val version = value.toIntOrNull()
                    if (version == null || version > EditorWorkspace.FORMAT_VERSION) {
                        warnings +=
                            "workspace version '$value' is newer than supported " +
                            "${EditorWorkspace.FORMAT_VERSION}; unknown keys preserved"
                    }
                }
                key.startsWith("pref.") -> {
                    val prefKey = key.removePrefix("pref.")
                    try {
                        val updated = preferences.withKey(prefKey, value)
                        if (updated == null) {
                            extra[key] = unescape(value)
                        } else {
                            preferences = updated
                        }
                    } catch (e: IllegalArgumentException) {
                        warnings += "line ${lineNumber + 1}: ${e.message} (default kept)"
                    }
                }
                key == "layout" -> layoutText = value
                key == "camera" -> {
                    val parsed = CameraBookmark.parse(1, value)
                    if (parsed == null) {
                        warnings += "line ${lineNumber + 1}: ignored malformed camera"
                    } else {
                        camera = parsed.camera
                    }
                }
                key.startsWith("bookmark.") ->
                    parseBookmarkLine(key, value, lineNumber + 1, bookmarks, bookmarkLabels, warnings)
                key.startsWith("recent.") -> {
                    val index = key.removePrefix("recent.").toIntOrNull()
                    if (index != null) recents[index] = unescape(value)
                }
                key.startsWith("history.") -> {
                    val index = key.removePrefix("history.").toIntOrNull()
                    if (index != null) history[index] = unescape(value)
                }
                else -> extra[key] = unescape(value)
            }
        }
        for ((slot, label) in bookmarkLabels) {
            bookmarks[slot]?.let { bookmark ->
                bookmarks[slot] = bookmark.copy(label = label)
            }
        }
        return WorkspaceParseResult(
            workspace =
                EditorWorkspace(
                    preferences = preferences,
                    layoutText = layoutText,
                    camera = camera,
                    bookmarks = bookmarks,
                    recentScenes = recents.values.toList(),
                    consoleHistory = history.values.toList(),
                    extraKeys = extra,
                ),
            warnings = warnings,
        )
    }

    private fun parseBookmarkLine(
        key: String,
        value: String,
        lineNumber: Int,
        bookmarks: MutableMap<Int, CameraBookmark>,
        bookmarkLabels: MutableMap<Int, String>,
        warnings: MutableList<String>,
    ) {
        val rest = key.removePrefix("bookmark.")
        val slot = rest.substringBefore('.').toIntOrNull()
        when {
            slot == null || slot !in 1..9 ->
                warnings += "line $lineNumber: ignored bad bookmark key '$key'"
            rest.endsWith(".label") -> bookmarkLabels[slot] = unescape(value)
            else -> {
                val parsed = CameraBookmark.parse(slot, value)
                if (parsed == null) {
                    warnings += "line $lineNumber: ignored malformed bookmark $slot"
                } else {
                    bookmarks[slot] = parsed
                }
            }
        }
    }

    /** Saves [workspace] to [file] atomically (temp sibling + move). */
    public fun saveToFile(
        workspace: EditorWorkspace,
        file: Path,
    ) {
        val absolute = file.toAbsolutePath()
        val parent = absolute.parent
        if (parent != null) Files.createDirectories(parent)
        val temp = absolute.resolveSibling(absolute.fileName.toString() + ".tmp")
        Files.writeString(temp, serialize(workspace), StandardCharsets.UTF_8)
        try {
            Files.move(
                temp,
                absolute,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /**
     * Loads a workspace from [file]. A missing file yields defaults with
     * no warnings (first run); unreadable content yields defaults plus a
     * warning instead of failing startup.
     */
    public fun loadFromFile(file: Path): WorkspaceParseResult {
        if (!Files.exists(file)) {
            return WorkspaceParseResult(EditorWorkspace(), emptyList())
        }
        return try {
            parse(Files.readString(file, StandardCharsets.UTF_8))
        } catch (e: java.io.IOException) {
            WorkspaceParseResult(
                EditorWorkspace(),
                listOf("could not read workspace $file: ${e.message}"),
            )
        }
    }

    /** Default workspace file under the user's home (`~/.ma3d/editor.workspace`). */
    public fun defaultFile(): Path = Path.of(System.getProperty("user.home"), ".ma3d", "editor.workspace")

    private fun escape(value: String): String =
        value
            .replace("\\", "\\\\")
            .replace("\n", "\\n")
            .replace("\r", "\\r")

    private fun unescape(value: String): String {
        val builder = StringBuilder()
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (char == '\\' && index + 1 < value.length) {
                when (value[index + 1]) {
                    'n' -> builder.append('\n')
                    'r' -> builder.append('\r')
                    '\\' -> builder.append('\\')
                    else -> builder.append(value[index + 1])
                }
                index += 2
            } else {
                builder.append(char)
                index++
            }
        }
        return builder.toString()
    }
}
