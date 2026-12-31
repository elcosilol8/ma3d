package dev.ma3d.gameplay

/**
 * Composite quest objectives on top of the flat [QuestLog]: objective trees
 * with AND/OR/NOT/sequence combinators, counters, timers, fail conditions,
 * optional bonus objectives, branching outcomes and a deterministic event
 * journal. A quest is a tree; game events tick leaves; the tree state is a
 * pure function of leaf states, so save/load is just the leaf counters.
 */

public enum class ObjectiveState { PENDING, ACTIVE, COMPLETED, FAILED }

/** Events the game feeds into quest trees. */
public sealed interface CompositeQuestEvent {
    public data class Killed(
        public val enemyKind: String,
        public val count: Int = 1,
    ) : CompositeQuestEvent

    public data class Collected(
        public val itemId: String,
        public val count: Int = 1,
    ) : CompositeQuestEvent

    public data class Reached(
        public val locationId: String,
    ) : CompositeQuestEvent

    public data class TalkedTo(
        public val npcId: String,
    ) : CompositeQuestEvent

    public data class FlagSet(
        public val flag: String,
        public val value: Boolean = true,
    ) : CompositeQuestEvent

    public data class Custom(
        public val kind: String,
        public val amount: Int = 1,
    ) : CompositeQuestEvent
}

/** One node of an objective tree. Leaves match events; combinators fold. */
public sealed interface ObjectiveNode {
    public val id: String
    public val label: String
    public val optional: Boolean
}

public data class KillObjective(
    override val id: String,
    override val label: String,
    public val enemyKind: String,
    public val required: Int = 1,
    override val optional: Boolean = false,
) : ObjectiveNode {
    init {
        require(required > 0) { "required kills must be > 0" }
    }
}

public data class CollectObjective(
    override val id: String,
    override val label: String,
    public val itemId: String,
    public val required: Int = 1,
    override val optional: Boolean = false,
) : ObjectiveNode {
    init {
        require(required > 0) { "required items must be > 0" }
    }
}

public data class ReachObjective(
    override val id: String,
    override val label: String,
    public val locationId: String,
    override val optional: Boolean = false,
) : ObjectiveNode

public data class TalkObjective(
    override val id: String,
    override val label: String,
    public val npcId: String,
    override val optional: Boolean = false,
) : ObjectiveNode

public data class FlagObjective(
    override val id: String,
    override val label: String,
    public val flag: String,
    public val expected: Boolean = true,
    override val optional: Boolean = false,
) : ObjectiveNode

public data class CustomObjective(
    override val id: String,
    override val label: String,
    public val kind: String,
    public val required: Int = 1,
    override val optional: Boolean = false,
) : ObjectiveNode {
    init {
        require(required > 0) { "required amount must be > 0" }
    }
}

/** All children must complete (optional children never block). */
public data class AllOfObjective(
    override val id: String,
    override val label: String,
    public val children: List<ObjectiveNode>,
    override val optional: Boolean = false,
) : ObjectiveNode {
    init {
        require(children.isNotEmpty()) { "AllOf needs children" }
    }
}

/** Any one child completing completes the group; the rest become moot. */
public data class AnyOfObjective(
    override val id: String,
    override val label: String,
    public val children: List<ObjectiveNode>,
    override val optional: Boolean = false,
) : ObjectiveNode {
    init {
        require(children.isNotEmpty()) { "AnyOf needs children" }
    }
}

/** Children must complete in order; later leaves ignore events until active. */
public data class SequenceObjective(
    override val id: String,
    override val label: String,
    public val children: List<ObjectiveNode>,
    override val optional: Boolean = false,
) : ObjectiveNode {
    init {
        require(children.isNotEmpty()) { "Sequence needs children" }
    }
}

/** Completes while the child has NOT completed; fails if the child completes. */
public data class NotObjective(
    override val id: String,
    override val label: String,
    public val child: ObjectiveNode,
    override val optional: Boolean = false,
) : ObjectiveNode

