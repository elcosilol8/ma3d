package dev.ma3d.gameplay

/**
 * Quest system: definitions with objectives, prerequisites, states,
 * progress tracking, rewards and a journal with change events.
 *
 * Objectives are counters keyed by an event tag ("kill:goblin",
 * "collect:herb", "reach:town"): gameplay code reports events, the quest
 * log advances matching active objectives. Sequential quests require
 * objectives in order; parallel quests accept any order.
 */

public enum class QuestState { LOCKED, AVAILABLE, ACTIVE, COMPLETED, FAILED, TURNED_IN }

public data class QuestObjective(
    public val id: String,
    public val description: String,
    /** Event tag that advances this objective. */
    public val eventTag: String,
    public val requiredCount: Int = 1,
    /** Optional objectives do not block completion. */
    public val optional: Boolean = false,
) {
    init {
        require(id.isNotBlank() && eventTag.isNotBlank()) {
            "objective id/eventTag must not be blank"
        }
        require(requiredCount > 0) { "requiredCount must be > 0, got $requiredCount" }
    }
}

public data class QuestReward(
    public val experience: Int = 0,
    public val currency: Int = 0,
    public val items: List<ItemStack> = emptyList(),
) {
    init {
        require(experience >= 0 && currency >= 0) { "rewards must be >= 0" }
    }

    public operator fun plus(other: QuestReward): QuestReward {
        val merged = mutableMapOf<String, Int>()
        for (stack in items + other.items) {
            merged[stack.itemId] = (merged[stack.itemId] ?: 0) + stack.count
        }
        return QuestReward(
            experience + other.experience,
            currency + other.currency,
            merged.entries.sortedBy { it.key }.map { ItemStack(it.key, it.value) },
        )
    }
}

public data class QuestDef(
    public val id: String,
    public val title: String,
    public val description: String = "",
    public val objectives: List<QuestObjective>,
    public val prerequisiteQuestIds: List<String> = emptyList(),
    public val reward: QuestReward = QuestReward(),
    /** Objectives must complete in declaration order. */
    public val sequential: Boolean = false,
    /** Minimum character level to accept (checked by caller-supplied level). */
    public val requiredLevel: Int = 0,
    public val repeatable: Boolean = false,
) {
    init {
        require(id.isNotBlank() && title.isNotBlank()) { "quest id/title must not be blank" }
        require(objectives.isNotEmpty()) { "quest '$id' needs objectives" }
        require(objectives.map { it.id }.distinct().size == objectives.size) {
            "duplicate objective ids in quest '$id'"
        }
    }
}

public class QuestProgress(
    public val definition: QuestDef,
) {
    public var state: QuestState = QuestState.LOCKED
        internal set

    private val counts: MutableMap<String, Int> = mutableMapOf()

    public var timesCompleted: Int = 0
        internal set

    public fun countOf(objectiveId: String): Int = counts[objectiveId] ?: 0

    public fun isObjectiveComplete(objective: QuestObjective): Boolean = countOf(objective.id) >= objective.requiredCount

    public fun completedObjectives(): List<QuestObjective> = definition.objectives.filter { isObjectiveComplete(it) }

    public fun pendingObjectives(): List<QuestObjective> = definition.objectives.filter { !isObjectiveComplete(it) }

    /** First incomplete required objective (the tracked one for sequential). */
    public fun currentObjective(): QuestObjective? =
        definition.objectives.firstOrNull {
            !it.optional && !isObjectiveComplete(it)
        }

    public fun allRequiredComplete(): Boolean =
        definition.objectives
            .filter { !it.optional }
            .all { isObjectiveComplete(it) }

    /** Completion fraction over required objectives, 0..1. */
    public fun progressFraction(): Float {
        val required = definition.objectives.filter { !it.optional }
        if (required.isEmpty()) return 1f
        var sum = 0f
        for (objective in required) {
            sum += minOf(countOf(objective.id), objective.requiredCount)
                .toFloat() / objective.requiredCount
        }
        return sum / required.size
    }

    internal fun advance(
        objective: QuestObjective,
        amount: Int,
    ): Boolean {
        val before = countOf(objective.id)
        if (before >= objective.requiredCount) return false
        counts[objective.id] = minOf(objective.requiredCount, before + amount)
        return true
    }

    internal fun resetCounts() {
        counts.clear()
    }
}

