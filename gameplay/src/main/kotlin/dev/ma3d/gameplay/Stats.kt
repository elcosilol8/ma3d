package dev.ma3d.gameplay

import kotlin.math.max
import kotlin.math.min

/**
 * Character stats: attributes with stacking modifiers, resource pools
 * (health/mana/stamina), status effects with duration/stacking, damage
 * types with resistances and level/experience curves.
 *
 * Modifier order is the standard ARPG model:
 *   value = (base + sum(flat)) * (1 + sum(percentAdd)) * product(percentMult)
 * then clamped to the attribute's min/max. Recalculation is explicit and
 * cached; dirty flags keep it cheap.
 */

public enum class ModifierKind { FLAT, PERCENT_ADD, PERCENT_MULTIPLY }

public data class StatModifier(
    public val source: String,
    public val kind: ModifierKind,
    public val value: Float,
) {
    init {
        require(source.isNotBlank()) { "modifier source must not be blank" }
        require(value.isFinite()) { "modifier value must be finite" }
    }
}

public class Attribute(
    public val name: String,
    baseValue: Float,
    public val minValue: Float = 0f,
    public val maxValue: Float = Float.MAX_VALUE,
) {
    public var baseValue: Float = baseValue
        set(value) {
            require(value.isFinite()) { "baseValue must be finite" }
            field = value
            dirty = true
        }

    private val modifiers: MutableList<StatModifier> = mutableListOf()
    private var cachedValue: Float = baseValue
    private var dirty: Boolean = true

    init {
        require(name.isNotBlank()) { "attribute name must not be blank" }
        require(minValue <= maxValue) { "minValue > maxValue" }
    }

    public fun addModifier(modifier: StatModifier) {
        modifiers.add(modifier)
        dirty = true
    }

    /** Removes all modifiers from [source]; returns how many were removed. */
    public fun removeModifiersFrom(source: String): Int {
        val before = modifiers.size
        modifiers.removeAll { it.source == source }
        if (modifiers.size != before) dirty = true
        return before - modifiers.size
    }

    public fun clearModifiers() {
        if (modifiers.isNotEmpty()) {
            modifiers.clear()
            dirty = true
        }
    }

    public fun modifiers(): List<StatModifier> = modifiers.toList()

    public fun value(): Float {
        if (!dirty) return cachedValue
        var flat = 0f
        var percentAdd = 0f
        var percentMultiply = 1f
        for (modifier in modifiers) {
            when (modifier.kind) {
                ModifierKind.FLAT -> flat += modifier.value
                ModifierKind.PERCENT_ADD -> percentAdd += modifier.value
                ModifierKind.PERCENT_MULTIPLY -> percentMultiply *= (1f + modifier.value)
            }
        }
        cachedValue =
            ((baseValue + flat) * (1f + percentAdd) * percentMultiply)
                .coerceIn(minValue, maxValue)
        dirty = false
        return cachedValue
    }
}

public class StatBlock {
    private val attributes: MutableMap<String, Attribute> = mutableMapOf()

    public fun define(
        name: String,
        baseValue: Float,
        minValue: Float = 0f,
        maxValue: Float = Float.MAX_VALUE,
    ): Attribute {
        require(name !in attributes) { "duplicate attribute: $name" }
        val attribute = Attribute(name, baseValue, minValue, maxValue)
        attributes[name] = attribute
        return attribute
    }

    public fun attribute(name: String): Attribute = attributes[name] ?: throw IllegalArgumentException("unknown attribute: $name")

    public fun find(name: String): Attribute? = attributes[name]

    public fun value(
        name: String,
        default: Float = 0f,
    ): Float = attributes[name]?.value() ?: default

    public fun addModifier(
        attributeName: String,
        modifier: StatModifier,
    ) {
        attribute(attributeName).addModifier(modifier)
    }

    public fun removeModifiersFrom(source: String): Int = attributes.values.sumOf { it.removeModifiersFrom(source) }

    public fun names(): List<String> = attributes.keys.sorted()

    public fun snapshot(): Map<String, Float> = attributes.mapValues { it.value.value() }
}

