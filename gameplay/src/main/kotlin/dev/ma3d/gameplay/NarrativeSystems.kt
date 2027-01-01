package dev.ma3d.gameplay

import kotlin.math.abs
import kotlin.math.max

/**
 * Narrative depth for the flagship games: faction reputation with
 * propagation and decay, contextual barks, a consequence timeline that
 * quests/dialogue write to, and an advanced inventory layer (nested
 * containers, item condition/identification, audited transactions) on top
 * of the base [Inventory].
 *
 * Everything is deterministic and serialisable to plain maps so it rides
 * the existing save system; dialogue/quest engines stay the source of
 * events, these systems remember what the world thinks of the player.
 */

public enum class StandingTier {
    HATED,
    HOSTILE,
    UNFRIENDLY,
    NEUTRAL,
    FRIENDLY,
    HONOURED,
    REVERED,
    ;

    public companion object {
        public fun forScore(score: Float): StandingTier =
            when {
                score <= -75f -> HATED
                score <= -40f -> HOSTILE
                score <= -10f -> UNFRIENDLY
                score < 10f -> NEUTRAL
                score < 40f -> FRIENDLY
                score < 75f -> HONOURED
                else -> REVERED
            }
    }
}

public data class FactionDef(
    public val id: String,
    public val name: String,
    /** Relations: factionId -> -1 (enemies) .. 1 (allies). */
    public val relations: Map<String, Float> = emptyMap(),
    /** Standing drift toward 0 per game day (forgiveness / fading glory). */
    public val decayPerDay: Float = 0.5f,
) {
    init {
        require(id.isNotBlank() && name.isNotBlank()) { "faction id/name must not be blank" }
        require(relations.values.all { it in -1f..1f }) { "relations must be in [-1, 1]" }
        require(decayPerDay >= 0f) { "decay must be >= 0" }
    }
}

public data class StandingChange(
    public val factionId: String,
    public val oldScore: Float,
    public val newScore: Float,
    public val oldTier: StandingTier,
    public val newTier: StandingTier,
    public val reason: String,
) {
    public val tierChanged: Boolean get() = oldTier != newTier
}

/**
 * Player standing with every faction, -100..100. Changes propagate to
 * allied/enemy factions at reduced strength (helping the guild angers the
 * thieves), decay toward neutral over time, and gate dialogue/quest/shop
 * content through tier checks and price modifiers.
 */
public class ReputationSystem(
    factions: List<FactionDef>,
) {
    private val factionsById: Map<String, FactionDef> = factions.associateBy { it.id }
    private val scores = HashMap<String, Float>()
    private val history = mutableListOf<StandingChange>()

    init {
        require(factions.map { it.id }.distinct().size == factions.size) { "duplicate faction id" }
        for (faction in factions) scores[faction.id] = 0f
    }

    public fun factionIds(): List<String> = factionsById.keys.sorted()

    public fun score(factionId: String): Float {
        require(factionId in factionsById) { "unknown faction: $factionId" }
        return scores[factionId] ?: 0f
    }

    public fun tier(factionId: String): StandingTier = StandingTier.forScore(score(factionId))

    public fun isAtLeast(
        factionId: String,
        tier: StandingTier,
    ): Boolean = tier(factionId).ordinal >= tier.ordinal

    public fun isHostile(factionId: String): Boolean = tier(factionId).ordinal <= StandingTier.HOSTILE.ordinal

    /**
     * Applies [delta] to [factionId] and propagates through relations.
     * Returns every change (direct first, then propagated, id order).
     */
    public fun applyChange(
        factionId: String,
        delta: Float,
        reason: String,
        propagate: Boolean = true,
    ): List<StandingChange> {
        require(delta.isFinite()) { "delta must be finite" }
        val changes = mutableListOf<StandingChange>()
        changes.add(applyDirect(factionId, delta, reason))
        if (propagate) {
            val relations = factionsById.getValue(factionId).relations
            for ((otherId, relation) in relations.entries.sortedBy { it.key }) {
                if (otherId !in factionsById || relation == 0f) continue
                val propagated = delta * relation * PROPAGATION_FACTOR
                if (abs(propagated) < 0.01f) continue
                changes.add(applyDirect(otherId, propagated, "via $factionId: $reason"))
            }
        }
        history.addAll(changes)
        return changes
    }

    private fun applyDirect(
        factionId: String,
        delta: Float,
        reason: String,
    ): StandingChange {
        val old = score(factionId)
        val new = (old + delta).coerceIn(-100f, 100f)
        scores[factionId] = new
        return StandingChange(
            factionId,
            old,
            new,
            StandingTier.forScore(old),
            StandingTier.forScore(new),
            reason,
        )
    }

    /** Drifts every standing toward 0 by its decay rate. */
    public fun advanceDays(days: Float) {
        require(days >= 0f) { "days must be >= 0" }
        for ((id, faction) in factionsById) {
            val current = scores[id] ?: 0f
            val drift = faction.decayPerDay * days
            scores[id] =
                when {
                    current > 0f -> max(0f, current - drift)
                    current < 0f -> minOf(0f, current + drift)
                    else -> 0f
                }
        }
    }

    /** Shop price multiplier from standing: revered pays less, hated more. */
    public fun priceMultiplier(factionId: String): Float = 1f - score(factionId) / 100f * 0.25f

    public fun history(): List<StandingChange> = history.toList()

    public fun snapshot(): Map<String, String> = scores.entries.sortedBy { it.key }.associate { (id, value) -> id to value.toString() }

    public fun restore(snapshot: Map<String, String>) {
        for ((id, value) in snapshot) {
            if (id in factionsById) scores[id] = value.toFloat().coerceIn(-100f, 100f)
        }
    }

    private companion object {
        const val PROPAGATION_FACTOR: Float = 0.4f
    }
}

