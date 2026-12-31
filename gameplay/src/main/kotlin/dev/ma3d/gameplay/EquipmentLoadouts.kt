package dev.ma3d.gameplay

import kotlin.math.max
import kotlin.math.min

/**
 * Advanced equipment layer on top of [Inventory]/[ItemDef]: per-instance gear
 * with durability, sockets/gems, affixes, set bonuses, requirements,
 * encumbrance tiers, loadout snapshots and deterministic item comparison.
 *
 * The base inventory tracks stacks of item definitions; this layer tracks
 * unique gear instances (the sword you socketed is not interchangeable with
 * a fresh copy). Everything is deterministic: affix rolls come from a seeded
 * [DeterministicRng], iteration is sorted by id/slot, and stat aggregation
 * applies flat, then percent-add, then percent-multiply like [Attribute].
 *
 * A single rolled bonus on a gear instance, e.g. +12 strength.
 */
public data class GearAffix(
    public val stat: String,
    public val kind: ModifierKind,
    public val value: Float,
    public val tier: Int = 1,
) {
    init {
        require(stat.isNotBlank()) { "affix stat must not be blank" }
        require(value.isFinite()) { "affix value must be finite" }
        require(tier >= 1) { "affix tier must be >= 1, got $tier" }
    }

    public fun describe(): String {
        val sign = if (value >= 0f) "+" else ""
        val suffix = if (kind == ModifierKind.FLAT) "" else "%"
        val shown = if (kind == ModifierKind.FLAT) value else value * 100f
        return "$sign${formatTrimmed(shown)}$suffix $stat"
    }
}

private fun formatTrimmed(value: Float): String {
    val rounded = kotlin.math.round(value * 10f) / 10f
    return if (rounded == kotlin.math.floor(rounded)) {
        rounded.toInt().toString()
    } else {
        rounded.toString()
    }
}

/** A gem that can be socketed into gear; colour gates which sockets accept it. */
public enum class GemColour { RED, BLUE, GREEN, PRISMATIC }

public data class GemDef(
    public val id: String,
    public val colour: GemColour,
    public val affixes: List<GearAffix>,
    public val requiredLevel: Int = 1,
) {
    init {
        require(id.isNotBlank()) { "gem id must not be blank" }
        require(affixes.isNotEmpty()) { "gem $id must grant at least one affix" }
        require(requiredLevel >= 1) { "requiredLevel must be >= 1" }
    }
}

/** Requirements a character must meet to equip a piece of gear. */
public data class EquipRequirements(
    public val level: Int = 1,
    public val attributes: Map<String, Float> = emptyMap(),
    public val classes: Set<String> = emptySet(),
) {
    init {
        require(level >= 1) { "required level must be >= 1" }
    }

    /** Names of unmet requirements, in deterministic order; empty when equippable. */
    public fun unmet(
        characterLevel: Int,
        attributes: Map<String, Float>,
        characterClass: String?,
    ): List<String> {
        val missing = mutableListOf<String>()
        if (characterLevel < level) missing += "level $level"
        for ((stat, needed) in attributes.entries.sortedBy { it.key }) {
            if ((attributes[stat] ?: 0f) < needed) missing += "$stat ${formatTrimmed(needed)}"
        }
        if (classes.isNotEmpty() && characterClass !in classes) {
            missing += "class ${classes.sorted().joinToString("/")}"
        }
        return missing
    }

    public fun isMet(
        characterLevel: Int,
        attributes: Map<String, Float>,
        characterClass: String?,
    ): Boolean = unmet(characterLevel, attributes, characterClass).isEmpty()
}

/**
 * A unique piece of gear. Durability wears with use; at zero the item is
 * broken and grants no stats until repaired. Sockets hold gem ids resolved
 * through a [GemDatabase] when stats are aggregated.
 */