/** Health/mana/stamina style pool with regen and change events. */
public class ResourcePool(
    public val name: String,
    maxValue: Float,
    initialValue: Float = maxValue,
    public var regenPerSecond: Float = 0f,
) {
    public var maxValue: Float = maxValue
        set(value) {
            require(value.isFinite() && value > 0f) { "maxValue must be > 0" }
            field = value
            if (current > value) current = value
        }

    public var current: Float = initialValue.coerceIn(0f, maxValue)
        private set

    private val listeners: MutableList<(Float, Float) -> Unit> = mutableListOf()

    init {
        require(name.isNotBlank()) { "pool name must not be blank" }
        require(maxValue.isFinite() && maxValue > 0f) { "maxValue must be > 0" }
    }

    public val fraction: Float get() = current / maxValue
    public val isEmpty: Boolean get() = current <= 0f
    public val isFull: Boolean get() = current >= maxValue

    public fun addListener(listener: (oldValue: Float, newValue: Float) -> Unit) {
        listeners.add(listener)
    }

    private fun setCurrent(value: Float) {
        val clamped = value.coerceIn(0f, maxValue)
        if (clamped == current) return
        val old = current
        current = clamped
        for (listener in listeners.toList()) listener(old, clamped)
    }

    /** Spends [amount] if available (all-or-nothing unless [partial]). */
    public fun spend(
        amount: Float,
        partial: Boolean = false,
    ): Boolean {
        require(amount.isFinite() && amount >= 0f) { "amount must be >= 0" }
        if (current < amount && !partial) return false
        setCurrent(current - amount)
        return true
    }

    /** Restores up to [amount]; returns the amount actually restored. */
    public fun restore(amount: Float): Float {
        require(amount.isFinite() && amount >= 0f) { "amount must be >= 0" }
        val before = current
        setCurrent(current + amount)
        return current - before
    }

    /** Applies damage; returns damage dealt after clamping at zero. */
    public fun damage(amount: Float): Float {
        require(amount.isFinite() && amount >= 0f) { "amount must be >= 0" }
        val before = current
        setCurrent(current - amount)
        return before - current
    }

    public fun setToMax() {
        setCurrent(maxValue)
    }

    public fun setTo(value: Float) {
        setCurrent(value)
    }

    public fun update(dt: Float) {
        require(dt >= 0f) { "dt must be >= 0" }
        if (regenPerSecond != 0f && !isFull) {
            setCurrent(current + regenPerSecond * dt)
        }
    }
}

public enum class DamageType { PHYSICAL, FIRE, FROST, LIGHTNING, POISON, ARCANE, TRUE }

public data class DamagePacket(
    public val amount: Float,
    public val type: DamageType = DamageType.PHYSICAL,
    public val sourceId: Int = -1,
    public val critical: Boolean = false,
) {
    init {
        require(amount.isFinite() && amount >= 0f) { "damage amount must be >= 0" }
    }
}

/**
 * Resistance/armour model: percent resistance per type (capped), flat armour
 * reduction for physical, true damage bypasses everything.
 */
public class Resistances(
    public val resistanceCap: Float = 0.75f,
) {
    private val percent: MutableMap<DamageType, Float> = mutableMapOf()
    public var flatArmour: Float = 0f

    init {
        require(resistanceCap in 0f..1f) { "resistanceCap must be in [0, 1]" }
    }

    public fun setResistance(
        type: DamageType,
        fraction: Float,
    ) {
        require(fraction.isFinite()) { "resistance must be finite" }
        percent[type] = fraction
    }

    public fun addResistance(
        type: DamageType,
        fraction: Float,
    ) {
        percent[type] = (percent[type] ?: 0f) + fraction
    }

    public fun resistance(type: DamageType): Float = (percent[type] ?: 0f).coerceIn(-1f, resistanceCap)

    /** Damage after mitigation. Armour uses the diminishing k/(k+armour) curve. */
    public fun mitigate(packet: DamagePacket): Float {
        if (packet.type == DamageType.TRUE) return packet.amount
        var amount = packet.amount * (1f - resistance(packet.type))
        if (packet.type == DamageType.PHYSICAL && flatArmour > 0f) {
            val armourFactor = 100f / (100f + flatArmour)
            amount *= armourFactor
        }
        return max(0f, amount)
    }

    public companion object {
        /** Effective HP multiplier from a resistance fraction. */
        public fun effectiveHealthMultiplier(resistanceFraction: Float): Float {
            require(resistanceFraction < 1f) { "resistance must be < 1" }
            return 1f / (1f - resistanceFraction)
        }
    }
}