public sealed interface QuestEvent {
    public data class StateChanged(
        public val questId: String,
        public val from: QuestState,
        public val to: QuestState,
    ) : QuestEvent

    public data class ObjectiveProgressed(
        public val questId: String,
        public val objectiveId: String,
        public val count: Int,
        public val required: Int,
    ) : QuestEvent

    public data class ObjectiveCompleted(
        public val questId: String,
        public val objectiveId: String,
    ) : QuestEvent
}

public class QuestLog(
    definitions: List<QuestDef>,
) {
    private val quests: MutableMap<String, QuestProgress> = mutableMapOf()
    private val listeners: MutableList<(QuestEvent) -> Unit> = mutableListOf()

    init {
        for (definition in definitions) {
            require(definition.id !in quests) { "duplicate quest id: ${definition.id}" }
            quests[definition.id] = QuestProgress(definition)
        }
        for (definition in definitions) {
            for (prerequisite in definition.prerequisiteQuestIds) {
                require(prerequisite in quests) {
                    "quest '${definition.id}' has unknown prerequisite '$prerequisite'"
                }
            }
        }
        refreshAvailability(level = Int.MAX_VALUE)
    }

    public fun addListener(listener: (QuestEvent) -> Unit) {
        listeners.add(listener)
    }

    private fun emit(event: QuestEvent) {
        for (listener in listeners.toList()) listener(event)
    }

    public fun progress(questId: String): QuestProgress = quests[questId] ?: throw IllegalArgumentException("unknown quest: $questId")

    public fun stateOf(questId: String): QuestState = progress(questId).state

    public fun questsInState(state: QuestState): List<QuestProgress> =
        quests.values.filter { it.state == state }.sortedBy { it.definition.id }

    public fun activeQuests(): List<QuestProgress> = questsInState(QuestState.ACTIVE)

    public fun availableQuests(): List<QuestProgress> = questsInState(QuestState.AVAILABLE)

    /**
     * Recomputes LOCKED/AVAILABLE from prerequisites and level. Active and
     * finished quests are untouched.
     */
    public fun refreshAvailability(level: Int) {
        for (quest in quests.values) {
            if (quest.state != QuestState.LOCKED && quest.state != QuestState.AVAILABLE) {
                continue
            }
            val prerequisitesMet =
                quest.definition.prerequisiteQuestIds.all { id ->
                    val state = quests.getValue(id).state
                    state == QuestState.COMPLETED || state == QuestState.TURNED_IN
                }
            val levelMet = level >= quest.definition.requiredLevel
            val target =
                if (prerequisitesMet && levelMet) {
                    QuestState.AVAILABLE
                } else {
                    QuestState.LOCKED
                }
            if (target != quest.state) {
                val from = quest.state
                quest.state = target
                emit(QuestEvent.StateChanged(quest.definition.id, from, target))
            }
        }
    }

    /** Accepts an available quest. Returns false when not available. */
    public fun accept(
        questId: String,
        level: Int = Int.MAX_VALUE,
    ): Boolean {
        refreshAvailability(level)
        val quest = progress(questId)
        if (quest.state != QuestState.AVAILABLE) return false
        quest.resetCounts()
        transition(quest, QuestState.ACTIVE)
        return true
    }

    /** Abandons an active quest back to AVAILABLE (progress cleared). */
    public fun abandon(questId: String): Boolean {
        val quest = progress(questId)
        if (quest.state != QuestState.ACTIVE) return false
        quest.resetCounts()
        transition(quest, QuestState.AVAILABLE)
        return true
    }

    public fun fail(questId: String): Boolean {
        val quest = progress(questId)
        if (quest.state != QuestState.ACTIVE) return false
        transition(quest, QuestState.FAILED)
        return true
    }

    /** Retries a failed quest. */
    public fun retry(questId: String): Boolean {
        val quest = progress(questId)
        if (quest.state != QuestState.FAILED) return false
        quest.resetCounts()
        transition(quest, QuestState.ACTIVE)
        return true
    }

    /**
     * Reports a gameplay event. Advances matching objectives on active
     * quests (sequential quests only advance their current objective).
     * Returns ids of quests whose state changed to COMPLETED.
     */
    public fun reportEvent(
        eventTag: String,
        amount: Int = 1,
    ): List<String> {
        require(amount > 0) { "amount must be > 0, got $amount" }
        val completed = mutableListOf<String>()
        for (quest in quests.values.sortedBy { it.definition.id }) {
            if (quest.state != QuestState.ACTIVE) continue
            val targets =
                if (quest.definition.sequential) {
                    listOfNotNull(quest.currentObjective())
                } else {
                    quest.definition.objectives
                }
            var progressed = false
            for (objective in targets) {
                if (objective.eventTag != eventTag) continue
                if (quest.advance(objective, amount)) {
                    progressed = true
                    emit(
                        QuestEvent.ObjectiveProgressed(
                            quest.definition.id,
                            objective.id,
                            quest.countOf(objective.id),
                            objective.requiredCount,
                        ),
                    )
                    if (quest.isObjectiveComplete(objective)) {
                        emit(
                            QuestEvent.ObjectiveCompleted(
                                quest.definition.id,
                                objective.id,
                            ),
                        )
                    }
                }
            }
            if (progressed && quest.allRequiredComplete()) {
                quest.timesCompleted++
                transition(quest, QuestState.COMPLETED)
                completed.add(quest.definition.id)
            }
        }
        if (completed.isNotEmpty()) {
            refreshAvailability(level = Int.MAX_VALUE)
        }
        return completed
    }

    /**
     * Turns in a completed quest and returns its reward. Repeatable quests
     * go back to AVAILABLE; others to TURNED_IN.
     */
    public fun turnIn(questId: String): QuestReward? {
        val quest = progress(questId)
        if (quest.state != QuestState.COMPLETED) return null
        val reward = quest.definition.reward
        if (quest.definition.repeatable) {
            quest.resetCounts()
            transition(quest, QuestState.AVAILABLE)
        } else {
            transition(quest, QuestState.TURNED_IN)
        }
        refreshAvailability(level = Int.MAX_VALUE)
        return reward
    }

    private fun transition(
        quest: QuestProgress,
        to: QuestState,
    ) {
        val from = quest.state
        quest.state = to
        emit(QuestEvent.StateChanged(quest.definition.id, from, to))
    }

    /** Journal lines for UI: "Title — objective (count/required)". */
    public fun journalLines(): List<String> {
        val lines = mutableListOf<String>()
        for (quest in activeQuests()) {
            lines.add(quest.definition.title)
            for (objective in quest.definition.objectives) {
                val marker = if (quest.isObjectiveComplete(objective)) "[x]" else "[ ]"
                val optional = if (objective.optional) " (optional)" else ""
                lines.add(
                    "  $marker ${objective.description} " +
                        "(${quest.countOf(objective.id)}/${objective.requiredCount})$optional",
                )
            }
        }
        return lines
    }

    /** Serialises quest states/counts for save games. */
    public fun serialize(): String {
        val parts = mutableListOf<String>()
        for (quest in quests.values.sortedBy { it.definition.id }) {
            val counts =
                quest.definition.objectives.joinToString("+") {
                    "${it.id}=${quest.countOf(it.id)}"
                }
            parts.add("${quest.definition.id}|${quest.state.name}|$counts|${quest.timesCompleted}")
        }
        return parts.joinToString(";")
    }

    public fun deserialize(data: String) {
        if (data.isBlank()) return
        for (part in data.split(";")) {
            val fields = part.split("|")
            require(fields.size == 4) { "invalid quest save entry: $part" }
            val quest = progress(fields[0])
            quest.state = QuestState.valueOf(fields[1])
            quest.resetCounts()
            if (fields[2].isNotEmpty()) {
                for (countPart in fields[2].split("+")) {
                    val pieces = countPart.split("=")
                    val objective =
                        quest.definition.objectives
                            .first { it.id == pieces[0] }
                    quest.advance(objective, pieces[1].toInt())
                }
            }
            quest.timesCompleted = fields[3].toInt()
        }
    }
}
