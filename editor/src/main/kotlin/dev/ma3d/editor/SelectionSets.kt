package dev.ma3d.editor

import dev.ma3d.core.SceneNode

/*
 * Selection depth for the editor: named selection sets, a back/forward
 * selection history, and structural selection operations (invert, grow,
 * shrink, select-by-pattern) over an [EditorSession].
 *
 * Sets store node IDENTITY, not names: renaming a node swaps its instance
 * (see EditorSession), and a set silently drops members that left the scene
 * instead of resurrecting a same-named stranger. That is the same contract
 * the session's own selection pruning uses, extended to saved sets.
 */

/** One named selection set: an ordered, identity-based node list. */
public class SelectionSet(
    public val name: String,
    nodes: List<SceneNode>,
) {
    private val mutableNodes: MutableList<SceneNode> = nodes.distinctByIdentity().toMutableList()

    init {
        require(name.isNotBlank()) { "selection set name must not be blank" }
    }

    /** Members in stored order (last one becomes primary when recalled). */
    public val nodes: List<SceneNode>
        get() = mutableNodes.toList()

    public val size: Int
        get() = mutableNodes.size

    /** True when [node] is a member (identity). */
    public fun contains(node: SceneNode): Boolean = mutableNodes.any { it === node }

    /** Adds [node] if absent; returns true when the set changed. */
    public fun add(node: SceneNode): Boolean {
        if (contains(node)) return false
        mutableNodes.add(node)
        return true
    }

    /** Removes [node]; returns true when the set changed. */
    public fun remove(node: SceneNode): Boolean = mutableNodes.removeAll { it === node }

    /** Drops members no longer in [session]'s scene; returns how many fell out. */
    public fun prune(session: EditorSession): Int {
        val before = mutableNodes.size
        mutableNodes.retainAll { session.containsNode(it) }
        return before - mutableNodes.size
    }

    /** Member names, for UI lists and console output. */
    public fun memberNames(): List<String> = mutableNodes.map { it.name }
}

internal fun List<SceneNode>.distinctByIdentity(): List<SceneNode> {
    val result = mutableListOf<SceneNode>()
    for (node in this) {
        if (result.none { it === node }) result.add(node)
    }
    return result
}

/**
 * Registry of named selection sets for one editing session, plus the
 * structural selection operations that do not need state. Sets survive
 * undo/redo (they prune lazily); they do not survive a scene swap unless
 * the caller clears them, which [pruneAll] + empty-set cleanup makes cheap.
 */