/** At least [required] of the children must complete. */
public data class AtLeastObjective(
    override val id: String,
    override val label: String,
    public val required: Int,
    public val children: List<ObjectiveNode>,
    override val optional: Boolean = false,
) : ObjectiveNode {
    init {
        require(required in 1..children.size) { "required $required outside 1..${children.size}" }
    }
}

public fun ObjectiveNode.children(): List<ObjectiveNode> =
    when (this) {
        is AllOfObjective -> children
        is AnyOfObjective -> children
        is SequenceObjective -> children
        is AtLeastObjective -> children
        is NotObjective -> listOf(child)
        else -> emptyList()
    }

public fun ObjectiveNode.isLeaf(): Boolean = children().isEmpty()

/** All leaves in deterministic depth-first order. */
public fun ObjectiveNode.leaves(): List<ObjectiveNode> = if (isLeaf()) listOf(this) else children().flatMap { it.leaves() }

public fun ObjectiveNode.findById(id: String): ObjectiveNode? {
    if (this.id == id) return this
    for (child in children()) {
        child.findById(id)?.let { return it }
    }
    return null
}

/** Validates unique ids across the whole tree; returns problems found. */
public fun ObjectiveNode.validateTree(): List<String> {
    val problems = mutableListOf<String>()
    val seen = mutableSetOf<String>()

    fun walk(node: ObjectiveNode) {
        if (node.id.isBlank()) problems += "blank objective id under '${node.label}'"
        if (!seen.add(node.id)) problems += "duplicate objective id: ${node.id}"
        if (node.label.isBlank()) problems += "blank label for objective ${node.id}"
        node.children().forEach(::walk)
    }
    walk(this)
    return problems
}

