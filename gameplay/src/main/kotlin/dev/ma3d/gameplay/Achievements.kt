package dev.ma3d.gameplay

/**
 * Achievement system: definitions, progress, unlocking, rewards, in-memory
 * persistence, statistics, daily streaks, composite/hidden achievements
 * and change events. Each achievement is one kind derived from its
 * definition: counter (event tag reported until requiredCount), composite
 * (other achievements unlock, all or any) or streak (consecutive active
 * days). Prerequisites gate progress (snapshot per call), hidden ones
 * stay masked until unlocked, time is a caller-supplied tick.
 */

public enum class AchievementCategory { COMBAT, EXPLORATION, COLLECTION, SOCIAL, MASTERY, STORY, SECRET }

public enum class AchievementTier(
    public val points: Int,
) {
    BRONZE(10),
    SILVER(25),
    GOLD(50),
    PLATINUM(100),
}

public enum class CompositeMode { ALL, ANY }

public enum class AchievementKind { COUNTER, COMPOSITE, STREAK }

public data class AchievementReward(
    public val experience: Int = 0,
    public val currency: Int = 0,
    public val title: String? = null,
    public val items: List<ItemStack> = emptyList(),
) {
    init {
        require(experience >= 0 && currency >= 0) { "rewards must be >= 0" }
        require(title == null || title.isNotBlank()) { "reward title must not be blank" }
    }

    public fun isEmpty(): Boolean = experience == 0 && currency == 0 && title == null && items.isEmpty()

    public operator fun plus(other: AchievementReward): AchievementReward {
        val merged = mutableMapOf<String, Int>()
        for (stack in items + other.items) merged[stack.itemId] = (merged[stack.itemId] ?: 0) + stack.count
        val stacks = merged.entries.sortedBy { it.key }.map { ItemStack(it.key, it.value) }
        return AchievementReward(experience + other.experience, currency + other.currency, other.title ?: title, stacks)
    }
}

public data class AchievementDef(
    public val id: String,
    public val title: String,
    public val description: String = "",
    public val category: AchievementCategory = AchievementCategory.MASTERY,
    public val tier: AchievementTier = AchievementTier.BRONZE,
    public val points: Int = tier.points,
    public val eventTag: String? = null,
    public val requiredCount: Int = 1,
    public val compositeIds: List<String> = emptyList(),
    public val compositeMode: CompositeMode = CompositeMode.ALL,
    public val streakTargetDays: Int = 0,
    public val hidden: Boolean = false,
    public val prerequisiteIds: List<String> = emptyList(),
    public val reward: AchievementReward = AchievementReward(),
    public val repeatable: Boolean = false,
) {
    init {
        require(id.isNotBlank() && title.isNotBlank()) { "achievement id/title must not be blank" }
        require(points >= 0) { "points must be >= 0, got $points" }
        require(requiredCount > 0) { "requiredCount must be > 0, got $requiredCount" }
        require(streakTargetDays >= 0) { "streakTargetDays must be >= 0, got $streakTargetDays" }
        require(eventTag == null || eventTag.isNotBlank()) { "eventTag must not be blank" }
        val kinds = listOf(eventTag != null, compositeIds.isNotEmpty(), streakTargetDays > 0).count { it }
        require(kinds == 1) { "achievement '$id' needs exactly one of eventTag, compositeIds, streakTargetDays" }
        require(compositeIds.distinct().size == compositeIds.size) { "duplicate composite ids in '$id'" }
        require(prerequisiteIds.distinct().size == prerequisiteIds.size) { "duplicate prerequisite ids in '$id'" }
        require(id !in compositeIds && id !in prerequisiteIds) { "achievement '$id' must not reference itself" }
        require(!repeatable || eventTag != null) { "only counter achievements can be repeatable ('$id')" }
    }

    public val kind: AchievementKind
        get() =
            when {
                eventTag != null -> AchievementKind.COUNTER
                compositeIds.isNotEmpty() -> AchievementKind.COMPOSITE
                else -> AchievementKind.STREAK
            }

    public val target: Int
        get() =
            when (kind) {
                AchievementKind.COUNTER -> requiredCount
                AchievementKind.COMPOSITE -> if (compositeMode == CompositeMode.ANY) 1 else compositeIds.size
                AchievementKind.STREAK -> streakTargetDays
            }
}