public class GearInstance(
    public val instanceId: Long,
    public val itemId: String,
    public val slot: EquipSlot,
    public val baseStats: Map<String, Float> = emptyMap(),
    public val affixes: List<GearAffix> = emptyList(),
    public val setId: String? = null,
    public val socketColours: List<GemColour> = emptyList(),
    public val requirements: EquipRequirements = EquipRequirements(),
    public val maxDurability: Int = 100,
    durability: Int = maxDurability,
    public val twoHanded: Boolean = false,
) {
    public var durability: Int = durability.coerceIn(0, maxDurability)
        private set

    private val socketedGems: MutableList<String?> = MutableList(socketColours.size) { null }

    init {
        require(itemId.isNotBlank()) { "itemId must not be blank" }
        require(maxDurability > 0) { "maxDurability must be > 0" }
        require(baseStats.values.all { it.isFinite() }) { "base stats must be finite" }
    }

    public val isBroken: Boolean get() = durability <= 0
    public val durabilityFraction: Float get() = durability.toFloat() / maxDurability.toFloat()
    public val socketCount: Int get() = socketColours.size
    public val filledSockets: Int get() = socketedGems.count { it != null }

    public fun gemInSocket(index: Int): String? {
        require(index in socketedGems.indices) { "socket index out of range: $index" }
        return socketedGems[index]
    }

    public fun socketedGemIds(): List<String> = socketedGems.filterNotNull()

    /**
     * Sockets [gem] into the first compatible empty socket (matching colour
     * or prismatic on either side). Returns the socket index, or -1.
     */
    public fun socketGem(gem: GemDef): Int {
        for (index in socketColours.indices) {
            if (socketedGems[index] != null) continue
            val colour = socketColours[index]
            if (colour == gem.colour || colour == GemColour.PRISMATIC || gem.colour == GemColour.PRISMATIC) {
                socketedGems[index] = gem.id
                return index
            }
        }
        return -1
    }

    /** Removes and returns the gem id in [index], or null if it was empty. */
    public fun unsocketGem(index: Int): String? {
        require(index in socketedGems.indices) { "socket index out of range: $index" }
        val previous = socketedGems[index]
        socketedGems[index] = null
        return previous
    }

    /** Wears the item down; returns true on the hit that breaks it. */
    public fun wear(amount: Int = 1): Boolean {
        require(amount >= 0) { "wear amount must be >= 0" }
        if (isBroken) return false
        durability = max(0, durability - amount)
        return isBroken
    }

    /** Repairs up to full; returns durability points restored. */
    public fun repair(amount: Int = maxDurability): Int {
        require(amount >= 0) { "repair amount must be >= 0" }
        val before = durability
        durability = min(maxDurability, durability + amount)
        return durability - before
    }

    /** Repair cost in gold, scaled by missing durability and rarity factor. */
    public fun repairCost(goldPerPoint: Float = 0.5f): Int {
        require(goldPerPoint.isFinite() && goldPerPoint >= 0f) { "goldPerPoint must be >= 0" }
        return kotlin.math.ceil((maxDurability - durability) * goldPerPoint).toInt()
    }

    /** All affixes including socketed gems; empty while broken. */
    public fun effectiveAffixes(gems: GemDatabase): List<GearAffix> {
        if (isBroken) return emptyList()
        val all = affixes.toMutableList()
        for (gemId in socketedGemIds()) {
            gems.find(gemId)?.let { all += it.affixes }
        }
        return all
    }

    public fun effectiveBaseStats(): Map<String, Float> = if (isBroken) emptyMap() else baseStats

    /** Deterministic one-line summary for tooltips/logs. */
    public fun describe(gems: GemDatabase): String {
        val parts = mutableListOf<String>()
        for ((stat, value) in effectiveBaseStats().entries.sortedBy { it.key }) {
            parts += "+${formatTrimmed(value)} $stat"
        }
        parts += effectiveAffixes(gems).map { it.describe() }
        if (setId != null) parts += "set:$setId"
        if (isBroken) parts += "BROKEN"
        return "$itemId [${parts.joinToString(", ")}] dur=$durability/$maxDurability"
    }

    public fun copyInstance(newInstanceId: Long = instanceId): GearInstance {
        val copy =
            GearInstance(
                instanceId = newInstanceId,
                itemId = itemId,
                slot = slot,
                baseStats = baseStats.toMap(),
                affixes = affixes.toList(),
                setId = setId,
                socketColours = socketColours.toList(),
                requirements = requirements,
                maxDurability = maxDurability,
                durability = durability,
                twoHanded = twoHanded,
            )
        for (index in socketedGems.indices) {
            copy.socketedGems[index] = socketedGems[index]
        }
        return copy
    }
}

/** Registry of gem definitions. */
public class GemDatabase(
    definitions: List<GemDef> = emptyList(),
) {
    private val gems: MutableMap<String, GemDef> = mutableMapOf()

    init {
        for (definition in definitions) register(definition)
    }

    public fun register(definition: GemDef): GemDef {
        require(definition.id !in gems) { "duplicate gem id: ${definition.id}" }
        gems[definition.id] = definition
        return definition
    }

    public fun get(id: String): GemDef = gems[id] ?: throw IllegalArgumentException("unknown gem id: $id")

    public fun find(id: String): GemDef? = gems[id]

    public fun all(): List<GemDef> = gems.values.sortedBy { it.id }
}

