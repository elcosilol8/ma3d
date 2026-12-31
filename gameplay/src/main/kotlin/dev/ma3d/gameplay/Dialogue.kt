package dev.ma3d.gameplay

/**
 * Branching dialogue: nodes with lines, choices gated by conditions,
 * variable effects, and a runner that walks the graph.
 *
 * Conditions/effects operate on a simple variable store (string -> value)
 * shared with quests/flags. The runner is a pure state machine: present
 * line/choices, accept a choice index, advance. Deterministic and easily
 * unit-tested without any UI.
 */

public sealed interface DialogueCondition {
    public fun evaluate(variables: DialogueVariables): Boolean

    public data class FlagSet(
        public val key: String,
    ) : DialogueCondition {
        public override fun evaluate(variables: DialogueVariables): Boolean = variables.getBoolean(key)
    }

    public data class FlagUnset(
        public val key: String,
    ) : DialogueCondition {
        public override fun evaluate(variables: DialogueVariables): Boolean = !variables.getBoolean(key)
    }

    public data class IntAtLeast(
        public val key: String,
        public val threshold: Int,
    ) : DialogueCondition {
        public override fun evaluate(variables: DialogueVariables): Boolean = variables.getInt(key) >= threshold
    }

    public data class IntEquals(
        public val key: String,
        public val value: Int,
    ) : DialogueCondition {
        public override fun evaluate(variables: DialogueVariables): Boolean = variables.getInt(key) == value
    }

    public data class StringEquals(
        public val key: String,
        public val value: String,
    ) : DialogueCondition {
        public override fun evaluate(variables: DialogueVariables): Boolean = variables.getString(key) == value
    }

    public data class All(
        public val conditions: List<DialogueCondition>,
    ) : DialogueCondition {
        public override fun evaluate(variables: DialogueVariables): Boolean = conditions.all { it.evaluate(variables) }
    }

    public data class Any(
        public val conditions: List<DialogueCondition>,
    ) : DialogueCondition {
        public override fun evaluate(variables: DialogueVariables): Boolean = conditions.any { it.evaluate(variables) }
    }

    public data class Not(
        public val condition: DialogueCondition,
    ) : DialogueCondition {
        public override fun evaluate(variables: DialogueVariables): Boolean = !condition.evaluate(variables)
    }
}

public sealed interface DialogueEffect {
    public fun apply(variables: DialogueVariables)

    public data class SetFlag(
        public val key: String,
        public val value: Boolean = true,
    ) : DialogueEffect {
        public override fun apply(variables: DialogueVariables) {
            variables.setBoolean(key, value)
        }
    }

    public data class SetInt(
        public val key: String,
        public val value: Int,
    ) : DialogueEffect {
        public override fun apply(variables: DialogueVariables) {
            variables.setInt(key, value)
        }
    }

    public data class AddInt(
        public val key: String,
        public val delta: Int,
    ) : DialogueEffect {
        public override fun apply(variables: DialogueVariables) {
            variables.setInt(key, variables.getInt(key) + delta)
        }
    }

    public data class SetString(
        public val key: String,
        public val value: String,
    ) : DialogueEffect {
        public override fun apply(variables: DialogueVariables) {
            variables.setString(key, value)
        }
    }
}

public class DialogueVariables {
    private val booleans: MutableMap<String, Boolean> = mutableMapOf()
    private val ints: MutableMap<String, Int> = mutableMapOf()
    private val strings: MutableMap<String, String> = mutableMapOf()

    public fun getBoolean(key: String): Boolean = booleans[key] ?: false

    public fun setBoolean(
        key: String,
        value: Boolean,
    ) {
        booleans[key] = value
    }

    public fun getInt(key: String): Int = ints[key] ?: 0

    public fun setInt(
        key: String,
        value: Int,
    ) {
        ints[key] = value
    }

    public fun getString(key: String): String = strings[key] ?: ""

    public fun setString(
        key: String,
        value: String,
    ) {
        strings[key] = value
    }

    public fun snapshot(): Map<String, String> {
        val out = mutableMapOf<String, String>()
        for ((key, value) in booleans) out["b:$key"] = value.toString()
        for ((key, value) in ints) out["i:$key"] = value.toString()
        for ((key, value) in strings) out["s:$key"] = value
        return out
    }

    public fun restore(snapshot: Map<String, String>) {
        booleans.clear()
        ints.clear()
        strings.clear()
        for ((key, value) in snapshot) {
            when {
                key.startsWith("b:") -> booleans[key.drop(2)] = value.toBoolean()
                key.startsWith("i:") -> ints[key.drop(2)] = value.toInt()
                key.startsWith("s:") -> strings[key.drop(2)] = value
                else -> throw IllegalArgumentException("bad variable key: $key")
            }
        }
    }
}