public enum class EffectStacking { REFRESH, STACK, INDEPENDENT, STRONGEST }

public data class StatusEffectDef(
    public val id: String,
    public val name: String,
    public val durationSeconds: Float,
    public val stacking: EffectStacking = EffectStacking.REFRESH,
    public val maxStacks: Int = 1,
    /** Attribute modifiers applied while active (per stack). */
    public val modifiers: Map<String, List<StatModifier>> = emptyMap(),
    /** Damage per second (DoT) or negative for heal-over-time. */
    public val damagePerSecond: Float = 0f,
    public val damageType: DamageType = DamageType.POISON,
    public val tickIntervalSeconds: Float = 1f,
) {
    init {
        require(id.isNotBlank()) { "effect id must not be blank" }
        require(durationSeconds > 0f) { "duration must be > 0" }
        require(maxStacks > 0) { "maxStacks must be > 0" }
        require(tickIntervalSeconds > 0f) { "tick interval must be > 0" }
    }
}

public class ActiveEffect(
    public val definition: StatusEffectDef,
    public val sourceId: Int = -1,
) {
    public var remainingSeconds: Float = definition.durationSeconds
        internal set
    public var stacks: Int = 1
        internal set
    internal var tickAccumulator: Float = 0f

    public val isExpired: Boolean get() = remainingSeconds <= 0f
}

/**
 * Manages active status effects on one entity: application with stacking
 * rules, modifier synchronisation into a [StatBlock], DoT/HoT ticks.
 */
public class StatusEffects(
    public val stats: StatBlock? = null,
) {
    private val active: MutableList<ActiveEffect> = mutableListOf()

    public fun activeEffects(): List<ActiveEffect> = active.toList()

    public fun has(effectId: String): Boolean = active.any { it.definition.id == effectId }

    public fun stacksOf(effectId: String): Int = active.filter { it.definition.id == effectId }.sumOf { it.stacks }

    public fun remainingOf(effectId: String): Float =
        active
            .filter { it.definition.id == effectId }
            .maxOfOrNull { it.remainingSeconds } ?: 0f

    /**
     * Applies an effect honouring its stacking rule. Returns the active
     * instance (existing one for REFRESH/STACK/STRONGEST).
     */
    public fun apply(
        definition: StatusEffectDef,
        sourceId: Int = -1,
    ): ActiveEffect {
        val existing =
            active.firstOrNull {
                it.definition.id == definition.id &&
                    (definition.stacking != EffectStacking.INDEPENDENT)
            }
        val effect =
            when {
                existing == null -> ActiveEffect(definition, sourceId).also { active.add(it) }
                definition.stacking == EffectStacking.REFRESH -> {
                    existing.remainingSeconds = definition.durationSeconds
                    existing
                }
                definition.stacking == EffectStacking.STACK -> {
                    existing.stacks = min(definition.maxStacks, existing.stacks + 1)
                    existing.remainingSeconds = definition.durationSeconds
                    existing
                }
                definition.stacking == EffectStacking.STRONGEST -> {
                    if (definition.durationSeconds > existing.remainingSeconds) {
                        existing.remainingSeconds = definition.durationSeconds
                    }
                    existing
                }
                else -> ActiveEffect(definition, sourceId).also { active.add(it) }
            }
        syncModifiers()
        return effect
    }

    public fun remove(effectId: String): Int {
        val before = active.size
        active.removeAll { it.definition.id == effectId }
        val removed = before - active.size
        if (removed > 0) syncModifiers()
        return removed
    }

    public fun clear() {
        if (active.isNotEmpty()) {
            active.clear()
            syncModifiers()
        }
    }

    /**
     * Advances timers; returns damage packets from DoT ticks this update
     * (negative amounts are heals, typed as the effect's damage type).
     */
    public fun update(dt: Float): List<DamagePacket> {
        require(dt >= 0f) { "dt must be >= 0" }
        val packets = mutableListOf<DamagePacket>()
        val iterator = active.iterator()
        var changed = false
        while (iterator.hasNext()) {
            val effect = iterator.next()
            effect.remainingSeconds -= dt
            if (effect.definition.damagePerSecond != 0f) {
                effect.tickAccumulator += dt
                while (effect.tickAccumulator >= effect.definition.tickIntervalSeconds) {
                    effect.tickAccumulator -= effect.definition.tickIntervalSeconds
                    val amount =
                        effect.definition.damagePerSecond *
                            effect.definition.tickIntervalSeconds * effect.stacks
                    packets.add(
                        DamagePacket(
                            amount = amount,
                            type = effect.definition.damageType,
                            sourceId = effect.sourceId,
                        ),
                    )
                }
            }
            if (effect.isExpired) {
                iterator.remove()
                changed = true
            }
        }
        if (changed) syncModifiers()
        return packets
    }

    private fun syncModifiers() {
        val block = stats ?: return
        // Remove every modifier this manager may have added, then re-add.
        val sources = active.map { sourceKey(it) }.toSet()
        for (name in block.names()) {
            val attribute = block.attribute(name)
            val toRemove =
                attribute
                    .modifiers()
                    .map { it.source }
                    .filter { it.startsWith(EFFECT_SOURCE_PREFIX) }
                    .toSet()
            for (source in toRemove) attribute.removeModifiersFrom(source)
        }
        check(sources.size >= 0)
        for (effect in active) {
            for ((attributeName, modifiers) in effect.definition.modifiers) {
                val attribute = block.find(attributeName) ?: continue
                for (modifier in modifiers) {
                    val scaled =
                        when (modifier.kind) {
                            ModifierKind.FLAT ->
                                modifier.copy(value = modifier.value * effect.stacks)
                            ModifierKind.PERCENT_ADD ->
                                modifier.copy(value = modifier.value * effect.stacks)
                            ModifierKind.PERCENT_MULTIPLY -> modifier
                        }
                    attribute.addModifier(
                        scaled.copy(source = sourceKey(effect)),
                    )
                }
            }
        }
    }

    private fun sourceKey(effect: ActiveEffect): String = "$EFFECT_SOURCE_PREFIX${effect.definition.id}"

    public companion object {
        public const val EFFECT_SOURCE_PREFIX: String = "effect:"
    }
}