/** A set bonus tier: wearing at least [pieces] of [setId] grants [affixes]. */
public data class SetBonusTier(
    public val setId: String,
    public val pieces: Int,
    public val affixes: List<GearAffix>,
) {
    init {
        require(pieces >= 2) { "set bonus needs at least 2 pieces" }
        require(affixes.isNotEmpty()) { "set bonus must grant affixes" }
    }
}

/** Registry of set bonus tiers, evaluated against a worn-gear snapshot. */
public class SetBonusRegistry(
    tiers: List<SetBonusTier> = emptyList(),
) {
    private val tiers: MutableList<SetBonusTier> = tiers.toMutableList()

    public fun register(tier: SetBonusTier) {
        require(tiers.none { it.setId == tier.setId && it.pieces == tier.pieces }) {
            "duplicate set tier ${tier.setId}/${tier.pieces}"
        }
        tiers += tier
    }

    /** Piece counts per set among [worn] (broken pieces still count as worn). */
    public fun pieceCounts(worn: Collection<GearInstance>): Map<String, Int> {
        val counts = sortedMapOf<String, Int>()
        for (gear in worn) {
            val setId = gear.setId ?: continue
            counts[setId] = (counts[setId] ?: 0) + 1
        }
        return counts
    }

    /** Active tiers for [worn], sorted by set id then piece count. */
    public fun activeTiers(worn: Collection<GearInstance>): List<SetBonusTier> {
        val counts = pieceCounts(worn)
        return tiers
            .filter { (counts[it.setId] ?: 0) >= it.pieces }
            .sortedWith(compareBy({ it.setId }, { it.pieces }))
    }

    public fun activeAffixes(worn: Collection<GearInstance>): List<GearAffix> = activeTiers(worn).flatMap { it.affixes }

    /** Pieces still needed for the next tier of [setId], or null when maxed/unknown. */
    public fun piecesToNextTier(
        setId: String,
        worn: Collection<GearInstance>,
    ): Int? {
        val wornCount = pieceCounts(worn)[setId] ?: 0
        val next = tiers.filter { it.setId == setId && it.pieces > wornCount }.minByOrNull { it.pieces }
        return next?.let { it.pieces - wornCount }
    }
}

public enum class EncumbranceTier { UNBURDENED, LIGHT, MEDIUM, HEAVY, OVERLOADED }

/** Weight thresholds as fractions of carrying capacity, with speed factors. */
public object Encumbrance {
    public fun tierFor(
        carriedWeight: Float,
        capacity: Float,
    ): EncumbranceTier {
        require(capacity > 0f && capacity.isFinite()) { "capacity must be > 0" }
        require(carriedWeight.isFinite() && carriedWeight >= 0f) { "carriedWeight must be >= 0" }
        val fraction = carriedWeight / capacity
        return when {
            fraction > 1f -> EncumbranceTier.OVERLOADED
            fraction > 0.75f -> EncumbranceTier.HEAVY
            fraction > 0.5f -> EncumbranceTier.MEDIUM
            fraction > 0.25f -> EncumbranceTier.LIGHT
            else -> EncumbranceTier.UNBURDENED
        }
    }

    public fun speedFactor(tier: EncumbranceTier): Float =
        when (tier) {
            EncumbranceTier.UNBURDENED -> 1f
            EncumbranceTier.LIGHT -> 0.95f
            EncumbranceTier.MEDIUM -> 0.85f
            EncumbranceTier.HEAVY -> 0.65f
            EncumbranceTier.OVERLOADED -> 0.25f
        }

    public fun staminaDrainFactor(tier: EncumbranceTier): Float =
        when (tier) {
            EncumbranceTier.UNBURDENED -> 1f
            EncumbranceTier.LIGHT -> 1.1f
            EncumbranceTier.MEDIUM -> 1.35f
            EncumbranceTier.HEAVY -> 1.8f
            EncumbranceTier.OVERLOADED -> 3f
        }
}

public sealed interface EquipResult {
    public data class Equipped(
        public val replaced: GearInstance?,
        public val alsoUnequipped: GearInstance?,
    ) : EquipResult