/** A recorded world consequence: who did what, when, and what it changed. */
public data class Consequence(
    public val id: String,
    public val day: Float,
    public val source: String,
    public val description: String,
    public val flagsSet: Set<String> = emptySet(),
    public val flagsCleared: Set<String> = emptySet(),
)

/**
 * Append-only consequence timeline shared by quests and dialogue: choices
 * set world flags, later content queries "did the player spare the
 * bandit?" without coupling quest graphs together. Flags can be checked
 * as-of a day for flashback/recap generation.
 */
public class ConsequenceTimeline {
    private val entries = mutableListOf<Consequence>()
    private val flags = LinkedHashSet<String>()

    public fun record(consequence: Consequence) {
        require(entries.none { it.id == consequence.id }) {
            "duplicate consequence id: ${consequence.id}"
        }
        entries.add(consequence)
        flags.addAll(consequence.flagsSet)
        flags.removeAll(consequence.flagsCleared)
    }

    public fun hasFlag(flag: String): Boolean = flag in flags

    public fun flags(): Set<String> = flags.toSet()

    public fun entries(): List<Consequence> = entries.toList()

    public fun entriesFrom(source: String): List<Consequence> = entries.filter { it.source == source }

    public fun entriesBetween(
        fromDay: Float,
        toDay: Float,
    ): List<Consequence> = entries.filter { it.day in fromDay..toDay }

    /** Flag state reconstructed as of [day] (inclusive). */
    public fun flagsAsOf(day: Float): Set<String> {
        val result = LinkedHashSet<String>()
        for (entry in entries.filter { it.day <= day }.sortedBy { it.day }) {
            result.addAll(entry.flagsSet)
            result.removeAll(entry.flagsCleared)
        }
        return result
    }

    /** Human-readable recap lines for a journal "story so far" page. */
    public fun recapLines(): List<String> = entries.sortedBy { it.day }.map { "Day ${it.day.toInt()}: ${it.description}" }

    public fun snapshot(): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map["count"] = entries.size.toString()
        entries.forEachIndexed { index, entry ->
            map["$index.id"] = entry.id
            map["$index.day"] = entry.day.toString()
            map["$index.source"] = entry.source
            map["$index.description"] = entry.description
            map["$index.set"] = entry.flagsSet.sorted().joinToString(",")
            map["$index.cleared"] = entry.flagsCleared.sorted().joinToString(",")
        }
        return map
    }

    public fun restore(snapshot: Map<String, String>) {
        entries.clear()
        flags.clear()
        val count = snapshot["count"]?.toIntOrNull() ?: 0
        for (index in 0 until count) {
            val id = snapshot["$index.id"] ?: continue
            record(
                Consequence(
                    id = id,
                    day = snapshot["$index.day"]?.toFloatOrNull() ?: 0f,
                    source = snapshot["$index.source"] ?: "",
                    description = snapshot["$index.description"] ?: "",
                    flagsSet =
                        snapshot["$index.set"]
                            ?.split(",")
                            ?.filter { it.isNotEmpty() }
                            ?.toSet() ?: emptySet(),
                    flagsCleared =
                        snapshot["$index.cleared"]
                            ?.split(",")
                            ?.filter { it.isNotEmpty() }
                            ?.toSet() ?: emptySet(),
                ),
            )
        }
    }
}