public class AchievementProgress(
    public val definition: AchievementDef,
) {
    public var count: Int = 0
        internal set

    public var unlocked: Boolean = false
        internal set

    public var unlockedAtTick: Long = -1L
        internal set

    public var timesUnlocked: Int = 0
        internal set

    internal var lastMilestonePercent: Int = 0

    public fun remaining(): Int = maxOf(0, definition.target - count)

    public fun progressFraction(): Float = if (unlocked) 1f else minOf(count, definition.target).toFloat() / definition.target

    public fun isVisible(): Boolean = !definition.hidden || unlocked

    public fun displayTitle(): String = if (isVisible()) definition.title else "???"

    public fun displayDescription(): String = if (isVisible()) definition.description else "Hidden achievement"
}

public sealed interface AchievementEvent {
    public data class Progressed(
        public val achievementId: String,
        public val count: Int,
        public val target: Int,
    ) : AchievementEvent

    public data class MilestoneReached(
        public val achievementId: String,
        public val percent: Int,
    ) : AchievementEvent

    public data class Unlocked(
        public val achievementId: String,
        public val tick: Long,
        public val reward: AchievementReward,
        public val timesUnlocked: Int,
    ) : AchievementEvent

    public data class StreakChanged(
        public val currentStreak: Int,
        public val bestStreak: Int,
        public val dayIndex: Long,
    ) : AchievementEvent

    public data class Reset(
        public val achievementId: String,
    ) : AchievementEvent
}

public data class AchievementStats(
    public val total: Int,
    public val unlockedCount: Int,
    public val hiddenUnlockedCount: Int,
    public val totalPoints: Int,
    public val earnedPoints: Int,
    public val completionFraction: Float,
    public val currentStreak: Int,
    public val bestStreak: Int,
    public val totalEventsReported: Long,
    public val lifetimeRewards: AchievementReward,
    public val unlocksByTier: Map<AchievementTier, Int>,
    public val unlocksByCategory: Map<AchievementCategory, Int>,
)

