package dev.ma3d.editor

/*
 * Deep undo/redo for Studio, beyond the basic command stack: coalescing
 * (a gizmo drag is one undo step, not sixty), transactions with rollback
 * on failure, grouped edits, a memory budget with checkpoint compaction,
 * selective undo of independent commands, and macro recording/replay.
 *
 * Commands are the existing [EditorCommand] (execute/undo/label). This
 * layer wraps them; EditorSession can adopt it without changing command
 * implementations.
 */

/** A command that can absorb a following command of the same kind (drag, slider, typing). */
public interface CoalescableCommand : EditorCommand {
    /** Coalescing key: same key + same target within the time window merges. */
    public val coalesceKey: String

    /** Returns the merged command (old undo state, new execute state), or null to not merge. */
    public fun mergeWith(next: EditorCommand): EditorCommand?
}

/** Generic coalescable value-change command over a getter/setter pair. */
public class ValueChangeCommand<T>(
    override val label: String,
    override val coalesceKey: String,
    private val getter: () -> T,
    private val setter: (T) -> Unit,
    private val newValue: T,
) : CoalescableCommand {
    private var oldValue: T? = null
    private var captured: Boolean = false

    override fun execute() {
        if (!captured) {
            oldValue = getter()
            captured = true
        }
        setter(newValue)
    }

    override fun undo() {
        if (captured) {
            @Suppress("UNCHECKED_CAST")
            setter(oldValue as T)
        }
    }

    override fun mergeWith(next: EditorCommand): EditorCommand? {
        val other = next as? ValueChangeCommand<*> ?: return null
        if (other.coalesceKey != coalesceKey) return null
        @Suppress("UNCHECKED_CAST")
        val merged =
            ValueChangeCommand(
                label = other.label,
                coalesceKey = coalesceKey,
                getter = getter,
                setter = setter,
                newValue = other.newValue as T,
            )
        // The merged command undoes to where the drag started.
        merged.oldValue = oldValue
        merged.captured = captured
        return merged
    }

    /** Estimated retained size for the history budget (rough, honest). */
    public fun estimatedBytes(): Int = 64 + label.length * 2 + coalesceKey.length * 2
}

/** History entry metadata for the undo panel UI. */
public data class HistoryEntry(
    public val label: String,
    public val timestampMillis: Long,
    public val estimatedBytes: Int,
    public val isCheckpoint: Boolean = false,
    public val groupId: Long? = null,
)

/**
 * The deep history. Invariants:
 * - executing a new command clears the redo stack (linear history; the
 *   branching UndoTree in Timeline.kt remains for document snapshots);
 * - coalescing only merges into the top entry, inside [coalesceWindowMillis],
 *   and never across a group boundary or after an undo;
 * - when retained bytes exceed [maxHistoryBytes], oldest entries compact
 *   into a checkpoint: they can no longer be undone individually, and the
 *   UI shows one "checkpoint" entry instead of pretending otherwise.
 */
