package dev.ma3d.gameplay

/**
 * Inventory system: item definitions, stacks, slot/weight capacity,
 * equipment slots, transfers, splitting, sorting and weighted loot tables.
 *
 * Operations return how much actually moved so partial adds (full bag) are
 * explicit instead of silently dropping items. All operations are
 * deterministic; iteration order is slot order.
 */

public enum class ItemRarity { COMMON, UNCOMMON, RARE, EPIC, LEGENDARY }

public enum class EquipSlot { HEAD, CHEST, LEGS, FEET, HANDS, MAIN_HAND, OFF_HAND, NECK, RING, TRINKET }

public data class ItemDef(
    public val id: String,
    public val name: String,
    public val maxStack: Int = 99,
    public val weight: Float = 0.1f,
    public val value: Int = 1,
    public val rarity: ItemRarity = ItemRarity.COMMON,
    public val equipSlot: EquipSlot? = null,
    public val tags: Set<String> = emptySet(),
) {
    init {
        require(id.isNotBlank()) { "item id must not be blank" }
        require(maxStack > 0) { "maxStack must be > 0, got $maxStack" }
        require(weight.isFinite() && weight >= 0f) { "weight must be >= 0, got $weight" }
        require(value >= 0) { "value must be >= 0, got $value" }
    }

    public val stackable: Boolean get() = maxStack > 1
    public val equippable: Boolean get() = equipSlot != null

    public fun hasTag(tag: String): Boolean = tag in tags
}

public data class ItemStack(
    public val itemId: String,
    public val count: Int,
) {
    init {
        require(count > 0) { "stack count must be > 0, got $count" }
    }
}

/** Registry of item definitions; inventories resolve ids through it. */
public class ItemDatabase(
    definitions: List<ItemDef> = emptyList(),
) {
    private val defs: MutableMap<String, ItemDef> = mutableMapOf()

    init {
        for (definition in definitions) register(definition)
    }

    public fun register(definition: ItemDef): ItemDef {
        require(definition.id !in defs) { "duplicate item id: ${definition.id}" }
        defs[definition.id] = definition
        return definition
    }

    public fun get(id: String): ItemDef = defs[id] ?: throw IllegalArgumentException("unknown item id: $id")

    public fun find(id: String): ItemDef? = defs[id]

    public fun contains(id: String): Boolean = id in defs

    public fun all(): List<ItemDef> = defs.values.sortedBy { it.id }

    public fun byTag(tag: String): List<ItemDef> = all().filter { it.hasTag(tag) }

    public fun byRarity(rarity: ItemRarity): List<ItemDef> = all().filter { it.rarity == rarity }
}