public data class DialogueChoice(
    public val text: String,
    public val targetNodeId: String,
    public val condition: DialogueCondition? = null,
    public val effects: List<DialogueEffect> = emptyList(),
) {
    init {
        require(text.isNotBlank()) { "choice text must not be blank" }
        require(targetNodeId.isNotBlank()) { "choice target must not be blank" }
    }
}

public data class DialogueNode(
    public val id: String,
    public val speaker: String,
    public val text: String,
    public val choices: List<DialogueChoice> = emptyList(),
    /** When no choices: advance to this node, or end when null. */
    public val nextNodeId: String? = null,
    /** Effects applied when the node is entered. */
    public val effects: List<DialogueEffect> = emptyList(),
) {
    init {
        require(id.isNotBlank()) { "node id must not be blank" }
    }

    public val isTerminal: Boolean get() = choices.isEmpty() && nextNodeId == null
}

public class DialogueGraph(
    nodes: List<DialogueNode>,
    public val startNodeId: String,
) {
    private val nodeMap: Map<String, DialogueNode>

    init {
        require(nodes.isNotEmpty()) { "dialogue needs nodes" }
        require(nodes.map { it.id }.distinct().size == nodes.size) {
            "duplicate dialogue node ids"
        }
        nodeMap = nodes.associateBy { it.id }
        require(startNodeId in nodeMap) { "unknown start node: $startNodeId" }
        for (node in nodes) {
            for (choice in node.choices) {
                require(choice.targetNodeId in nodeMap) {
                    "choice in '${node.id}' targets unknown node '${choice.targetNodeId}'"
                }
            }
            if (node.nextNodeId != null) {
                require(node.nextNodeId in nodeMap) {
                    "node '${node.id}' advances to unknown node '${node.nextNodeId}'"
                }
            }
        }
    }

    public fun node(id: String): DialogueNode = nodeMap[id] ?: throw IllegalArgumentException("unknown dialogue node: $id")

    public fun nodeIds(): List<String> = nodeMap.keys.sorted()

    /** Nodes reachable from the start (dead-content detection for tools). */
    public fun reachableNodeIds(): Set<String> {
        val visited = mutableSetOf<String>()
        val stack = mutableListOf(startNodeId)
        while (stack.isNotEmpty()) {
            val id = stack.removeAt(stack.lastIndex)
            if (!visited.add(id)) continue
            val node = nodeMap.getValue(id)
            for (choice in node.choices) stack.add(choice.targetNodeId)
            node.nextNodeId?.let { stack.add(it) }
        }
        return visited
    }

    public fun unreachableNodeIds(): List<String> = nodeIds().filter { it !in reachableNodeIds() }
}

public class DialogueRunner(
    public val graph: DialogueGraph,
    public val variables: DialogueVariables = DialogueVariables(),
) {
    public var currentNodeId: String = graph.startNodeId
        private set

    public var isFinished: Boolean = false
        private set

    private val history: MutableList<String> = mutableListOf()

    init {
        enterNode(graph.startNodeId)
    }

    public fun currentNode(): DialogueNode = graph.node(currentNodeId)

    /** Visited node ids in order, including the current one. */
    public fun history(): List<String> = history.toList()

    /** Choices whose conditions currently pass, in declaration order. */
    public fun availableChoices(): List<DialogueChoice> =
        if (isFinished) {
            emptyList()
        } else {
            currentNode().choices.filter {
                it.condition?.evaluate(variables) ?: true
            }
        }

    /**
     * Advances a linear node (no choices). Returns false when finished or
     * when the node expects a choice.
     */
    public fun advance(): Boolean {
        if (isFinished) return false
        val node = currentNode()
        if (node.choices.isNotEmpty()) return false
        val next = node.nextNodeId
        if (next == null) {
            isFinished = true
            return true
        }
        enterNode(next)
        return true
    }

    /** Picks the [index]-th available choice. Returns false when invalid. */
    public fun choose(index: Int): Boolean {
        if (isFinished) return false
        val choices = availableChoices()
        if (index !in choices.indices) return false
        val choice = choices[index]
        for (effect in choice.effects) effect.apply(variables)
        enterNode(choice.targetNodeId)
        return true
    }

    /** Picks a choice by its text (test/script convenience). */
    public fun chooseByText(text: String): Boolean {
        val index = availableChoices().indexOfFirst { it.text == text }
        return if (index < 0) false else choose(index)
    }

    public fun restart() {
        isFinished = false
        history.clear()
        enterNode(graph.startNodeId)
    }

    private fun enterNode(nodeId: String) {
        currentNodeId = nodeId
        history.add(nodeId)
        val node = graph.node(nodeId)
        for (effect in node.effects) effect.apply(variables)
        if (node.isTerminal) {
            // Terminal nodes still display; finished flips on advance().
        }
    }

    /** Interpolates {key} placeholders in the current line from variables. */
    public fun renderedText(): String {
        var text = currentNode().text
        val snapshot = variables.snapshot()
        for ((key, value) in snapshot) {
            val name = key.drop(2)
            text = text.replace("{$name}", value)
        }
        return text
    }
}