public enum class BarkTrigger {
    SAW_PLAYER,
    LOST_PLAYER,
    TOOK_DAMAGE,
    ALLY_DOWN,
    RELOADING,
    GRENADE,
    IDLE,
    FLEEING,
    VICTORY,
    SEARCHING,
}

public data class BarkLine(
    public val trigger: BarkTrigger,
    /** Localisation key; the text table resolves it per language. */
    public val textKey: String,
    public val priority: Int = 0,
    public val cooldownSeconds: Float = 8f,
    /** Optional world flag that must be set for this line to be eligible. */
    public val requiredFlag: String? = null,
) {
    init {
        require(textKey.isNotBlank()) { "bark text key must not be blank" }
        require(cooldownSeconds >= 0f) { "cooldown must be >= 0" }
    }
}

public data class BarkEvent(
    public val speakerId: Int,
    public val trigger: BarkTrigger,
    public val textKey: String,
    public val time: Float,
)

/**
 * Contextual one-liners ("barks") with per-speaker and global cooldowns,
 * priority arbitration within a frame, and no-repeat rotation so a squad
 * does not chant the same line. Selection is deterministic given the rng.
 */
public class BarkSystem(
    lines: List<BarkLine>,
    public val globalCooldownSeconds: Float = 1.2f,
) {
    private val linesByTrigger: Map<BarkTrigger, List<BarkLine>> =
        lines.groupBy { it.trigger }
    private val lastSpokenAt = HashMap<Pair<Int, BarkTrigger>, Float>()
    private val lastLineBySpeaker = HashMap<Int, String>()
    private var lastGlobalAt: Float = Float.NEGATIVE_INFINITY
    private val pending = mutableListOf<Triple<Int, BarkTrigger, Set<String>>>()

    public fun queue(
        speakerId: Int,
        trigger: BarkTrigger,
        worldFlags: Set<String> = emptySet(),
    ) {
        pending.add(Triple(speakerId, trigger, worldFlags))
    }

    /**
     * Resolves queued barks at [time]: highest priority eligible line wins,
     * at most one bark per global cooldown window. Returns spoken events.
     */
    public fun update(
        time: Float,
        rng: DeterministicRng,
    ): List<BarkEvent> {
        if (pending.isEmpty()) return emptyList()
        if (time - lastGlobalAt < globalCooldownSeconds) return emptyList()
        val queued = pending.toList()
        pending.clear()

        data class Candidate(
            val speakerId: Int,
            val line: BarkLine,
        )
        val candidates = mutableListOf<Candidate>()
        for ((speakerId, trigger, flags) in queued) {
            val lines = linesByTrigger[trigger] ?: continue
            val eligible =
                lines.filter { line ->
                    (line.requiredFlag == null || line.requiredFlag in flags) &&
                        time - (lastSpokenAt[speakerId to trigger] ?: Float.NEGATIVE_INFINITY) >=
                        line.cooldownSeconds
                }
            if (eligible.isEmpty()) continue
            val fresh = eligible.filter { it.textKey != lastLineBySpeaker[speakerId] }
            val pool = if (fresh.isEmpty()) eligible else fresh
            val topPriority = pool.maxOf { it.priority }
            val top = pool.filter { it.priority == topPriority }
            candidates.add(Candidate(speakerId, top[rng.nextInt(top.size)]))
        }
        if (candidates.isEmpty()) return emptyList()
        val winner =
            candidates
                .sortedWith(
                    compareByDescending<Candidate> { it.line.priority }.thenBy { it.speakerId },
                ).first()
        lastGlobalAt = time
        lastSpokenAt[winner.speakerId to winner.line.trigger] = time
        lastLineBySpeaker[winner.speakerId] = winner.line.textKey
        return listOf(BarkEvent(winner.speakerId, winner.line.trigger, winner.line.textKey, time))
    }

    public fun reset() {
        pending.clear()
        lastSpokenAt.clear()
        lastLineBySpeaker.clear()
        lastGlobalAt = Float.NEGATIVE_INFINITY
    }
}