    public data class Rejected(
        public val reasons: List<String>,
    ) : EquipResult
}

/**
 * Worn gear for one character: one instance per slot, two-handed weapons
 * evict the off-hand (and vice versa), requirements gate equipping, and
 * [aggregateStats] folds base stats + affixes + gems + set bonuses over a
 * character's base attributes.
 */
public class EquipmentSet(
    public val gems: GemDatabase = GemDatabase(),
    public val setBonuses: SetBonusRegistry = SetBonusRegistry(),
) {
    private val worn: MutableMap<EquipSlot, GearInstance> = mutableMapOf()

    public fun equipped(slot: EquipSlot): GearInstance? = worn[slot]

    public fun wornGear(): List<GearInstance> = worn.entries.sortedBy { it.key.ordinal }.map { it.value }

    public fun isEquipped(instanceId: Long): Boolean = worn.values.any { it.instanceId == instanceId }

    public fun equip(
        gear: GearInstance,
        characterLevel: Int = Int.MAX_VALUE,
        attributes: Map<String, Float> = emptyMap(),
        characterClass: String? = null,
    ): EquipResult {
        val unmet = gear.requirements.unmet(characterLevel, attributes, characterClass)
        if (unmet.isNotEmpty()) return EquipResult.Rejected(unmet)
        if (isEquipped(gear.instanceId)) {
            return EquipResult.Rejected(listOf("already equipped"))
        }
        var alsoUnequipped: GearInstance? = null
        if (gear.twoHanded && gear.slot == EquipSlot.MAIN_HAND) {
            alsoUnequipped = worn.remove(EquipSlot.OFF_HAND)
        }
        if (gear.slot == EquipSlot.OFF_HAND) {
            val mainHand = worn[EquipSlot.MAIN_HAND]
            if (mainHand != null && mainHand.twoHanded) {
                alsoUnequipped = worn.remove(EquipSlot.MAIN_HAND)
            }
        }
        val replaced = worn.put(gear.slot, gear)
        return EquipResult.Equipped(replaced, alsoUnequipped)
    }

    public fun unequip(slot: EquipSlot): GearInstance? = worn.remove(slot)

    public fun unequipAll(): List<GearInstance> {
        val removed = wornGear()
        worn.clear()
        return removed
    }

    /** Wears every worn piece (combat tick); returns pieces that just broke. */
    public fun wearAll(amount: Int = 1): List<GearInstance> = wornGear().filter { it.wear(amount) }

    public fun brokenPieces(): List<GearInstance> = wornGear().filter { it.isBroken }

    public fun totalRepairCost(goldPerPoint: Float = 0.5f): Int = wornGear().sumOf { it.repairCost(goldPerPoint) }

    /**
     * Final attribute values: base, plus flat affixes/base stats, scaled by
     * percent-add, then each percent-multiply in deterministic order.
     */
    public fun aggregateStats(baseAttributes: Map<String, Float>): Map<String, Float> {
        val flat = sortedMapOf<String, Float>()
        val percentAdd = sortedMapOf<String, Float>()
        val percentMultiply = sortedMapOf<String, MutableList<Float>>()

        fun addAffix(affix: GearAffix) {
            when (affix.kind) {
                ModifierKind.FLAT -> flat[affix.stat] = (flat[affix.stat] ?: 0f) + affix.value
                ModifierKind.PERCENT_ADD ->
                    percentAdd[affix.stat] = (percentAdd[affix.stat] ?: 0f) + affix.value
                ModifierKind.PERCENT_MULTIPLY ->
                    percentMultiply.getOrPut(affix.stat) { mutableListOf() } += affix.value
            }
        }
        for (gear in wornGear()) {
            for ((stat, value) in gear.effectiveBaseStats()) {
                flat[stat] = (flat[stat] ?: 0f) + value
            }
            for (affix in gear.effectiveAffixes(gems)) addAffix(affix)
        }
        for (affix in setBonuses.activeAffixes(wornGear())) addAffix(affix)

        val stats = (baseAttributes.keys + flat.keys + percentAdd.keys + percentMultiply.keys).toSortedSet()
        val result = sortedMapOf<String, Float>()
        for (stat in stats) {
            var value = (baseAttributes[stat] ?: 0f) + (flat[stat] ?: 0f)
            value *= 1f + (percentAdd[stat] ?: 0f)
            for (factor in percentMultiply[stat].orEmpty()) {
                value *= 1f + factor
            }
            result[stat] = value
        }
        return result
    }

    /** Applies [aggregateStats] into a [StatBlock] as modifiers from one source. */
    public fun applyToStatBlock(
        block: StatBlock,
        source: String = "equipment",
    ) {
        block.removeModifiersFrom(source)
        val aggregated = aggregateStats(emptyMap())
        for ((stat, value) in aggregated) {
            if (value == 0f) continue
            if (block.find(stat) == null) block.define(stat, 0f)
            block.addModifier(stat, StatModifier(source, ModifierKind.FLAT, value))
        }
    }

    /** Snapshot of slot -> instanceId, for save games and loadouts. */
    public fun snapshotIds(): Map<EquipSlot, Long> = worn.entries.sortedBy { it.key.ordinal }.associate { it.key to it.value.instanceId }
}