/** Mutable progress for one quest instance: leaf counters + flags + clock. */
public class ObjectiveProgress(
    public val root: ObjectiveNode,
) {
    private val counters: MutableMap<String, Int> = mutableMapOf()
    private val flagValues: MutableMap<String, Boolean> = mutableMapOf()
    private val failedLeaves: MutableSet<String> = mutableSetOf()

    init {
        val problems = root.validateTree()
        require(problems.isEmpty()) { "invalid objective tree: ${problems.joinToString("; ")}" }
    }

    public fun counterOf(leafId: String): Int = counters[leafId] ?: 0

    public fun requiredOf(leaf: ObjectiveNode): Int =
        when (leaf) {
            is KillObjective -> leaf.required
            is CollectObjective -> leaf.required
            is CustomObjective -> leaf.required
            else -> 1
        }

    public fun isLeafComplete(leaf: ObjectiveNode): Boolean =
        when (leaf) {
            is FlagObjective -> (flagValues[leaf.flag] ?: false) == leaf.expected && leaf.id in counters
            else -> counterOf(leaf.id) >= requiredOf(leaf)
        }

    public fun markLeafFailed(leafId: String) {
        require(root.findById(leafId) != null) { "unknown objective id: $leafId" }
        failedLeaves += leafId
    }

    public fun isLeafFailed(leafId: String): Boolean = leafId in failedLeaves

    /**
     * Which leaves currently accept events. Sequence gates later children;
     * AnyOf/AtLeast stop accepting once satisfied; Not always listens so it
     * can fail. Completed/failed leaves stop listening.
     */
    public fun activeLeafIds(): Set<String> {
        val active = linkedSetOf<String>()

        fun walk(node: ObjectiveNode) {
            when (node) {
                is SequenceObjective -> {
                    for (child in node.children) {
                        if (stateOf(child) == ObjectiveState.COMPLETED) continue
                        walk(child)
                        break
                    }
                }
                is AnyOfObjective -> {
                    if (stateOf(node) != ObjectiveState.COMPLETED) {
                        node.children.forEach(::walk)
                    }
                }
                is AtLeastObjective -> {
                    if (stateOf(node) != ObjectiveState.COMPLETED) {
                        node.children.forEach(::walk)
                    }
                }
                is NotObjective -> walk(node.child)
                is AllOfObjective -> node.children.forEach(::walk)
                else -> {
                    if (!isLeafComplete(node) && node.id !in failedLeaves) active += node.id
                }
            }
        }
        walk(root)
        return active
    }

    /** Feeds one event; returns leaf ids whose counter advanced. */
    public fun applyEvent(event: CompositeQuestEvent): List<String> {
        val active = activeLeafIds()
        val advanced = mutableListOf<String>()
        for (leaf in root.leaves()) {
            if (leaf.id !in active) continue
            val amount = matchAmount(leaf, event) ?: continue
            if (leaf is FlagObjective) {
                flagValues[leaf.flag] = (event as CompositeQuestEvent.FlagSet).value
                counters[leaf.id] = 1
            } else {
                counters[leaf.id] = counterOf(leaf.id) + amount
            }
            advanced += leaf.id
        }
        return advanced
    }

    private fun matchAmount(
        leaf: ObjectiveNode,
        event: CompositeQuestEvent,
    ): Int? =
        when {
            leaf is KillObjective &&
                event is CompositeQuestEvent.Killed &&
                (leaf.enemyKind == "*" || leaf.enemyKind == event.enemyKind) -> event.count
            leaf is CollectObjective &&
                event is CompositeQuestEvent.Collected &&
                leaf.itemId == event.itemId -> event.count
            leaf is ReachObjective &&
                event is CompositeQuestEvent.Reached &&
                leaf.locationId == event.locationId -> 1
            leaf is TalkObjective &&
                event is CompositeQuestEvent.TalkedTo &&
                leaf.npcId == event.npcId -> 1
            leaf is FlagObjective &&
                event is CompositeQuestEvent.FlagSet &&
                leaf.flag == event.flag -> 1
            leaf is CustomObjective &&
                event is CompositeQuestEvent.Custom &&
                leaf.kind == event.kind -> event.amount
            else -> null
        }

    /** Folds leaf states up the tree. */
    public fun stateOf(node: ObjectiveNode = root): ObjectiveState =
        when (node) {
            is AllOfObjective -> allOfState(node.children)
            is SequenceObjective -> allOfState(node.children)
            is AnyOfObjective -> anyOfState(node.children)
            is AtLeastObjective -> atLeastState(node)
            is NotObjective ->
                when (stateOf(node.child)) {
                    ObjectiveState.COMPLETED -> ObjectiveState.FAILED
                    ObjectiveState.FAILED -> ObjectiveState.COMPLETED
                    else -> ObjectiveState.ACTIVE
                }
            else -> leafState(node)
        }

    private fun allOfState(children: List<ObjectiveNode>): ObjectiveState {
        val required = children.filter { !it.optional }
        return when {
            required.any { stateOf(it) == ObjectiveState.FAILED } -> ObjectiveState.FAILED
            required.all { stateOf(it) == ObjectiveState.COMPLETED } -> ObjectiveState.COMPLETED
            children.any { stateOf(it) == ObjectiveState.ACTIVE } -> ObjectiveState.ACTIVE
            else -> ObjectiveState.PENDING
        }
    }

    private fun anyOfState(children: List<ObjectiveNode>): ObjectiveState =
        when {
            children.any { stateOf(it) == ObjectiveState.COMPLETED } -> ObjectiveState.COMPLETED
            children.all { stateOf(it) == ObjectiveState.FAILED } -> ObjectiveState.FAILED
            children.any { stateOf(it) == ObjectiveState.ACTIVE } -> ObjectiveState.ACTIVE
            else -> ObjectiveState.PENDING
        }

    private fun atLeastState(node: AtLeastObjective): ObjectiveState {
        val completed = node.children.count { stateOf(it) == ObjectiveState.COMPLETED }
        val failed = node.children.count { stateOf(it) == ObjectiveState.FAILED }
        return when {
            completed >= node.required -> ObjectiveState.COMPLETED
            node.children.size - failed < node.required -> ObjectiveState.FAILED
            node.children.any { stateOf(it) == ObjectiveState.ACTIVE } -> ObjectiveState.ACTIVE
            else -> ObjectiveState.PENDING
        }
    }

    private fun leafState(node: ObjectiveNode): ObjectiveState =
        when {
            node.id in failedLeaves -> ObjectiveState.FAILED
            isLeafComplete(node) -> ObjectiveState.COMPLETED
            counterOf(node.id) > 0 -> ObjectiveState.ACTIVE
            else -> ObjectiveState.PENDING
        }

    /** Fraction of required (non-optional) leaf progress, 0..1. */
    public fun completionFraction(): Float {
        val requiredLeaves = root.leaves().filter { !it.optional }
        if (requiredLeaves.isEmpty()) return 1f
        var sum = 0f
        for (leaf in requiredLeaves) {
            sum +=
                if (isLeafComplete(leaf)) {
                    1f
                } else {
                    (counterOf(leaf.id).toFloat() / requiredOf(leaf)).coerceIn(0f, 1f)
                }
        }
        return sum / requiredLeaves.size
    }

    /** Optional leaves completed (bonus objectives). */
    public fun completedOptionalCount(): Int = root.leaves().count { it.optional && isLeafComplete(it) }

    /** Human-readable tracker lines for active leaves, e.g. "Slay goblins 2/5". */
    public fun trackerLines(): List<String> {
        val active = activeLeafIds()
        return root
            .leaves()
            .filter { it.id in active || isLeafComplete(it) }
            .map { leaf ->
                val mark = if (isLeafComplete(leaf)) "[x]" else "[ ]"
                val bonus = if (leaf.optional) " (bonus)" else ""
                val counter =
                    if (requiredOf(leaf) > 1) {
                        " ${minOf(counterOf(leaf.id), requiredOf(leaf))}/${requiredOf(leaf)}"
                    } else {
                        ""
                    }
                "$mark ${leaf.label}$counter$bonus"
            }
    }

    /** Save-game snapshot: leaf counters, flags and failures. */
    public fun snapshot(): Map<String, String> {
        val data = sortedMapOf<String, String>()
        for ((id, count) in counters) data["count.$id"] = count.toString()
        for ((flag, value) in flagValues) data["flag.$flag"] = value.toString()
        for (id in failedLeaves) data["failed.$id"] = "true"
        return data
    }

    public fun restore(snapshot: Map<String, String>) {
        counters.clear()
        flagValues.clear()
        failedLeaves.clear()
        for ((key, value) in snapshot) {
            when {
                key.startsWith("count.") -> counters[key.removePrefix("count.")] = value.toInt()
                key.startsWith("flag.") -> flagValues[key.removePrefix("flag.")] = value.toBoolean()
                key.startsWith("failed.") -> failedLeaves += key.removePrefix("failed.")
                else -> throw IllegalArgumentException("unknown quest snapshot key: $key")
            }
        }
    }
}