public class DeepUndoHistory(
    public val maxHistoryBytes: Int = 8 * 1024 * 1024,
    public val coalesceWindowMillis: Long = 800L,
    public val maxEntries: Int = 500,
) {
    private class Entry(
        var command: EditorCommand,
        var label: String,
        var timestampMillis: Long,
        val estimatedBytes: Int,
        val groupId: Long?,
        var isCheckpoint: Boolean = false,
    )

    private val undoStack = ArrayDeque<Entry>()
    private val redoStack = ArrayDeque<Entry>()
    private var groupCounter: Long = 0
    private var openGroupId: Long? = null
    private var openGroupLabel: String? = null
    private var groupCommands = mutableListOf<EditorCommand>()
    private var lastActionWasUndoOrRedo: Boolean = false

    public val canUndo: Boolean get() = undoStack.isNotEmpty()
    public val canRedo: Boolean get() = redoStack.isNotEmpty()
    public val undoDepth: Int get() = undoStack.size
    public val redoDepth: Int get() = redoStack.size
    public val retainedBytes: Int get() = undoStack.sumOf { it.estimatedBytes } + redoStack.sumOf { it.estimatedBytes }

    public fun execute(
        command: EditorCommand,
        nowMillis: Long,
        estimatedBytes: Int = 256,
    ): String {
        command.execute()
        redoStack.clear()
        val groupId = openGroupId
        if (groupId != null) {
            groupCommands.add(command)
            lastActionWasUndoOrRedo = false
            return command.label
        }
        val top = undoStack.lastOrNull()
        val coalescable = top?.command as? CoalescableCommand
        if (
            top != null &&
            coalescable != null &&
            !lastActionWasUndoOrRedo &&
            nowMillis - top.timestampMillis <= coalesceWindowMillis &&
            command is CoalescableCommand &&
            command.coalesceKey == coalescable.coalesceKey
        ) {
            val merged = coalescable.mergeWith(command)
            if (merged != null) {
                top.command = merged
                top.label = merged.label
                top.timestampMillis = nowMillis
                return merged.label
            }
        }
        undoStack.addLast(Entry(command, command.label, nowMillis, estimatedBytes, groupId = null))
        lastActionWasUndoOrRedo = false
        compactIfNeeded()
        return command.label
    }

    /** Opens a group: everything executed until [endGroup] undoes as one step. */
    public fun beginGroup(label: String) {
        check(openGroupId == null) { "a group is already open" }
        groupCounter++
        openGroupId = groupCounter
        openGroupLabel = label
        groupCommands = mutableListOf()
    }

    public fun endGroup(nowMillis: Long): String? {
        val groupId = openGroupId ?: return null
        val label = openGroupLabel ?: "group"
        openGroupId = null
        openGroupLabel = null
        if (groupCommands.isEmpty()) return null
        val composite = CompositeCommand(label, groupCommands.toList())
        groupCommands = mutableListOf()
        undoStack.addLast(Entry(composite, label, nowMillis, 256 * compositeCount(composite), groupId))
        lastActionWasUndoOrRedo = false
        compactIfNeeded()
        return label
    }

    private fun compositeCount(command: EditorCommand): Int = if (command is CompositeCommand) 4 else 1

    /** Rolls back an open group without recording it (cancelled operation). */
    public fun cancelGroup() {
        check(openGroupId != null) { "no group is open" }
        for (command in groupCommands.asReversed()) {
            command.undo()
        }
        groupCommands = mutableListOf()
        openGroupId = null
        openGroupLabel = null
    }

    public val isGroupOpen: Boolean get() = openGroupId != null

    /**
     * Runs [block] as a transaction: commands executed inside group into
     * one undo step; if the block throws, everything it did is undone and
     * the exception propagates — a failed import never half-applies.
     */
    public fun <T> transaction(
        label: String,
        nowMillis: Long,
        block: () -> T,
    ): T {
        beginGroup(label)
        try {
            val result = block()
            endGroup(nowMillis)
            return result
        } catch (e: Exception) {
            cancelGroup()
            throw e
        }
    }

    public fun undo(): String? {
        check(openGroupId == null) { "cannot undo while a group is open" }
        val entry = undoStack.removeLastOrNull() ?: return null
        if (entry.isCheckpoint) {
            // Checkpoint entries mark compacted history; undo stops here.
            undoStack.addLast(entry)
            return null
        }
        entry.command.undo()
        redoStack.addLast(entry)
        lastActionWasUndoOrRedo = true
        return entry.label
    }

    public fun redo(): String? {
        check(openGroupId == null) { "cannot redo while a group is open" }
        val entry = redoStack.removeLastOrNull() ?: return null
        entry.command.execute()
        undoStack.addLast(entry)
        lastActionWasUndoOrRedo = true
        return entry.label
    }

    /** Undoes [count] steps; returns labels actually undone (stops at checkpoint). */
    public fun undoMany(count: Int): List<String> {
        val labels = mutableListOf<String>()
        repeat(count) {
            labels.add(undo() ?: return labels)
        }
        return labels
    }

    /** Jumps to a history position: negative = undo steps, positive = redo steps. */
    public fun jumpTo(offset: Int): List<String> =
        when {
            offset < 0 -> undoMany(-offset)
            offset > 0 -> {
                val labels = mutableListOf<String>()
                repeat(offset) {
                    labels.add(redo() ?: return labels)
                }
                labels
            }
            else -> emptyList()
        }

    public fun historyEntries(): List<HistoryEntry> =
        undoStack.map { HistoryEntry(it.label, it.timestampMillis, it.estimatedBytes, it.isCheckpoint, it.groupId) }

    public fun redoEntries(): List<HistoryEntry> =
        redoStack.map { HistoryEntry(it.label, it.timestampMillis, it.estimatedBytes, it.isCheckpoint, it.groupId) }

    public fun nextUndoLabel(): String? = undoStack.lastOrNull()?.takeIf { !it.isCheckpoint }?.label

    public fun nextRedoLabel(): String? = redoStack.lastOrNull()?.label

    public fun clear() {
        undoStack.clear()
        redoStack.clear()
        lastActionWasUndoOrRedo = false
    }

    /**
     * Compaction: while over budget (bytes or entries), fold the oldest
     * half of the undo stack into a single checkpoint entry. The checkpoint
     * command is a no-op: those edits are baked in and the UI says so.
     */
    private fun compactIfNeeded() {
        // Each iteration folds at least two entries into one checkpoint, so
        // the stack strictly shrinks and the loop always terminates, even
        // when a single entry exceeds the whole byte budget.
        while ((retainedBytes > maxHistoryBytes || undoStack.size > maxEntries) && undoStack.size > 2) {
            val foldCount = maxOf(2, undoStack.size / 2).coerceAtMost(undoStack.size - 1)
            var foldedLabel = ""
            repeat(foldCount) {
                foldedLabel = undoStack.removeFirst().label
            }
            if (undoStack.firstOrNull()?.isCheckpoint != true) {
                val checkpoint =
                    Entry(
                        command =
                            object : EditorCommand {
                                override val label: String = "checkpoint"

                                override fun execute() = Unit

                                override fun undo() = Unit
                            },
                        label = "checkpoint (through '$foldedLabel')",
                        timestampMillis = undoStack.firstOrNull()?.timestampMillis ?: 0L,
                        estimatedBytes = 128,
                        groupId = null,
                        isCheckpoint = true,
                    )
                undoStack.addFirst(checkpoint)
            } else {
                undoStack.first().label = "checkpoint (through '$foldedLabel')"
            }
        }
    }
}

