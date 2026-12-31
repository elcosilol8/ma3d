package dev.ma3d.editor

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/** What happened to a [ScriptDocument]. */
public enum class ScriptChangeKind {
    Edited,
    Saved,
    Loaded,
}

/**
 * Hot-reload notification. [changeCount] is the document's content revision after
 * the change: it increments on every effective edit and on load, never on save,
 * so a watcher can compare revisions to decide whether to recompile.
 */
public data class ScriptChange(
    public val path: String,
    public val kind: ScriptChangeKind,
    public val changeCount: Int,
    public val isDirty: Boolean,
)

/**
 * One script asset open for editing: raw text (the file content is the script,
 * e.g. a `.rot` source), a dirty flag, a monotonic change counter and change
 * listeners for hot reload. The editor module does not depend on the assets
 * module, so identity here is the logical [path] string; mapping it to an
 * `AssetId` belongs to the lane that wires editor and assets together.
 *
 * Listeners run after the document state is already updated, in registration
 * order; a throwing listener propagates to the caller and stops later listeners.
 */
public class ScriptDocument(
    path: String,
    initialText: String = "",
) {
    public val path: String =
        path.trim().also {
            require(it.isNotEmpty()) { "Script path must not be blank" }
        }

    public var text: String = initialText
        private set

    public var isDirty: Boolean = false
        private set

    /** Content revision: +1 per effective edit and per load. Starts at 0. */
    public var changeCount: Int = 0
        private set

    private val listeners: MutableList<(ScriptChange) -> Unit> = mutableListOf()

    /** Replaces the text. Returns false (and fires nothing) if unchanged. */
    public fun edit(newText: String): Boolean {
        if (newText == text) return false
        text = newText
        isDirty = true
        changeCount++
        notify(ScriptChangeKind.Edited)
        return true
    }

    /** Marks the current text as persisted without touching the file system. */
    public fun markSaved() {
        if (!isDirty) return
        isDirty = false
        notify(ScriptChangeKind.Saved)
    }

    /** Replaces the text with freshly loaded content; always counts as a change. */
    public fun loadText(newText: String) {
        text = newText
        isDirty = false
        changeCount++
        notify(ScriptChangeKind.Loaded)
    }

    /** Writes the raw text as UTF-8 to [file], creating parent directories. */
    public fun saveToFile(file: Path) {
        val parent = file.toAbsolutePath().parent
        if (parent != null) {
            Files.createDirectories(parent)
        }
        Files.writeString(file, text, StandardCharsets.UTF_8)
        markSaved()
    }

    /** Reads UTF-8 text from [file] as a load (dirty cleared, revision bumped). */
    public fun loadFromFile(file: Path) {
        loadText(Files.readString(file, StandardCharsets.UTF_8))
    }

    /** Saves to [path] interpreted as a file system path. */
    public fun save() {
        saveToFile(Path.of(path))
    }

    /** Loads from [path] interpreted as a file system path. */
    public fun load() {
        loadFromFile(Path.of(path))
    }

    public fun addChangeListener(listener: (ScriptChange) -> Unit) {
        listeners.add(listener)
    }

    public fun removeChangeListener(listener: (ScriptChange) -> Unit): Boolean = listeners.remove(listener)

    private fun notify(kind: ScriptChangeKind) {
        if (listeners.isEmpty()) return
        val change = ScriptChange(path, kind, changeCount, isDirty)
        for (listener in listeners.toList()) {
            listener(change)
        }
    }
}