public enum class CompositeQuestStatus { NOT_STARTED, ACTIVE, COMPLETED, FAILED, TURNED_IN }

public data class CompositeQuestDef(
    public val id: String,
    public val title: String,
    public val root: ObjectiveNode,
    public val timeLimitSeconds: Float? = null,
    public val prerequisiteQuestIds: List<String> = emptyList(),
    public val rewardGold: Int = 0,
    public val rewardExperience: Int = 0,
    public val bonusGoldPerOptional: Int = 0,
    public val nextQuestOnComplete: String? = null,
    public val nextQuestOnFail: String? = null,
) {
    init {
        require(id.isNotBlank()) { "quest id must not be blank" }
        require(timeLimitSeconds == null || timeLimitSeconds > 0f) { "time limit must be > 0" }
        require(rewardGold >= 0 && rewardExperience >= 0 && bonusGoldPerOptional >= 0) {
            "rewards must be >= 0"
        }
    }
}

public data class QuestJournalEntry(
    public val tick: Long,
    public val questId: String,
    public val message: String,
)

public data class QuestRewardPayout(
    public val questId: String,
    public val gold: Int,
    public val experience: Int,
    public val optionalCompleted: Int,
)

/**
 * Runs many composite quests: prerequisites unlock, timers fail, events fan
 * out to active quests, completion/failure chains to follow-up quests, and
 * every transition lands in a deterministic journal.
 */