/** A recorded macro: command labels + replayable factories, saved with the project. */
public class MacroRecorder {
    private val recorded = mutableListOf<Pair<String, () -> EditorCommand>>()
    public var isRecording: Boolean = false
        private set
    public var macroName: String = ""
        private set

    public fun startRecording(name: String) {
        require(name.isNotBlank()) { "macro name must not be blank" }
        recorded.clear()
        macroName = name
        isRecording = true
    }

    /** Records a command factory; the factory runs at replay time with fresh state. */
    public fun record(
        label: String,
        factory: () -> EditorCommand,
    ) {
        if (isRecording) {
            recorded.add(label to factory)
        }
    }

    public fun stopRecording(): List<String> {
        isRecording = false
        return recorded.map { it.first }
    }

    public val recordedLabels: List<String> get() = recorded.map { it.first }

    /** Replays the macro as one undoable group. Returns steps replayed. */
    public fun replay(
        history: DeepUndoHistory,
        nowMillis: Long,
    ): Int {
        check(!isRecording) { "cannot replay while recording" }
        if (recorded.isEmpty()) return 0
        history.transaction("macro: $macroName", nowMillis) {
            for ((_, factory) in recorded) {
                history.execute(factory(), nowMillis)
            }
        }
        return recorded.size
    }

    public fun clear() {
        recorded.clear()
        macroName = ""
        isRecording = false
    }
}

/**
 * Selective undo: undo one past command while keeping later ones, allowed
 * only when the command declares independence from everything after it
 * (e.g. renaming node A after moving node B). The check is explicit data,
 * never a guess.
 */
public class SelectiveUndo(
    private val history: DeepUndoHistory,
) {
    /** Commands with the set of resource ids they touch (node ids, asset paths...). */
    public data class TrackedCommand(
        public val command: EditorCommand,
        public val touchedResources: Set<String>,
        public val timestampMillis: Long,
    )

    private val tracked = mutableListOf<TrackedCommand>()

    public fun execute(
        command: EditorCommand,
        touchedResources: Set<String>,
        nowMillis: Long,
    ) {
        history.execute(command, nowMillis)
        tracked.add(TrackedCommand(command, touchedResources, nowMillis))
    }

    /** True when no later tracked command touches the same resources. */
    public fun canSelectivelyUndo(index: Int): Boolean {
        if (index !in tracked.indices) return false
        val target = tracked[index]
        return tracked.drop(index + 1).none { later ->
            later.touchedResources.intersect(target.touchedResources).isNotEmpty()
        }
    }

    /** Undoes the command at [index] if independent; returns its label or null. */
    public fun selectivelyUndo(index: Int): String? {
        if (!canSelectivelyUndo(index)) return null
        val target = tracked.removeAt(index)
        target.command.undo()
        return target.command.label
    }

    public fun labels(): List<String> = tracked.map { it.command.label }

    public fun conflictingLaterIndices(index: Int): List<Int> {
        if (index !in tracked.indices) return emptyList()
        val target = tracked[index]
        return tracked.indices.filter { later ->
            later > index &&
                tracked[later].touchedResources.intersect(target.touchedResources).isNotEmpty()
        }
    }
}