public class AchievementSystem(
    definitions: List<AchievementDef>,
) {
    private val entries: MutableMap<String, AchievementProgress> = mutableMapOf()
    private val listeners: MutableList<(AchievementEvent) -> Unit> = mutableListOf()

    public var currentStreak: Int = 0
        private set

    public var bestStreak: Int = 0
        private set

    public var lastActiveDay: Long = -1L
        private set

    public var totalEventsReported: Long = 0L
        private set

    public var pendingRewards: AchievementReward = AchievementReward()
        private set

    public var lifetimeRewards: AchievementReward = AchievementReward()
        private set

    init {
        for (definition in definitions) {
            require(definition.id !in entries) { "duplicate achievement id: ${definition.id}" }
            entries[definition.id] = AchievementProgress(definition)
        }
        for (definition in definitions) {
            for (reference in definition.prerequisiteIds + definition.compositeIds) {
                require(reference in entries) { "achievement '${definition.id}' references unknown '$reference'" }
            }
        }
        requireAcyclic(definitions)
    }

    private fun requireAcyclic(definitions: List<AchievementDef>) {
        val visiting = mutableSetOf<String>()
        val visited = mutableSetOf<String>()

        fun visit(id: String) {
            if (id in visited) return
            require(id !in visiting) { "achievement dependency cycle involving '$id'" }
            visiting.add(id)
            val definition = entries.getValue(id).definition
            for (reference in definition.prerequisiteIds + definition.compositeIds) visit(reference)
            visiting.remove(id)
            visited.add(id)
        }
        for (definition in definitions) visit(definition.id)
    }

    public fun addListener(listener: (AchievementEvent) -> Unit) {
        listeners.add(listener)
    }

    public fun removeListener(listener: (AchievementEvent) -> Unit): Boolean = listeners.remove(listener)

    public fun clearListeners() {
        listeners.clear()
    }

    private fun emit(event: AchievementEvent) {
        for (listener in listeners.toList()) listener(event)
    }

    public fun progress(achievementId: String): AchievementProgress =
        entries[achievementId] ?: throw IllegalArgumentException("unknown achievement: $achievementId")

    public fun definition(achievementId: String): AchievementDef = progress(achievementId).definition

    public fun definitions(): List<AchievementDef> = entries.values.map { it.definition }.sortedBy { it.id }

    public fun isUnlocked(achievementId: String): Boolean = progress(achievementId).unlocked

    public fun unlocked(): List<AchievementProgress> = entries.values.filter { it.unlocked }.sortedBy { it.definition.id }

    public fun locked(): List<AchievementProgress> = entries.values.filter { !it.unlocked }.sortedBy { it.definition.id }

    public fun visible(): List<AchievementProgress> = entries.values.filter { it.isVisible() }.sortedBy { it.definition.id }

    public fun byCategory(category: AchievementCategory): List<AchievementProgress> =
        entries.values.filter { it.definition.category == category }.sortedBy { it.definition.id }

    private fun prerequisitesMet(entry: AchievementProgress): Boolean =
        entry.definition.prerequisiteIds.all { entries.getValue(it).unlocked }

    private fun eligibleIds(): Set<String> =
        entries.values
            .filter { prerequisitesMet(it) }
            .map { it.definition.id }
            .toSet()

    /**
     * Reports a gameplay event: advances matching counter achievements
     * whose prerequisites are met, then cascades composite unlocks.
     * Returns definitions unlocked by this call, in unlock order.
     */
    public fun reportEvent(
        eventTag: String,
        amount: Int = 1,
        tick: Long = 0L,
    ): List<AchievementDef> {
        require(eventTag.isNotBlank()) { "eventTag must not be blank" }
        require(amount > 0) { "amount must be > 0, got $amount" }
        totalEventsReported++
        val eligible = eligibleIds()
        val newlyUnlocked = mutableListOf<AchievementDef>()
        for (entry in entries.values.sortedBy { it.definition.id }) {
            val definition = entry.definition
            if (definition.kind != AchievementKind.COUNTER || definition.eventTag != eventTag) continue
            if (entry.unlocked || entry.definition.id !in eligible) continue
            advance(entry, amount)
            if (entry.count >= definition.target) unlockEntry(entry, tick, newlyUnlocked)
        }
        cascadeComposites(tick, newlyUnlocked)
        return newlyUnlocked
    }

    private fun advance(
        entry: AchievementProgress,
        amount: Int,
    ) {
        entry.count = minOf(entry.definition.target, entry.count + amount)
        emit(AchievementEvent.Progressed(entry.definition.id, entry.count, entry.definition.target))
        emitMilestones(entry)
    }

    private fun emitMilestones(entry: AchievementProgress) {
        val percent = (entry.progressFraction() * 100).toInt()
        for (milestone in listOf(25, 50, 75)) {
            if (percent >= milestone && entry.lastMilestonePercent < milestone) {
                entry.lastMilestonePercent = milestone
                emit(AchievementEvent.MilestoneReached(entry.definition.id, milestone))
            }
        }
    }

    private fun unlockEntry(
        entry: AchievementProgress,
        tick: Long,
        newlyUnlocked: MutableList<AchievementDef>,
    ) {
        entry.timesUnlocked++
        entry.unlockedAtTick = tick
        pendingRewards += entry.definition.reward
        lifetimeRewards += entry.definition.reward
        newlyUnlocked.add(entry.definition)
        emit(AchievementEvent.Unlocked(entry.definition.id, tick, entry.definition.reward, entry.timesUnlocked))
        if (entry.definition.repeatable) {
            entry.count = 0
            entry.lastMilestonePercent = 0
            entry.unlocked = false
        } else {
            entry.count = entry.definition.target
            entry.unlocked = true
        }
    }

    private fun cascadeComposites(
        tick: Long,
        newlyUnlocked: MutableList<AchievementDef>,
    ) {
        var changed = true
        while (changed) {
            changed = false
            for (entry in entries.values.sortedBy { it.definition.id }) {
                val definition = entry.definition
                if (definition.kind != AchievementKind.COMPOSITE || entry.unlocked) continue
                if (!prerequisitesMet(entry)) continue
                val memberUnlocked = definition.compositeIds.count { entries.getValue(it).unlocked }
                if (memberUnlocked != entry.count) {
                    entry.count = memberUnlocked
                    emit(AchievementEvent.Progressed(definition.id, entry.count, definition.target))
                    emitMilestones(entry)
                }
                val satisfied =
                    when (definition.compositeMode) {
                        CompositeMode.ALL -> memberUnlocked == definition.compositeIds.size
                        CompositeMode.ANY -> memberUnlocked >= 1
                    }
                if (satisfied) {
                    unlockEntry(entry, tick, newlyUnlocked)
                    changed = true
                }
            }
        }
    }

    /**
     * Records activity on [dayIndex] (days since epoch or any monotonic
     * day counter). Same-day calls are no-ops, the next day extends the
     * streak and a gap restarts it at 1. Returns achievements unlocked.
     */
    public fun recordActivityDay(
        dayIndex: Long,
        tick: Long = 0L,
    ): List<AchievementDef> {
        require(dayIndex >= 0) { "dayIndex must be >= 0, got $dayIndex" }
        if (dayIndex == lastActiveDay) return emptyList()
        require(dayIndex > lastActiveDay) { "dayIndex must not go backwards: $dayIndex < $lastActiveDay" }
        currentStreak = if (dayIndex == lastActiveDay + 1) currentStreak + 1 else 1
        lastActiveDay = dayIndex
        bestStreak = maxOf(bestStreak, currentStreak)
        emit(AchievementEvent.StreakChanged(currentStreak, bestStreak, dayIndex))
        val eligible = eligibleIds()
        val newlyUnlocked = mutableListOf<AchievementDef>()
        for (entry in entries.values.sortedBy { it.definition.id }) {
            val definition = entry.definition
            if (definition.kind != AchievementKind.STREAK || entry.unlocked) continue
            if (entry.definition.id !in eligible) continue
            entry.count = minOf(definition.target, currentStreak)
            emit(AchievementEvent.Progressed(definition.id, entry.count, definition.target))
            emitMilestones(entry)
            if (currentStreak >= definition.target) unlockEntry(entry, tick, newlyUnlocked)
        }
        cascadeComposites(tick, newlyUnlocked)
        return newlyUnlocked
    }

    public fun unlock(
        achievementId: String,
        tick: Long = 0L,
    ): Boolean {
        val entry = progress(achievementId)
        if (entry.unlocked) return false
        val newlyUnlocked = mutableListOf<AchievementDef>()
        unlockEntry(entry, tick, newlyUnlocked)
        cascadeComposites(tick, newlyUnlocked)
        return true
    }

    public fun reset(achievementId: String) {
        val entry = progress(achievementId)
        entry.count = 0
        entry.unlocked = false
        entry.unlockedAtTick = -1L
        entry.timesUnlocked = 0
        entry.lastMilestonePercent = 0
        emit(AchievementEvent.Reset(achievementId))
    }

    public fun resetAll() {
        for (id in entries.keys.sorted()) reset(id)
        currentStreak = 0
        bestStreak = 0
        lastActiveDay = -1L
        totalEventsReported = 0L
        pendingRewards = AchievementReward()
        lifetimeRewards = AchievementReward()
    }

    public fun claimRewards(): AchievementReward {
        val claimed = pendingRewards
        pendingRewards = AchievementReward()
        return claimed
    }

    public fun totalPoints(): Int = entries.values.sumOf { it.definition.points }

    public fun earnedPoints(): Int = entries.values.filter { it.unlocked }.sumOf { it.definition.points }

    public fun completionFraction(): Float = if (entries.isEmpty()) 1f else unlocked().size.toFloat() / entries.size

    public fun nearestToCompletion(limit: Int = 5): List<AchievementProgress> {
        require(limit > 0) { "limit must be > 0, got $limit" }
        val byFraction =
            compareByDescending<AchievementProgress> { it.progressFraction() }.thenBy { it.definition.id }
        return entries.values
            .filter { !it.unlocked && it.isVisible() && it.count > 0 }
            .sortedWith(byFraction)
            .take(limit)
    }

    public fun recentlyUnlocked(limit: Int = 5): List<AchievementProgress> {
        require(limit > 0) { "limit must be > 0, got $limit" }
        val byTick = compareByDescending<AchievementProgress> { it.unlockedAtTick }.thenBy { it.definition.id }
        return entries.values
            .filter { it.timesUnlocked > 0 }
            .sortedWith(byTick)
            .take(limit)
    }

    public fun stats(): AchievementStats {
        val unlockedEntries = unlocked()
        return AchievementStats(
            total = entries.size,
            unlockedCount = unlockedEntries.size,
            hiddenUnlockedCount = unlockedEntries.count { it.definition.hidden },
            totalPoints = totalPoints(),
            earnedPoints = earnedPoints(),
            completionFraction = completionFraction(),
            currentStreak = currentStreak,
            bestStreak = bestStreak,
            totalEventsReported = totalEventsReported,
            lifetimeRewards = lifetimeRewards,
            unlocksByTier = AchievementTier.entries.associateWith { t -> unlockedEntries.count { it.definition.tier == t } },
            unlocksByCategory =
                AchievementCategory.entries.associateWith { c -> unlockedEntries.count { it.definition.category == c } },
        )
    }

    public fun displayLines(): List<String> =
        entries.values.sortedBy { it.definition.id }.map { entry ->
            val marker = if (entry.unlocked) "[x]" else "[ ]"
            val definition = entry.definition
            "$marker ${entry.displayTitle()} (${entry.count}/${definition.target}) - ${definition.points} pts"
        }

    /** Serialises progress/streaks/rewards ("ACH1;header;id|count|unlocked|tick|times;..."). Titles/items are not persisted. */
    public fun serialize(): String {
        val header =
            listOf(
                currentStreak,
                bestStreak,
                lastActiveDay,
                totalEventsReported,
                pendingRewards.experience,
                pendingRewards.currency,
                lifetimeRewards.experience,
                lifetimeRewards.currency,
            ).joinToString(",")
        val parts = mutableListOf("ACH1", header)
        for (entry in entries.values.sortedBy { it.definition.id }) {
            val flag = if (entry.unlocked) 1 else 0
            parts.add("${entry.definition.id}|${entry.count}|$flag|${entry.unlockedAtTick}|${entry.timesUnlocked}")
        }
        return parts.joinToString(";")
    }

    public fun deserialize(data: String) {
        if (data.isBlank()) return
        val parts = data.split(";")
        require(parts.size >= 2 && parts[0] == "ACH1") { "invalid achievement save data" }
        val header = parts[1].split(",").map { it.toLong() }
        require(header.size == 8) { "invalid achievement save header: ${parts[1]}" }
        currentStreak = header[0].toInt()
        bestStreak = header[1].toInt()
        lastActiveDay = header[2]
        totalEventsReported = header[3]
        pendingRewards = AchievementReward(experience = header[4].toInt(), currency = header[5].toInt())
        lifetimeRewards = AchievementReward(experience = header[6].toInt(), currency = header[7].toInt())
        for (part in parts.drop(2)) {
            val fields = part.split("|")
            require(fields.size == 5) { "invalid achievement save entry: $part" }
            val entry = progress(fields[0])
            entry.count = fields[1].toInt().coerceIn(0, entry.definition.target)
            entry.unlocked = fields[2] == "1"
            entry.unlockedAtTick = fields[3].toLong()
            entry.timesUnlocked = fields[4].toInt()
            entry.lastMilestonePercent =
                when {
                    entry.unlocked || entry.progressFraction() >= 0.75f -> 75
                    entry.progressFraction() >= 0.5f -> 50
                    entry.progressFraction() >= 0.25f -> 25
                    else -> 0
                }
        }
    }
}
