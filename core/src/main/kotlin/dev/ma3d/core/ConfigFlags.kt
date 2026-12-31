package dev.ma3d.core

/**
 * Layered typed configuration and feature flags.
 *
 * Configuration resolves through layers (defaults < file < environment <
 * overrides), each key is a typed [ConfigKey] with validation, and every
 * change can be observed and diffed. Feature flags add percentage rollout
 * bucketed by a stable hash of the subject id, so a player consistently
 * sees the same variant across sessions and machines.
 */

public sealed interface ConfigValue {
    public data class Bool(
        public val value: Boolean,
    ) : ConfigValue

    public data class IntValue(
        public val value: Int,
    ) : ConfigValue

    public data class DoubleValue(
        public val value: Double,
    ) : ConfigValue

    public data class Text(
        public val value: String,
    ) : ConfigValue

    public fun render(): String =
        when (this) {
            is Bool -> value.toString()
            is IntValue -> value.toString()
            is DoubleValue -> value.toString()
            is Text -> value
        }

    public companion object {
        /** Parses "true/false", integers, doubles, else text. Deterministic. */
        public fun parse(raw: String): ConfigValue {
            val trimmed = raw.trim()
            return when {
                trimmed.equals("true", ignoreCase = true) -> Bool(true)
                trimmed.equals("false", ignoreCase = true) -> Bool(false)
                trimmed.toIntOrNull() != null -> IntValue(trimmed.toInt())
                trimmed.toDoubleOrNull() != null && trimmed.any { it == '.' || it == 'e' || it == 'E' } ->
                    DoubleValue(trimmed.toDouble())
                else -> Text(trimmed)
            }
        }
    }
}

/** Typed configuration key with a default and optional validation. */
public class ConfigKey<T>(
    public val name: String,
    public val defaultValue: T,
    private val decode: (ConfigValue) -> T?,
    private val encode: (T) -> ConfigValue,
    private val validate: (T) -> String? = { null },
) {
    init {
        require(name.isNotBlank()) { "config key name must not be blank" }
        require(validate(defaultValue) == null) { "default for $name fails validation: ${validate(defaultValue)}" }
    }

    internal fun decodeValue(value: ConfigValue): T? = decode(value)

    internal fun encodeValue(value: T): ConfigValue = encode(value)

    internal fun validationError(value: T): String? = validate(value)

    public companion object {
        public fun bool(
            name: String,
            defaultValue: Boolean,
        ): ConfigKey<Boolean> =
            ConfigKey(
                name,
                defaultValue,
                decode = { (it as? ConfigValue.Bool)?.value },
                encode = { ConfigValue.Bool(it) },
            )

        public fun int(
            name: String,
            defaultValue: Int,
            range: IntRange? = null,
        ): ConfigKey<Int> =
            ConfigKey(
                name,
                defaultValue,
                decode = { (it as? ConfigValue.IntValue)?.value },
                encode = { ConfigValue.IntValue(it) },
                validate = { value ->
                    if (range != null && value !in range) "value $value outside $range" else null
                },
            )

        public fun double(
            name: String,
            defaultValue: Double,
            min: Double? = null,
            max: Double? = null,
        ): ConfigKey<Double> =
            ConfigKey(
                name,
                defaultValue,
                decode = {
                    when (it) {
                        is ConfigValue.DoubleValue -> it.value
                        is ConfigValue.IntValue -> it.value.toDouble()
                        else -> null
                    }
                },
                encode = { ConfigValue.DoubleValue(it) },
                validate = { value ->
                    when {
                        !value.isFinite() -> "value must be finite"
                        min != null && value < min -> "value $value below min $min"
                        max != null && value > max -> "value $value above max $max"
                        else -> null
                    }
                },
            )

        public fun text(
            name: String,
            defaultValue: String,
            allowed: Set<String>? = null,
        ): ConfigKey<String> =
            ConfigKey(
                name,
                defaultValue,
                decode = { (it as? ConfigValue.Text)?.value },
                encode = { ConfigValue.Text(it) },
                validate = { value ->
                    if (allowed != null && value !in allowed) "value '$value' not in $allowed" else null
                },
            )
    }
}

public enum class ConfigLayer {
    DEFAULTS,
    FILE,
    ENVIRONMENT,
    OVERRIDES,
}