public class Inventory(
    public val database: ItemDatabase,
    public val slotCapacity: Int = 20,
    public val weightCapacity: Float = Float.MAX_VALUE,
) {
    private val slots: MutableList<ItemStack?> = MutableList(slotCapacity) { null }
    private val equipped: MutableMap<EquipSlot, ItemStack> = mutableMapOf()

    init {
        require(slotCapacity > 0) { "slotCapacity must be > 0, got $slotCapacity" }
        require(weightCapacity > 0f) { "weightCapacity must be > 0, got $weightCapacity" }
    }

    public fun slot(index: Int): ItemStack? {
        require(index in slots.indices) { "slot index out of range: $index" }
        return slots[index]
    }

    public fun stacks(): List<ItemStack> = slots.filterNotNull()

    public fun usedSlots(): Int = slots.count { it != null }

    public fun freeSlots(): Int = slotCapacity - usedSlots()

    public fun isFull(): Boolean = freeSlots() == 0

    public fun totalWeight(): Float {
        var sum = 0f
        for (stack in stacks()) {
            sum += database.get(stack.itemId).weight * stack.count
        }
        for (stack in equipped.values) {
            sum += database.get(stack.itemId).weight * stack.count
        }
        return sum
    }

    public fun remainingWeightCapacity(): Float = weightCapacity - totalWeight()

    public fun countOf(itemId: String): Int =
        stacks().filter { it.itemId == itemId }.sumOf { it.count } +
            equipped.values.filter { it.itemId == itemId }.sumOf { it.count }

    public fun has(
        itemId: String,
        count: Int = 1,
    ): Boolean = countOf(itemId) >= count

    public fun totalValue(): Int =
        stacks().sumOf { database.get(it.itemId).value * it.count } +
            equipped.values.sumOf { database.get(it.itemId).value * it.count }

    /**
     * Adds up to [count] of an item, filling existing stacks first, then
     * empty slots, respecting weight capacity. Returns the amount added.
     */
    public fun add(
        itemId: String,
        count: Int = 1,
    ): Int {
        require(count > 0) { "count must be > 0, got $count" }
        val definition = database.get(itemId)
        var remaining = count
        // Weight limit: how many units fit by weight.
        if (definition.weight > 0f && weightCapacity.isFinite()) {
            val byWeight = (remainingWeightCapacity() / definition.weight).toInt()
            remaining = minOf(remaining, maxOf(0, byWeight))
            if (remaining <= 0) return 0
        }
        var toPlace = remaining
        // Top up existing stacks.
        for (index in slots.indices) {
            if (toPlace <= 0) break
            val stack = slots[index] ?: continue
            if (stack.itemId != itemId) continue
            val space = definition.maxStack - stack.count
            if (space <= 0) continue
            val moved = minOf(space, toPlace)
            slots[index] = ItemStack(itemId, stack.count + moved)
            toPlace -= moved
        }
        // Fill empty slots.
        for (index in slots.indices) {
            if (toPlace <= 0) break
            if (slots[index] != null) continue
            val moved = minOf(definition.maxStack, toPlace)
            slots[index] = ItemStack(itemId, moved)
            toPlace -= moved
        }
        return remaining - toPlace
    }

    /** Removes up to [count] from bag slots (not equipment). Returns removed. */
    public fun remove(
        itemId: String,
        count: Int = 1,
    ): Int {
        require(count > 0) { "count must be > 0, got $count" }
        var remaining = count
        for (index in slots.indices) {
            if (remaining <= 0) break
            val stack = slots[index] ?: continue
            if (stack.itemId != itemId) continue
            val taken = minOf(stack.count, remaining)
            remaining -= taken
            slots[index] =
                if (stack.count == taken) {
                    null
                } else {
                    ItemStack(itemId, stack.count - taken)
                }
        }
        return count - remaining
    }

    /** Removes exactly [count] or nothing; returns success. */
    public fun removeExact(
        itemId: String,
        count: Int,
    ): Boolean {
        val inBag = stacks().filter { it.itemId == itemId }.sumOf { it.count }
        if (inBag < count) return false
        remove(itemId, count)
        return true
    }

    /** Moves a stack (or part of it) between slots, merging when possible. */
    public fun moveStack(
        fromSlot: Int,
        toSlot: Int,
        count: Int? = null,
    ): Boolean {
        require(fromSlot in slots.indices && toSlot in slots.indices) {
            "slot index out of range"
        }
        if (fromSlot == toSlot) return false
        val source = slots[fromSlot] ?: return false
        val moving = minOf(count ?: source.count, source.count)
        require(moving > 0) { "count must be > 0" }
        val destination = slots[toSlot]
        if (destination == null) {
            slots[toSlot] = ItemStack(source.itemId, moving)
            slots[fromSlot] =
                if (moving == source.count) {
                    null
                } else {
                    ItemStack(source.itemId, source.count - moving)
                }
            return true
        }
        if (destination.itemId == source.itemId) {
            val definition = database.get(source.itemId)
            val space = definition.maxStack - destination.count
            val moved = minOf(space, moving)
            if (moved <= 0) return false
            slots[toSlot] = ItemStack(source.itemId, destination.count + moved)
            slots[fromSlot] =
                if (moved == source.count) {
                    null
                } else {
                    ItemStack(source.itemId, source.count - moved)
                }
            return true
        }
        // Different items: swap whole stacks.
        slots[fromSlot] = destination
        slots[toSlot] = source
        return true
    }

    /** Splits [count] off a stack into the first empty slot. */
    public fun splitStack(
        slotIndex: Int,
        count: Int,
    ): Boolean {
        require(slotIndex in slots.indices) { "slot index out of range: $slotIndex" }
        val stack = slots[slotIndex] ?: return false
        require(count > 0 && count < stack.count) {
            "split count must be in 1 until ${stack.count}, got $count"
        }
        val emptyIndex = slots.indexOfFirst { it == null }
        if (emptyIndex < 0) return false
        slots[slotIndex] = ItemStack(stack.itemId, stack.count - count)
        slots[emptyIndex] = ItemStack(stack.itemId, count)
        return true
    }

    /** Transfers items to another inventory; returns amount transferred. */
    public fun transferTo(
        other: Inventory,
        itemId: String,
        count: Int,
    ): Int {
        require(count > 0) { "count must be > 0, got $count" }
        val available = stacks().filter { it.itemId == itemId }.sumOf { it.count }
        val wanted = minOf(count, available)
        if (wanted <= 0) return 0
        val added = other.add(itemId, wanted)
        if (added > 0) remove(itemId, added)
        return added
    }

    /** Equips one unit from the bag into its slot, swapping any current item back. */
    public fun equip(itemId: String): Boolean {
        val definition = database.get(itemId)
        val slot = definition.equipSlot ?: return false
        val inBag = stacks().any { it.itemId == itemId }
        if (!inBag) return false
        val previous = equipped[slot]
        remove(itemId, 1)
        equipped[slot] = ItemStack(itemId, 1)
        if (previous != null) {
            val returned = add(previous.itemId, previous.count)
            if (returned < previous.count) {
                // Bag full: keep the previous item equipped instead.
                equipped[slot] = previous
                add(itemId, 1)
                return false
            }
        }
        return true
    }

    /** Unequips a slot back into the bag; false when bag cannot hold it. */
    public fun unequip(slot: EquipSlot): Boolean {
        val stack = equipped[slot] ?: return false
        val added = add(stack.itemId, stack.count)
        if (added < stack.count) {
            remove(stack.itemId, added)
            return false
        }
        equipped.remove(slot)
        return true
    }

    public fun equippedIn(slot: EquipSlot): ItemStack? = equipped[slot]

    public fun equippedItems(): Map<EquipSlot, ItemStack> = equipped.toMap()

    /** Compacts stacks: merges partials and sorts by rarity then name. */
    public fun sortAndCompact() {
        val totals = mutableMapOf<String, Int>()
        for (stack in stacks()) {
            totals[stack.itemId] = (totals[stack.itemId] ?: 0) + stack.count
        }
        for (index in slots.indices) slots[index] = null
        val orderedIds =
            totals.keys.sortedWith(
                compareByDescending<String> { database.get(it).rarity.ordinal }
                    .thenBy { database.get(it).name },
            )
        var slotIndex = 0
        for (itemId in orderedIds) {
            var remaining = totals.getValue(itemId)
            val maxStack = database.get(itemId).maxStack
            while (remaining > 0 && slotIndex < slots.size) {
                val moved = minOf(maxStack, remaining)
                slots[slotIndex++] = ItemStack(itemId, moved)
                remaining -= moved
            }
        }
    }

    public fun clear() {
        for (index in slots.indices) slots[index] = null
        equipped.clear()
    }

    /** Serialises to "itemId:count,itemId:count" (bag only), slot order. */
    public fun serialize(): String = stacks().joinToString(",") { "${it.itemId}:${it.count}" }

    public companion object {
        public fun deserialize(
            database: ItemDatabase,
            data: String,
            slotCapacity: Int = 20,
            weightCapacity: Float = Float.MAX_VALUE,
        ): Inventory {
            val inventory = Inventory(database, slotCapacity, weightCapacity)
            if (data.isBlank()) return inventory
            for (part in data.split(",")) {
                val pieces = part.split(":")
                require(pieces.size == 2) { "invalid inventory entry: $part" }
                val added = inventory.add(pieces[0], pieces[1].toInt())
                require(added == pieces[1].toInt()) {
                    "inventory overflow loading ${pieces[0]}"
                }
            }
            return inventory
        }
    }
}