public class SelectionSets(
    private val session: EditorSession,
) {
    private val sets: MutableMap<String, SelectionSet> = linkedMapOf()

    /** Set names in creation order. */
    public fun names(): List<String> = sets.keys.toList()

    /** The set called [name], or null. Lookup is exact (names are user text). */
    public fun get(name: String): SelectionSet? = sets[name]

    public val size: Int
        get() = sets.size

    /**
     * Saves the current selection as [name], replacing any previous set of
     * that name. Returns the stored set, or null when nothing is selected
     * (an empty set is never stored; it would recall as a surprise clear).
     */
    public fun saveCurrent(name: String): SelectionSet? {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "selection set name must not be blank" }
        val selection = session.selection
        if (selection.isEmpty()) return null
        val set = SelectionSet(trimmed, selection)
        sets[trimmed] = set
        return set
    }

    /** Stores [nodes] as [name] (replacing); empty input removes the set. */
    public fun put(
        name: String,
        nodes: List<SceneNode>,
    ): SelectionSet? {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "selection set name must not be blank" }
        if (nodes.isEmpty()) {
            sets.remove(trimmed)
            return null
        }
        val set = SelectionSet(trimmed, nodes)
        sets[trimmed] = set
        return set
    }

    /** Deletes the set called [name]; true when one existed. */
    public fun delete(name: String): Boolean = sets.remove(name.trim()) != null

    /** Renames a set, keeping its position; false when missing or taken. */
    public fun rename(
        from: String,
        to: String,
    ): Boolean {
        val trimmedTo = to.trim()
        require(trimmedTo.isNotEmpty()) { "selection set name must not be blank" }
        val existing = sets[from.trim()] ?: return false
        if (trimmedTo in sets && trimmedTo != from.trim()) return false
        val rebuilt = linkedMapOf<String, SelectionSet>()
        for ((key, value) in sets) {
            if (key == from.trim()) {
                rebuilt[trimmedTo] = SelectionSet(trimmedTo, value.nodes)
            } else {
                rebuilt[key] = value
            }
        }
        sets.clear()
        sets.putAll(rebuilt)
        return true
    }

    /**
     * Recalls [name] as the session selection. Members that left the scene
     * are pruned first. With [additive] the set unions into the current
     * selection instead of replacing it. Returns how many nodes the set
     * contributed, or -1 when the set does not exist.
     */
    public fun recall(
        name: String,
        additive: Boolean = false,
    ): Int {
        val set = sets[name.trim()] ?: return -1
        set.prune(session)
        if (set.size == 0) {
            if (!additive) session.clearSelection()
            return 0
        }
        if (additive) {
            val merged = (session.selection + set.nodes).distinctByIdentity()
            session.selectNodes(merged)
        } else {
            session.selectNodes(set.nodes)
        }
        return set.size
    }

    /** Prunes every set against the scene; drops sets that became empty. */
    public fun pruneAll(): Int {
        var dropped = 0
        val iterator = sets.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            dropped += entry.value.prune(session)
            if (entry.value.size == 0) iterator.remove()
        }
        return dropped
    }

    /** Removes every set. */
    public fun clear() {
        sets.clear()
    }

    /** Human-readable summary lines (`name: 3 nodes (A, B, C)`), name-sorted. */
    public fun describe(): List<String> =
        sets.values
            .sortedBy { it.name.lowercase() }
            .map { set ->
                val members = set.memberNames().joinToString(", ")
                "${set.name}: ${set.size} node(s) ($members)"
            }

    // ----- structural operations (stateless over the session) -----

    /** Selects every node that is not currently selected (root excluded). */
    public fun invertSelection(): Int {
        val selected = session.selection
        val inverted =
            session
                .hierarchy()
                .map { it.node }
                .filter { node -> node !== session.scene.root && selected.none { it === node } }
        session.selectNodes(inverted)
        return inverted.size
    }

    /**
     * Grows the selection by one structural ring: parents and children of
     * every selected node join (root never joins). Returns the new size.
     */
    public fun growSelection(): Int {
        val grown = session.selection.toMutableList()
        for (node in session.selection) {
            val parent = node.parent
            if (parent != null && parent !== session.scene.root && grown.none { it === parent }) {
                grown.add(parent)
            }
            for (child in node.children) {
                if (grown.none { it === child }) grown.add(child)
            }
        }
        session.selectNodes(grown)
        return grown.size
    }

    /**
     * Shrinks the selection to nodes whose parent is also selected (the
     * inverse ring of [growSelection]); leaves keep the selection from
     * collapsing to nothing when no parent chain is selected.
     */
    public fun shrinkSelection(): Int {
        val selected = session.selection
        if (selected.size <= 1) return selected.size
        val kept =
            selected.filter { node ->
                val parent = node.parent
                parent != null && selected.any { it === parent }
            }
        if (kept.isEmpty()) return selected.size
        session.selectNodes(kept)
        return kept.size
    }

    /** Selects the parents of the current selection (root excluded). */
    public fun selectParents(): Int {
        val parents =
            session.selection
                .mapNotNull { it.parent }
                .filter { it !== session.scene.root }
                .distinctByIdentity()
        if (parents.isNotEmpty()) session.selectNodes(parents)
        return parents.size
    }

    /** Selects every descendant of the current selection (not the nodes). */
    public fun selectDescendants(): Int {
        val descendants = mutableListOf<SceneNode>()
        for (node in session.selection) {
            node.walk { candidate, depth ->
                if (depth > 0 && descendants.none { it === candidate }) {
                    descendants.add(candidate)
                }
            }
        }
        if (descendants.isNotEmpty()) session.selectNodes(descendants)
        return descendants.size
    }

    /** Selects the siblings of the primary selection, itself included. */
    public fun selectSiblings(): Int {
        val primary = session.primarySelection ?: return 0
        val parent = primary.parent ?: return 0
        session.selectNodes(parent.children)
        return parent.children.size
    }

    /**
     * Selects nodes whose name matches [pattern]: `*` and `?` wildcards,
     * case-insensitive, whole-name match (so `crate*` finds `Crate_A` but
     * not `BigCrate`). With [additive] matches union into the selection.
     * Returns the match count; zero matches leave the selection untouched
     * unless [additive] is false and [clearOnEmpty] is true.
     */
    public fun selectByNamePattern(
        pattern: String,
        additive: Boolean = false,
        clearOnEmpty: Boolean = false,
    ): Int {
        val regex = wildcardRegex(pattern)
        val matches =
            session
                .hierarchy()
                .map { it.node }
                .filter { node -> node !== session.scene.root && regex.matches(node.name) }
        when {
            matches.isNotEmpty() && additive ->
                session.selectNodes((session.selection + matches).distinctByIdentity())
            matches.isNotEmpty() -> session.selectNodes(matches)
            clearOnEmpty && !additive -> session.clearSelection()
        }
        return matches.size
    }

    /**
     * Selects nodes sharing the primary selection's name stem: the name
     * with any trailing `_12` / ` (3)` / `12` suffix stripped (`Crate_A`
     * keeps its stem, `Barrel_2` matches `Barrel`). The "select similar"
     * staple for duplicated props.
     */
    public fun selectSimilar(): Int {
        val primary = session.primarySelection ?: return 0
        val stem = nameStem(primary.name)
        val matches =
            session
                .hierarchy()
                .map { it.node }
                .filter { node -> node !== session.scene.root && nameStem(node.name) == stem }
        if (matches.isNotEmpty()) session.selectNodes(matches)
        return matches.size
    }

    /** Selects every leaf node (no children) outside the root. */
    public fun selectLeaves(): Int {
        val leaves =
            session
                .hierarchy()
                .map { it.node }
                .filter { node -> node !== session.scene.root && node.children.isEmpty() }
        session.selectNodes(leaves)
        return leaves.size
    }

    /** Selects nodes at exactly [depth] in the hierarchy (root is 0). */
    public fun selectAtDepth(depth: Int): Int {
        require(depth >= 0) { "depth must be >= 0" }
        val matches =
            session
                .hierarchy()
                .filter { it.depth == depth && it.node !== session.scene.root }
                .map { it.node }
        if (matches.isNotEmpty()) session.selectNodes(matches)
        return matches.size
    }

    public companion object {
        /** Name with numeric/`_n`/` (n)` suffixes stripped, lowercased. */
        public fun nameStem(name: String): String {
            var stem = name.trim().lowercase()
            stem = stem.replace(Regex("""\s*\(\d+\)$"""), "")
            stem = stem.replace(Regex("""[_-]?\d+$"""), "")
            return stem
        }

        /** Compiles a `*`/`?` wildcard pattern to a case-insensitive regex. */
        public fun wildcardRegex(pattern: String): Regex {
            val builder = StringBuilder()
            for (char in pattern.trim()) {
                when (char) {
                    '*' -> builder.append(".*")
                    '?' -> builder.append('.')
                    else -> builder.append(Regex.escape(char.toString()))
                }
            }
            return Regex(builder.toString(), RegexOption.IGNORE_CASE)
        }
    }
}