public data class ConfigChange(
    public val key: String,
    public val layer: ConfigLayer,
    public val previous: ConfigValue?,
    public val current: ConfigValue?,
)

/**
 * Layered configuration store. Reads fall through from the highest layer
 * that defines a key; writes validate against the registered [ConfigKey]
 * when one exists. Snapshots and diffs support hot-reload reporting.
 */
public class LayeredConfig {
    private val layers: Map<ConfigLayer, MutableMap<String, ConfigValue>> =
        ConfigLayer.entries.associateWith { mutableMapOf() }
    private val keys: MutableMap<String, ConfigKey<*>> = mutableMapOf()
    private val listeners: MutableList<(ConfigChange) -> Unit> = mutableListOf()

    public fun <T> register(key: ConfigKey<T>): ConfigKey<T> {
        val existing = keys[key.name]
        require(existing == null || existing === key) { "config key ${key.name} already registered" }
        keys[key.name] = key
        return key
    }

    public fun <T> get(key: ConfigKey<T>): T {
        register(key)
        for (layer in ConfigLayer.entries.reversed()) {
            val raw = layers.getValue(layer)[key.name] ?: continue
            val decoded = key.decodeValue(raw)
            if (decoded != null && key.validationError(decoded) == null) return decoded
        }
        return key.defaultValue
    }

    public fun <T> set(
        key: ConfigKey<T>,
        value: T,
        layer: ConfigLayer = ConfigLayer.OVERRIDES,
    ) {
        register(key)
        val error = key.validationError(value)
        require(error == null) { "invalid value for ${key.name}: $error" }
        putRaw(key.name, key.encodeValue(value), layer)
    }

    /** Untyped write (file/env ingestion); validated when the key is known. */
    public fun setRaw(
        name: String,
        value: ConfigValue,
        layer: ConfigLayer,
    ): Boolean {
        val key = keys[name]
        if (key != null) {
            @Suppress("UNCHECKED_CAST")
            val typed = key as ConfigKey<Any?>
            val decoded = typed.decodeValue(value) ?: return false
            if (typed.validationError(decoded) != null) return false
        }
        putRaw(name, value, layer)
        return true
    }

    public fun remove(
        name: String,
        layer: ConfigLayer,
    ): Boolean {
        val previous = layers.getValue(layer).remove(name) ?: return false
        notify(ConfigChange(name, layer, previous, effectiveRaw(name)))
        return true
    }

    public fun effectiveRaw(name: String): ConfigValue? {
        for (layer in ConfigLayer.entries.reversed()) {
            layers.getValue(layer)[name]?.let { return it }
        }
        return null
    }

    /** Which layer currently wins for [name], or null when unset everywhere. */
    public fun sourceLayer(name: String): ConfigLayer? {
        for (layer in ConfigLayer.entries.reversed()) {
            if (name in layers.getValue(layer)) return layer
        }
        return null
    }

    public fun keysIn(layer: ConfigLayer): List<String> = layers.getValue(layer).keys.sorted()

    public fun allKeys(): List<String> =
        layers.values
            .flatMap { it.keys }
            .toSet()
            .sorted()

    /** Effective values for every known key, sorted by key. */
    public fun snapshot(): Map<String, ConfigValue> = allKeys().mapNotNull { name -> effectiveRaw(name)?.let { name to it } }.toMap()