/** A named loadout: which instance ids belong in which slots. */
public data class Loadout(
    public val name: String,
    public val assignments: Map<EquipSlot, Long>,
) {
    init {
        require(name.isNotBlank()) { "loadout name must not be blank" }
    }

    public companion object {
        public fun capture(
            name: String,
            equipment: EquipmentSet,
        ): Loadout = Loadout(name, equipment.snapshotIds())
    }
}

public data class LoadoutApplyReport(
    public val equipped: List<EquipSlot>,
    public val missingInstanceIds: List<Long>,
    public val rejected: Map<EquipSlot, List<String>>,
)

/** Applies [loadout] to [equipment], resolving instances from [available]. */
public fun applyLoadout(
    loadout: Loadout,
    equipment: EquipmentSet,
    available: Collection<GearInstance>,
    characterLevel: Int = Int.MAX_VALUE,
    attributes: Map<String, Float> = emptyMap(),
    characterClass: String? = null,
): LoadoutApplyReport {
    val byId = available.associateBy { it.instanceId }
    val equippedSlots = mutableListOf<EquipSlot>()
    val missing = mutableListOf<Long>()
    val rejected = mutableMapOf<EquipSlot, List<String>>()
    equipment.unequipAll()
    for ((slot, instanceId) in loadout.assignments.entries.sortedBy { it.key.ordinal }) {
        val gear = byId[instanceId]
        if (gear == null) {
            missing += instanceId
            continue
        }
        when (val result = equipment.equip(gear, characterLevel, attributes, characterClass)) {
            is EquipResult.Equipped -> equippedSlots += slot
            is EquipResult.Rejected -> rejected[slot] = result.reasons
        }
    }
    return LoadoutApplyReport(equippedSlots, missing, rejected)
}

/** Per-stat delta between two gear pieces, for compare tooltips. */
public data class GearComparison(
    public val statDeltas: Map<String, Float>,
    public val candidateScore: Float,
    public val currentScore: Float,
) {
    public val isUpgrade: Boolean get() = candidateScore > currentScore
    public val scoreDelta: Float get() = candidateScore - currentScore

    public fun describe(): String {
        val lines =
            statDeltas.entries.sortedBy { it.key }.map { (stat, delta) ->
                val sign = if (delta >= 0f) "+" else ""
                "$sign${formatTrimmed(delta)} $stat"
            }
        return lines.joinToString(", ")
    }
}

/**
 * Scores gear by weighted stats (percent affixes valued against a reference
 * base of 100) and diffs a candidate against the currently worn piece.
 */
public object GearScoring {
    public fun score(
        gear: GearInstance,
        gems: GemDatabase,
        weights: Map<String, Float> = emptyMap(),
    ): Float {
        var total = 0f
        for ((stat, value) in gear.effectiveBaseStats()) {
            total += value * (weights[stat] ?: 1f)
        }
        for (affix in gear.effectiveAffixes(gems)) {
            val weight = weights[affix.stat] ?: 1f
            total +=
                when (affix.kind) {
                    ModifierKind.FLAT -> affix.value * weight
                    ModifierKind.PERCENT_ADD, ModifierKind.PERCENT_MULTIPLY -> affix.value * 100f * weight
                }
        }
        return total
    }