/** Experience curve and level tracking. */
public class ExperienceCurve(
    public val baseExperience: Int = 100,
    public val growthFactor: Float = 1.5f,
    public val maxLevel: Int = 50,
) {
    init {
        require(baseExperience > 0) { "baseExperience must be > 0" }
        require(growthFactor >= 1f) { "growthFactor must be >= 1" }
        require(maxLevel > 0) { "maxLevel must be > 0" }
    }

    /** XP needed to go from [level] to level + 1. */
    public fun experienceForNextLevel(level: Int): Int {
        require(level >= 1) { "level must be >= 1" }
        var required = baseExperience.toFloat()
        repeat(level - 1) { required *= growthFactor }
        return required.toInt().coerceAtLeast(1)
    }

    /** Total cumulative XP required to reach [level] from level 1. */
    public fun totalExperienceForLevel(level: Int): Int {
        require(level >= 1) { "level must be >= 1" }
        var sum = 0
        for (l in 1 until level) sum += experienceForNextLevel(l)
        return sum
    }

    public fun levelForTotalExperience(totalExperience: Int): Int {
        var level = 1
        var remaining = totalExperience
        while (level < maxLevel) {
            val needed = experienceForNextLevel(level)
            if (remaining < needed) break
            remaining -= needed
            level++
        }
        return level
    }
}

public class LevelTracker(
    public val curve: ExperienceCurve = ExperienceCurve(),
) {
    public var level: Int = 1
        private set
    public var experienceIntoLevel: Int = 0
        private set
    public var totalExperience: Int = 0
        private set

    /** Adds XP; returns levels gained. */
    public fun addExperience(amount: Int): Int {
        require(amount >= 0) { "amount must be >= 0" }
        totalExperience += amount
        experienceIntoLevel += amount
        var gained = 0
        while (level < curve.maxLevel) {
            val needed = curve.experienceForNextLevel(level)
            if (experienceIntoLevel < needed) break
            experienceIntoLevel -= needed
            level++
            gained++
        }
        if (level >= curve.maxLevel) {
            experienceIntoLevel =
                min(
                    experienceIntoLevel,
                    curve.experienceForNextLevel(level),
                )
        }
        return gained
    }

    public fun progressFraction(): Float {
        if (level >= curve.maxLevel) return 1f
        return experienceIntoLevel.toFloat() / curve.experienceForNextLevel(level)
    }
}