public class CompositeQuestEngine(
    definitions: List<CompositeQuestDef> = emptyList(),
) {
    private val defs: MutableMap<String, CompositeQuestDef> = mutableMapOf()
    private val progress: MutableMap<String, ObjectiveProgress> = mutableMapOf()
    private val statuses: MutableMap<String, CompositeQuestStatus> = mutableMapOf()
    private val elapsed: MutableMap<String, Float> = mutableMapOf()
    private val journal: MutableList<QuestJournalEntry> = mutableListOf()
    private var tick: Long = 0

    init {
        for (definition in definitions) register(definition)
    }

    public fun register(definition: CompositeQuestDef) {
        require(definition.id !in defs) { "duplicate quest id: ${definition.id}" }
        val problems = definition.root.validateTree()
        require(problems.isEmpty()) { "quest ${definition.id}: ${problems.joinToString("; ")}" }
        defs[definition.id] = definition
        statuses[definition.id] = CompositeQuestStatus.NOT_STARTED
    }

    public fun statusOf(questId: String): CompositeQuestStatus =
        statuses[questId] ?: throw IllegalArgumentException("unknown quest: $questId")

    public fun definitionOf(questId: String): CompositeQuestDef = defs[questId] ?: throw IllegalArgumentException("unknown quest: $questId")

    public fun progressOf(questId: String): ObjectiveProgress? = progress[questId]

    public fun journal(): List<QuestJournalEntry> = journal.toList()

    public fun activeQuestIds(): List<String> = statuses.filterValues { it == CompositeQuestStatus.ACTIVE }.keys.sorted()

    public fun availableQuestIds(): List<String> =
        defs.keys
            .filter { id ->
                statuses[id] == CompositeQuestStatus.NOT_STARTED && prerequisitesMet(id)
            }.sorted()

    private fun prerequisitesMet(questId: String): Boolean =
        definitionOf(questId).prerequisiteQuestIds.all { prerequisite ->
            statuses[prerequisite] == CompositeQuestStatus.COMPLETED ||
                statuses[prerequisite] == CompositeQuestStatus.TURNED_IN
        }

    /** Starts a quest if available; returns false (no throw) when locked. */
    public fun start(questId: String): Boolean {
        val definition = definitionOf(questId)
        if (statuses[questId] != CompositeQuestStatus.NOT_STARTED) return false
        if (!prerequisitesMet(questId)) return false
        progress[questId] = ObjectiveProgress(definition.root)
        elapsed[questId] = 0f
        statuses[questId] = CompositeQuestStatus.ACTIVE
        log(questId, "started: ${definition.title}")
        return true
    }

    /** Advances timers; quests past their limit fail. Returns newly failed ids. */
    public fun update(dtSeconds: Float): List<String> {
        require(dtSeconds.isFinite() && dtSeconds >= 0f) { "dt must be >= 0" }
        tick++
        val newlyFailed = mutableListOf<String>()
        for (questId in activeQuestIds()) {
            val limit = definitionOf(questId).timeLimitSeconds ?: continue
            val now = (elapsed[questId] ?: 0f) + dtSeconds
            elapsed[questId] = now
            if (now > limit) {
                failQuest(questId, "time expired")
                newlyFailed += questId
            }
        }
        return newlyFailed
    }

    public fun timeRemaining(questId: String): Float? {
        val limit = definitionOf(questId).timeLimitSeconds ?: return null
        return (limit - (elapsed[questId] ?: 0f)).coerceAtLeast(0f)
    }

    /**
     * Fans an event out to all active quests. Returns quest ids whose state
     * changed to COMPLETED or FAILED because of this event.
     */
    public fun dispatch(event: CompositeQuestEvent): List<String> {
        tick++
        val transitioned = mutableListOf<String>()
        for (questId in activeQuestIds()) {
            val questProgress = progress.getValue(questId)
            val advanced = questProgress.applyEvent(event)
            if (advanced.isEmpty()) continue
            log(questId, "progress: ${advanced.joinToString(",")}")
            when (questProgress.stateOf()) {
                ObjectiveState.COMPLETED -> {
                    completeQuest(questId)
                    transitioned += questId
                }
                ObjectiveState.FAILED -> {
                    failQuest(questId, "objective failed")
                    transitioned += questId
                }
                else -> Unit
            }
        }
        return transitioned
    }

    /** Manually fails an active quest (scripted betrayal, NPC death, ...). */
    public fun fail(questId: String): Boolean {
        if (statuses[questId] != CompositeQuestStatus.ACTIVE) return false
        failQuest(questId, "failed by script")
        return true
    }

    private fun completeQuest(questId: String) {
        statuses[questId] = CompositeQuestStatus.COMPLETED
        log(questId, "completed")
        definitionOf(questId).nextQuestOnComplete?.let { next ->
            if (next in defs) start(next)
        }
    }

    private fun failQuest(
        questId: String,
        reason: String,
    ) {
        statuses[questId] = CompositeQuestStatus.FAILED
        log(questId, "failed: $reason")
        definitionOf(questId).nextQuestOnFail?.let { next ->
            if (next in defs) start(next)
        }
    }

    /** Turns in a completed quest and pays out base + optional bonuses. */
    public fun turnIn(questId: String): QuestRewardPayout? {
        if (statuses[questId] != CompositeQuestStatus.COMPLETED) return null
        val definition = definitionOf(questId)
        val optional = progress[questId]?.completedOptionalCount() ?: 0
        statuses[questId] = CompositeQuestStatus.TURNED_IN
        log(questId, "turned in")
        return QuestRewardPayout(
            questId = questId,
            gold = definition.rewardGold + optional * definition.bonusGoldPerOptional,
            experience = definition.rewardExperience,
            optionalCompleted = optional,
        )
    }

    /** Tracker lines for every active quest, quest-id order. */
    public fun tracker(): List<String> =
        activeQuestIds().flatMap { questId ->
            listOf(definitionOf(questId).title) +
                (progress[questId]?.trackerLines().orEmpty().map { "  $it" })
        }

    /** Full save snapshot across quests (status, elapsed, leaf progress). */
    public fun snapshot(): Map<String, String> {
        val data = sortedMapOf<String, String>()
        for ((questId, status) in statuses) {
            data["quest.$questId.status"] = status.name
            data["quest.$questId.elapsed"] = (elapsed[questId] ?: 0f).toString()
            progress[questId]?.snapshot()?.forEach { (key, value) ->
                data["quest.$questId.$key"] = value
            }
        }
        return data
    }

    public fun restore(snapshot: Map<String, String>) {
        progress.clear()
        elapsed.clear()
        for (questId in defs.keys) statuses[questId] = CompositeQuestStatus.NOT_STARTED
        val perQuest = mutableMapOf<String, MutableMap<String, String>>()
        for ((key, value) in snapshot) {
            require(key.startsWith("quest.")) { "bad quest snapshot key: $key" }
            val rest = key.removePrefix("quest.")
            val questId = rest.substringBefore('.')
            val field = rest.substringAfter('.')
            require(questId in defs) { "snapshot for unknown quest: $questId" }
            when (field) {
                "status" -> statuses[questId] = CompositeQuestStatus.valueOf(value)
                "elapsed" -> elapsed[questId] = value.toFloat()
                else -> perQuest.getOrPut(questId) { mutableMapOf() }[field] = value
            }
        }
        for ((questId, fields) in perQuest) {
            val restored = ObjectiveProgress(definitionOf(questId).root)
            restored.restore(fields)
            progress[questId] = restored
        }
        // Active/completed quests without leaf data still need a progress.
        for ((questId, status) in statuses) {
            if (status != CompositeQuestStatus.NOT_STARTED && questId !in progress) {
                progress[questId] = ObjectiveProgress(definitionOf(questId).root)
            }
        }
    }

    private fun log(
        questId: String,
        message: String,
    ) {
        journal += QuestJournalEntry(tick, questId, message)
    }
}