/** Per-instance item state the base stacks do not carry. */
public data class ItemInstance(
    public val instanceId: Long,
    public val itemId: String,
    /** 0..1 condition; 0 = broken. */
    public var condition: Float = 1f,
    public var identified: Boolean = true,
    public var charges: Int = -1,
    public val customName: String? = null,
) {
    init {
        require(condition in 0f..1f) { "condition must be in [0, 1]" }
    }

    public val isBroken: Boolean get() = condition <= 0f

    /** Effective value scaled by condition (unidentified = gamble price). */
    public fun effectiveValue(definition: ItemDef): Int {
        val conditionFactor = 0.25f + 0.75f * condition
        val identifiedFactor = if (identified) 1f else 0.5f
        return (definition.value * conditionFactor * identifiedFactor).toInt()
    }

    public fun displayName(definition: ItemDef): String =
        when {
            customName != null -> customName
            !identified -> "Unidentified ${definition.rarity.name.lowercase()} item"
            isBroken -> "${definition.name} (broken)"
            condition < 0.35f -> "${definition.name} (worn)"
            else -> definition.name
        }
}

public data class InventoryTransaction(
    public val sequence: Long,
    public val kind: String,
    public val itemId: String,
    public val count: Int,
    public val detail: String,
)

/**
 * Advanced inventory layer: nested containers (bags inside bags, with
 * cycle protection), unique item instances with condition/identification,
 * search/filter/sort views, and an audited transaction log that makes
 * duping bugs and economy exploits traceable.
 */