/**
 * Back/forward history of selections (Alt+Left / Alt+Right in the GUI).
 * Recording the same selection twice in a row is a no-op, recording after
 * going back truncates the forward branch, and recalling prunes nodes that
 * left the scene. Capacity-bounded so a long session cannot grow it forever.
 */
public class SelectionHistory(
    private val session: EditorSession,
    public val capacity: Int = 64,
) {
    private val entries: MutableList<List<SceneNode>> = mutableListOf()
    private var cursor: Int = -1

    init {
        require(capacity >= 2) { "selection history capacity must be >= 2" }
    }

    public val size: Int
        get() = entries.size

    public val canGoBack: Boolean
        get() = cursor > 0

    public val canGoForward: Boolean
        get() = cursor in 0 until entries.lastIndex

    /** Records the session's current selection (call after selection edits). */
    public fun record() {
        val current = session.selection
        if (cursor >= 0 && sameSelection(entries[cursor], current)) return
        while (entries.size > cursor + 1) {
            entries.removeAt(entries.lastIndex)
        }
        entries.add(current)
        cursor = entries.lastIndex
        while (entries.size > capacity) {
            entries.removeAt(0)
            cursor--
        }
    }

    /** Steps back one selection; returns its size, or -1 at the start. */
    public fun back(): Int {
        if (!canGoBack) return -1
        cursor--
        return applyCurrent()
    }

    /** Steps forward one selection; returns its size, or -1 at the end. */
    public fun forward(): Int {
        if (!canGoForward) return -1
        cursor++
        return applyCurrent()
    }

    /** The selection at the cursor without applying it (for UI labels). */
    public fun currentNames(): List<String> = if (cursor in entries.indices) entries[cursor].map { it.name } else emptyList()

    /** Drops all history. */
    public fun clear() {
        entries.clear()
        cursor = -1
    }

    private fun applyCurrent(): Int {
        val alive = entries[cursor].filter { session.containsNode(it) }
        entries[cursor] = alive
        session.selectNodes(alive)
        return alive.size
    }

    private fun sameSelection(
        a: List<SceneNode>,
        b: List<SceneNode>,
    ): Boolean {
        if (a.size != b.size) return false
        return a.indices.all { index -> a[index] === b[index] }
    }
}