    public fun onChange(listener: (ConfigChange) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    /**
     * Loads `key = value` lines (with `#` comments and optional `[section]`
     * prefixes becoming `section.key`) into [layer]. Returns rejected lines.
     */
    public fun loadProperties(
        text: String,
        layer: ConfigLayer = ConfigLayer.FILE,
    ): List<String> {
        val rejected = mutableListOf<String>()
        var section = ""
        for (rawLine in text.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
            if (line.startsWith("[") && line.endsWith("]")) {
                section = line.substring(1, line.length - 1).trim()
                continue
            }
            val separator = line.indexOf('=')
            if (separator <= 0) {
                rejected.add(rawLine)
                continue
            }
            val name = line.substring(0, separator).trim()
            val fullName = if (section.isEmpty()) name else "$section.$name"
            val value = ConfigValue.parse(line.substring(separator + 1))
            if (!setRaw(fullName, value, layer)) rejected.add(rawLine)
        }
        return rejected
    }

    /** Loads PREFIX_KEY=value environment entries as `key` (lowercased, _ -> .). */
    public fun loadEnvironment(
        environment: Map<String, String>,
        prefix: String,
    ): Int {
        var loaded = 0
        for ((name, value) in environment.entries.sortedBy { it.key }) {
            if (!name.startsWith(prefix)) continue
            val key = name.removePrefix(prefix).lowercase().replace('_', '.')
            if (key.isEmpty()) continue
            if (setRaw(key, ConfigValue.parse(value), ConfigLayer.ENVIRONMENT)) loaded++
        }
        return loaded
    }

    /** Renders the effective configuration as sorted `key = value` lines. */
    public fun render(): String = snapshot().entries.joinToString("\n") { (name, value) -> "$name = ${value.render()}" }

    private fun putRaw(
        name: String,
        value: ConfigValue,
        layer: ConfigLayer,
    ) {
        val previousEffective = effectiveRaw(name)
        layers.getValue(layer)[name] = value
        val currentEffective = effectiveRaw(name)
        if (previousEffective != currentEffective) {
            notify(ConfigChange(name, layer, previousEffective, currentEffective))
        }
    }

    private fun notify(change: ConfigChange) {
        for (listener in listeners.toList()) listener(change)
    }

    public companion object {
        /** Keys whose effective value differs between two snapshots. */
        public fun diff(
            before: Map<String, ConfigValue>,
            after: Map<String, ConfigValue>,
        ): List<ConfigChange> {
            val names = (before.keys + after.keys).toSet().sorted()
            return names
                .filter { before[it] != after[it] }
                .map { ConfigChange(it, ConfigLayer.OVERRIDES, before[it], after[it]) }
        }
    }
}

/** A feature flag with optional percentage rollout and explicit overrides. */
public class FeatureFlag(
    public val name: String,
    public val defaultEnabled: Boolean = false,
    public val rolloutPercent: Int = 0,
) {
    init {
        require(name.isNotBlank()) { "flag name must not be blank" }
        require(rolloutPercent in 0..100) { "rolloutPercent must be in 0..100" }
    }

    private val subjectOverrides: MutableMap<String, Boolean> = mutableMapOf()

    public fun setOverride(
        subjectId: String,
        enabled: Boolean,
    ) {
        subjectOverrides[subjectId] = enabled
    }

    public fun clearOverride(subjectId: String): Boolean = subjectOverrides.remove(subjectId) != null

    /**
     * Whether the flag is on for [subjectId]. Bucketing is a stable FNV-1a
     * hash of "flag:subject", so rollout is consistent across sessions and
     * increasing [rolloutPercent] only ever adds subjects.
     */
    public fun isEnabledFor(subjectId: String): Boolean {
        subjectOverrides[subjectId]?.let { return it }
        if (rolloutPercent >= 100) return true
        if (rolloutPercent <= 0) return defaultEnabled
        return bucketFor(subjectId) < rolloutPercent
    }

    /** Rollout bucket in [0, 100) for [subjectId]. */
    public fun bucketFor(subjectId: String): Int {
        var hash = -3750763034362895579L
        for (byte in "$name:$subjectId".encodeToByteArray()) {
            hash = hash xor (byte.toLong() and 0xFF)
            hash *= 1099511628211L
        }
        return ((hash ushr 33) % 100).toInt()
    }
}

/** Registry of feature flags with bulk evaluation for diagnostics. */
public class FeatureFlags {
    private val flags: MutableMap<String, FeatureFlag> = mutableMapOf()

    public fun register(flag: FeatureFlag): FeatureFlag {
        require(flag.name !in flags) { "duplicate feature flag ${flag.name}" }
        flags[flag.name] = flag
        return flag
    }

    public fun flag(name: String): FeatureFlag = flags[name] ?: throw IllegalArgumentException("unknown feature flag $name")

    public fun find(name: String): FeatureFlag? = flags[name]

    /** Unknown flags evaluate to [defaultValue] instead of throwing. */
    public fun isEnabled(
        name: String,
        subjectId: String,
        defaultValue: Boolean = false,
    ): Boolean = flags[name]?.isEnabledFor(subjectId) ?: defaultValue

    public fun names(): List<String> = flags.keys.sorted()

    /** All flag states for one subject, sorted by flag name. */
    public fun evaluateAll(subjectId: String): Map<String, Boolean> = names().associateWith { flags.getValue(it).isEnabledFor(subjectId) }

    public fun clear() {
        flags.clear()
    }
}