/** One loot table entry: item, weight, count range, independent chance. */
public data class LootEntry(
    public val itemId: String,
    public val weight: Float = 1f,
    public val minCount: Int = 1,
    public val maxCount: Int = 1,
    /** When set, entry rolls independently with this probability instead of weighted pick. */
    public val chance: Float? = null,
) {
    init {
        require(weight.isFinite() && weight >= 0f) { "weight must be >= 0" }
        require(minCount > 0 && maxCount >= minCount) { "invalid count range" }
        require(chance == null || chance in 0f..1f) { "chance must be in [0, 1]" }
    }
}

/**
 * Weighted loot table. A roll performs [rolls] weighted picks among
 * weight-based entries, plus an independent chance check per chance entry.
 * Deterministic for a given RNG state.
 */
public class LootTable(
    public val entries: List<LootEntry>,
    public val rolls: Int = 1,
) {
    init {
        require(entries.isNotEmpty()) { "loot table needs entries" }
        require(rolls > 0) { "rolls must be > 0, got $rolls" }
    }

    public fun roll(rng: DeterministicRng): List<ItemStack> {
        val result = mutableMapOf<String, Int>()
        val weighted = entries.filter { it.chance == null && it.weight > 0f }
        repeat(rolls) {
            if (weighted.isNotEmpty()) {
                val index = rng.weightedIndex(weighted.map { it.weight })
                val entry = weighted[index]
                val count = rng.nextIntInRange(entry.minCount, entry.maxCount)
                result[entry.itemId] = (result[entry.itemId] ?: 0) + count
            }
        }
        for (entry in entries) {
            val chance = entry.chance ?: continue
            if (rng.chance(chance)) {
                val count = rng.nextIntInRange(entry.minCount, entry.maxCount)
                result[entry.itemId] = (result[entry.itemId] ?: 0) + count
            }
        }
        return result.entries
            .sortedBy { it.key }
            .map { ItemStack(it.key, it.value) }
    }

    /** Expected count of an item per roll() call (analytic). */
    public fun expectedCount(itemId: String): Float {
        val weighted = entries.filter { it.chance == null && it.weight > 0f }
        val totalWeight = weighted.sumOf { it.weight.toDouble() }.toFloat()
        var expected = 0f
        for (entry in entries) {
            if (entry.itemId != itemId) continue
            val meanCount = (entry.minCount + entry.maxCount) / 2f
            expected +=
                if (entry.chance != null) {
                    entry.chance * meanCount
                } else if (totalWeight > 0f) {
                    rolls * (entry.weight / totalWeight) * meanCount
                } else {
                    0f
                }
        }
        return expected
    }
}