public class AdvancedInventory(
    public val database: ItemDatabase,
    public val name: String = "backpack",
    public val slotCapacity: Int = 40,
) {
    private val stacks = mutableListOf<ItemStack>()
    private val instances = LinkedHashMap<Long, ItemInstance>()
    private val containers = LinkedHashMap<String, AdvancedInventory>()
    private val transactions = mutableListOf<InventoryTransaction>()
    private var nextSequence: Long = 1L
    private var nextInstanceId: Long = 1L

    init {
        require(slotCapacity > 0) { "slotCapacity must be > 0" }
    }

    private fun log(
        kind: String,
        itemId: String,
        count: Int,
        detail: String,
    ) {
        transactions.add(InventoryTransaction(nextSequence++, kind, itemId, count, detail))
    }

    public fun transactions(): List<InventoryTransaction> = transactions.toList()

    public fun stacks(): List<ItemStack> = stacks.toList()

    public fun instances(): List<ItemInstance> = instances.values.toList()

    public fun addStack(
        itemId: String,
        count: Int,
    ): Int {
        require(count > 0) { "count must be > 0" }
        val definition = database.get(itemId)
        var remaining = count
        for (i in stacks.indices) {
            if (remaining == 0) break
            val stack = stacks[i]
            if (stack.itemId != itemId) continue
            val room = definition.maxStack - stack.count
            val moved = minOf(room, remaining)
            if (moved > 0) {
                stacks[i] = ItemStack(itemId, stack.count + moved)
                remaining -= moved
            }
        }
        while (remaining > 0 && stacks.size + instances.size < slotCapacity) {
            val moved = minOf(definition.maxStack, remaining)
            stacks.add(ItemStack(itemId, moved))
            remaining -= moved
        }
        val added = count - remaining
        if (added > 0) log("add", itemId, added, name)
        return added
    }

    public fun removeStack(
        itemId: String,
        count: Int,
    ): Int {
        require(count > 0) { "count must be > 0" }
        var remaining = count
        var i = stacks.size - 1
        while (i >= 0 && remaining > 0) {
            val stack = stacks[i]
            if (stack.itemId == itemId) {
                val taken = minOf(stack.count, remaining)
                remaining -= taken
                if (taken == stack.count) {
                    stacks.removeAt(i)
                } else {
                    stacks[i] = ItemStack(itemId, stack.count - taken)
                }
            }
            i--
        }
        val removed = count - remaining
        if (removed > 0) log("remove", itemId, removed, name)
        return removed
    }

    public fun countOf(itemId: String): Int =
        stacks.filter { it.itemId == itemId }.sumOf { it.count } +
            instances.values.count { it.itemId == itemId } +
            containers.values.sumOf { it.countOf(itemId) }

    /** Adds a unique instance (equipment, quest item); returns it or null if full. */
    public fun addInstance(
        itemId: String,
        condition: Float = 1f,
        identified: Boolean = true,
        charges: Int = -1,
        customName: String? = null,
    ): ItemInstance? {
        database.get(itemId)
        if (stacks.size + instances.size >= slotCapacity) return null
        val instance =
            ItemInstance(nextInstanceId++, itemId, condition, identified, charges, customName)
        instances[instance.instanceId] = instance
        log("add-instance", itemId, 1, name)
        return instance
    }

    public fun removeInstance(instanceId: Long): ItemInstance? {
        val removed = instances.remove(instanceId) ?: return null
        log("remove-instance", removed.itemId, 1, name)
        return removed
    }

    /** Nests a container; rejects cycles and self-nesting. */
    public fun addContainer(container: AdvancedInventory): Boolean {
        if (container === this) return false
        if (container.containsTransitively(this)) return false
        if (container.name in containers) return false
        containers[container.name] = container
        log("add-container", container.name, 1, name)
        return true
    }

    private fun containsTransitively(target: AdvancedInventory): Boolean =
        containers.values.any { it === target || it.containsTransitively(target) }

    public fun container(name: String): AdvancedInventory? = containers[name]

    public fun containerNames(): List<String> = containers.keys.sorted()

    /** Total weight including nested containers (contents + own stacks). */
    public fun totalWeight(): Float {
        var sum = 0f
        for (stack in stacks) sum += database.get(stack.itemId).weight * stack.count
        for (instance in instances.values) sum += database.get(instance.itemId).weight
        for (container in containers.values) sum += container.totalWeight()
        return sum
    }

    public fun totalValue(): Int {
        var sum = 0
        for (stack in stacks) sum += database.get(stack.itemId).value * stack.count
        for (instance in instances.values) {
            sum += instance.effectiveValue(database.get(instance.itemId))
        }
        for (container in containers.values) sum += container.totalValue()
        return sum
    }

    /** Search stacks+instances by name/tag substring (inventory UI filter). */
    public fun search(query: String): List<String> {
        val needle = query.lowercase()
        val results = mutableListOf<String>()
        for (stack in stacks) {
            val definition = database.get(stack.itemId)
            if (definition.name.lowercase().contains(needle) ||
                definition.tags.any { it.lowercase().contains(needle) }
            ) {
                results.add("${definition.name} x${stack.count}")
            }
        }
        for (instance in instances.values) {
            val definition = database.get(instance.itemId)
            val display = instance.displayName(definition)
            if (display.lowercase().contains(needle)) results.add(display)
        }
        for (container in containers.values) results.addAll(container.search(query))
        return results
    }

    /** Sorts stacks by rarity (desc), then name; merges same-item stacks. */
    public fun sortAndMerge() {
        val totals = LinkedHashMap<String, Int>()
        for (stack in stacks) totals[stack.itemId] = (totals[stack.itemId] ?: 0) + stack.count
        stacks.clear()
        val sortedIds =
            totals.keys.sortedWith(
                compareByDescending<String> { database.get(it).rarity.ordinal }
                    .thenBy { database.get(it).name },
            )
        for (itemId in sortedIds) {
            var remaining = totals.getValue(itemId)
            val maxStack = database.get(itemId).maxStack
            while (remaining > 0) {
                val moved = minOf(maxStack, remaining)
                stacks.add(ItemStack(itemId, moved))
                remaining -= moved
            }
        }
        log("sort", "", stacks.size, name)
    }

    /** Damages every instance (fall, fire, acid); returns newly broken ids. */
    public fun damageAllInstances(amount: Float): List<Long> {
        require(amount >= 0f) { "amount must be >= 0" }
        val broken = mutableListOf<Long>()
        for (instance in instances.values) {
            val wasBroken = instance.isBroken
            instance.condition = (instance.condition - amount).coerceIn(0f, 1f)
            if (!wasBroken && instance.isBroken) broken.add(instance.instanceId)
        }
        if (broken.isNotEmpty()) log("damage", "", broken.size, name)
        return broken
    }

    /** Identifies all unidentified instances; returns how many. */
    public fun identifyAll(): Int {
        var count = 0
        for (instance in instances.values) {
            if (!instance.identified) {
                instance.identified = true
                count++
            }
        }
        return count
    }
}