    public fun compare(
        candidate: GearInstance,
        current: GearInstance?,
        gems: GemDatabase,
        weights: Map<String, Float> = emptyMap(),
    ): GearComparison {
        fun flatStats(gear: GearInstance?): Map<String, Float> {
            if (gear == null) return emptyMap()
            val stats = sortedMapOf<String, Float>()
            for ((stat, value) in gear.effectiveBaseStats()) {
                stats[stat] = (stats[stat] ?: 0f) + value
            }
            for (affix in gear.effectiveAffixes(gems)) {
                val flatValue =
                    when (affix.kind) {
                        ModifierKind.FLAT -> affix.value
                        ModifierKind.PERCENT_ADD, ModifierKind.PERCENT_MULTIPLY -> affix.value * 100f
                    }
                stats[affix.stat] = (stats[affix.stat] ?: 0f) + flatValue
            }
            return stats
        }
        val candidateStats = flatStats(candidate)
        val currentStats = flatStats(current)
        val deltas = sortedMapOf<String, Float>()
        for (stat in (candidateStats.keys + currentStats.keys).toSortedSet()) {
            val delta = (candidateStats[stat] ?: 0f) - (currentStats[stat] ?: 0f)
            if (delta != 0f) deltas[stat] = delta
        }
        return GearComparison(
            statDeltas = deltas,
            candidateScore = score(candidate, gems, weights),
            currentScore = current?.let { score(it, gems, weights) } ?: 0f,
        )
    }
}

/** An affix template rolled at drop time: stat, kind, value range, weight. */
public data class AffixTemplate(
    public val stat: String,
    public val kind: ModifierKind,
    public val minValue: Float,
    public val maxValue: Float,
    public val weight: Float = 1f,
    public val slots: Set<EquipSlot> = emptySet(),
) {
    init {
        require(maxValue >= minValue) { "affix range inverted for $stat" }
        require(weight > 0f) { "affix weight must be > 0" }
    }

    public fun appliesTo(slot: EquipSlot): Boolean = slots.isEmpty() || slot in slots
}

/**
 * Deterministic gear generator: rarity decides affix/socket counts, affixes
 * are drawn without replacement from slot-applicable templates, values are
 * uniform in range scaled by item level.
 */
public class GearGenerator(
    private val templates: List<AffixTemplate>,
) {
    init {
        require(templates.isNotEmpty()) { "need at least one affix template" }
    }

    public fun affixCountFor(rarity: ItemRarity): Int =
        when (rarity) {
            ItemRarity.COMMON -> 0
            ItemRarity.UNCOMMON -> 1
            ItemRarity.RARE -> 2
            ItemRarity.EPIC -> 3
            ItemRarity.LEGENDARY -> 4
        }

    public fun socketCountFor(
        rarity: ItemRarity,
        rng: DeterministicRng,
    ): Int =
        when (rarity) {
            ItemRarity.COMMON, ItemRarity.UNCOMMON -> 0
            ItemRarity.RARE -> if (rng.chance(0.5f)) 1 else 0
            ItemRarity.EPIC -> 1 + rng.nextInt(2)
            ItemRarity.LEGENDARY -> 2 + rng.nextInt(2)
        }

    public fun generate(
        rng: DeterministicRng,
        instanceId: Long,
        itemId: String,
        slot: EquipSlot,
        rarity: ItemRarity,
        itemLevel: Int = 1,
        setId: String? = null,
    ): GearInstance {
        require(itemLevel >= 1) { "itemLevel must be >= 1" }
        val levelScale = 1f + (itemLevel - 1) * 0.08f
        val pool = templates.filter { it.appliesTo(slot) }.toMutableList()
        val affixes = mutableListOf<GearAffix>()
        val wanted = min(affixCountFor(rarity), pool.size)
        repeat(wanted) {
            val index = rng.weightedIndex(pool.map { it.weight })
            val template = pool.removeAt(index)
            val rolled = rng.nextFloatInRange(template.minValue, template.maxValue)
            val scaled = if (template.kind == ModifierKind.FLAT) rolled * levelScale else rolled
            affixes +=
                GearAffix(
                    stat = template.stat,
                    kind = template.kind,
                    value = kotlin.math.round(scaled * 10f) / 10f,
                    tier = 1 + (itemLevel - 1) / 10,
                )
        }
        val colours = GemColour.entries.filter { it != GemColour.PRISMATIC }
        val sockets = List(socketCountFor(rarity, rng)) { colours[rng.nextInt(colours.size)] }
        return GearInstance(
            instanceId = instanceId,
            itemId = itemId,
            slot = slot,
            affixes = affixes,
            setId = setId,
            socketColours = sockets,
            requirements = EquipRequirements(level = max(1, itemLevel - 2)),
            maxDurability = 60 + itemLevel * 2,
        )
    }
}
