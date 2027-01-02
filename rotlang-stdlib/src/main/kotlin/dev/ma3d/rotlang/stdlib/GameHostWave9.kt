package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostFunctionDoc
import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotError
import dev.ma3d.rotlang.RotOutcome
import dev.ma3d.rotlang.RotResult
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.rotErr
import dev.ma3d.rotlang.rotOk
import dev.ma3d.rotlang.toRotValue

/*
 * Wave 9 host API: achievements and localization, the two engine services
 * every shipped game needs that Rotlang could not reach before.
 *
 * Both follow the house rules: state lives host-side (platform achievement
 * backends and string tables are engine concerns), scripts see plain data
 * and typed result maps, and nothing here reads a clock or the network.
 * Achievement progress is monotonic and unlocks are reported exactly once,
 * so a script can toast on the transition without tracking it itself.
 * Localization resolves through a locale fallback chain (`es-AR` -> `es`
 * -> default), interpolates `{name}` parameters, picks plural forms, and
 * records missing keys instead of crashing a build over a typo.
 */

/** One achievement definition plus its runtime progress. */
public data class AchievementState(
    public val id: String,
    public val title: String,
    public val description: String,
    public val target: Long,
    public val secret: Boolean,
    public val progress: Long = 0,
    public val unlocked: Boolean = false,
) {
    public val fraction: Double
        get() = if (target <= 0) 1.0 else (progress.toDouble() / target.toDouble()).coerceIn(0.0, 1.0)

    /** Script-facing map; secret achievements hide their text until unlocked. */
    public fun toRotValue(): RotValue =
        RotValue.MapValue(
            linkedMapOf(
                "id" to RotValue.StringValue(id),
                "title" to RotValue.StringValue(if (secret && !unlocked) "???" else title),
                "description" to RotValue.StringValue(if (secret && !unlocked) "" else description),
                "target" to RotValue.IntValue(target),
                "progress" to RotValue.IntValue(progress),
                "fraction" to RotValue.FloatValue(fraction),
                "secret" to RotValue.BoolValue(secret),
                "unlocked" to RotValue.BoolValue(unlocked),
            ),
        )
}

/** Host-side achievement registry with monotonic progress. */
public class GameAchievements {
    private val achievements = LinkedHashMap<String, AchievementState>()

    public val size: Int
        get() = achievements.size

    /** Defines an achievement; duplicate ids and bad targets are typed errors. */
    public fun define(
        id: String,
        title: String,
        description: String = "",
        target: Long = 1,
        secret: Boolean = false,
    ): RotOutcome<AchievementState> {
        if (id.isBlank()) return rotErr(RotError.invalidArgument("id", "must not be blank"))
        if (target < 1) return rotErr(RotError.invalidArgument("target", "must be at least 1"))
        if (id in achievements) return rotErr(RotError.duplicate("achievement", id))
        val state = AchievementState(id, title, description, target, secret)
        achievements[id] = state
        return rotOk(state)
    }

    /**
     * Adds [amount] progress (clamped at the target). The returned state
     * reports `justUnlocked` through [ProgressResult] exactly once: the
     * call that crosses the target.
     */
    public fun progress(
        id: String,
        amount: Long = 1,
    ): RotOutcome<ProgressResult> {
        val current = achievements[id] ?: return rotErr(RotError.notFound("achievement", id))
        if (amount <= 0) return rotErr(RotError.invalidArgument("amount", "must be positive"))
        if (current.unlocked) return rotOk(ProgressResult(current, justUnlocked = false))
        val next = (current.progress + amount).coerceAtMost(current.target)
        val unlocked = next >= current.target
        val updated = current.copy(progress = next, unlocked = unlocked)
        achievements[id] = updated
        return rotOk(ProgressResult(updated, justUnlocked = unlocked))
    }

    /** Unlocks immediately regardless of progress. */
    public fun unlock(id: String): RotOutcome<ProgressResult> {
        val current = achievements[id] ?: return rotErr(RotError.notFound("achievement", id))
        if (current.unlocked) return rotOk(ProgressResult(current, justUnlocked = false))
        val updated = current.copy(progress = current.target, unlocked = true)
        achievements[id] = updated
        return rotOk(ProgressResult(updated, justUnlocked = true))
    }

    /** Outcome of a progress/unlock call. */
    public data class ProgressResult(
        public val state: AchievementState,
        public val justUnlocked: Boolean,
    ) {
        public fun toRotValue(): RotValue {
            val base = (state.toRotValue() as RotValue.MapValue).entries
            return RotValue.MapValue(base + ("justUnlocked" to RotValue.BoolValue(justUnlocked)))
        }
    }

    public fun state(id: String): AchievementState? = achievements[id]

    public fun isUnlocked(id: String): Boolean = achievements[id]?.unlocked == true

    public fun fraction(id: String): Double = achievements[id]?.fraction ?: 0.0

    /** All achievements in definition order. */
    public fun list(): List<AchievementState> = achievements.values.toList()

    public fun unlockedCount(): Int = achievements.values.count { it.unlocked }

    /** Serializable snapshot for save files: id -> progress/unlocked. */
    public fun snapshot(): RotValue =
        RotValue.MapValue(
            achievements.mapValues { (_, state) ->
                RotValue.MapValue(
                    linkedMapOf(
                        "progress" to RotValue.IntValue(state.progress),
                        "unlocked" to RotValue.BoolValue(state.unlocked),
                    ),
                )
            },
        )

    /**
     * Restores progress from [snapshot]; unknown ids are ignored (a save
     * from a newer build must still load) and progress never goes
     * backwards.
     */
    public fun restore(snapshot: RotValue): RotOutcome<Int> {
        val entries =
            (snapshot as? RotValue.MapValue)?.entries
                ?: return rotErr(RotError.typeMismatch("Map", snapshot.typeName, "achievement snapshot"))
        var restored = 0
        for ((id, value) in entries) {
            val current = achievements[id] ?: continue
            val fields = (value as? RotValue.MapValue)?.entries ?: continue
            val progress = (fields["progress"] as? RotValue.IntValue)?.value ?: current.progress
            val unlocked = (fields["unlocked"] as? RotValue.BoolValue)?.value ?: current.unlocked
            achievements[id] =
                current.copy(
                    progress = maxOf(current.progress, progress).coerceAtMost(current.target),
                    unlocked = current.unlocked || unlocked,
                )
            restored += 1
        }
        return rotOk(restored)
    }

    /** Clears progress and unlocks, keeping definitions (new game plus). */
    public fun reset() {
        for ((id, state) in achievements) {
            achievements[id] = state.copy(progress = 0, unlocked = false)
        }
    }
}

/**
 * String tables with locale fallback, interpolation and plurals.
 *
 * Lookup order for locale `es-AR` with default `en`: `es-AR`, then `es`,
 * then `en`. Plural keys are stored as `<key>.one` / `<key>.other` (and
 * optional `<key>.zero`); the count is available as `{count}`. Missing
 * keys render as the key itself and are recorded in [missingKeys] so a
 * QA pass can list every untranslated string a playthrough touched.
 */
public class GameLocalization(
    public val defaultLocale: String = "en",
) {
    private val tables = LinkedHashMap<String, MutableMap<String, String>>()
    private val missing = LinkedHashSet<String>()

    public var locale: String = defaultLocale
        private set

    /** Switches the active locale; unknown locales fall back at lookup. */
    public fun setLocale(locale: String) {
        require(locale.isNotBlank()) { "locale must not be blank" }
        this.locale = locale
    }

    /** Merges [entries] into the table for [locale]. */
    public fun setTable(
        locale: String,
        entries: Map<String, String>,
    ) {
        tables.getOrPut(locale) { mutableMapOf() }.putAll(entries)
    }

    public fun locales(): List<String> = tables.keys.sorted()

    /** Fallback chain for [locale], most specific first. */
    public fun fallbackChain(locale: String = this.locale): List<String> {
        val chain = mutableListOf<String>()
        var current = locale
        while (true) {
            chain += current
            val cut = current.lastIndexOf('-')
            if (cut <= 0) break
            current = current.substring(0, cut)
        }
        if (defaultLocale !in chain) chain += defaultLocale
        return chain
    }

    private fun lookup(key: String): String? {
        for (candidate in fallbackChain()) {
            tables[candidate]?.get(key)?.let { return it }
        }
        return null
    }

    /** True when [key] resolves in the active locale or its fallbacks. */
    public fun hasKey(key: String): Boolean = lookup(key) != null

    /**
     * Localized text for [key] with `{name}` interpolation from [params].
     * Unknown parameters stay literal so the mistake is visible in-game.
     */
    public fun text(
        key: String,
        params: Map<String, String> = emptyMap(),
    ): String {
        val template = lookup(key)
        if (template == null) {
            missing += key
            return key
        }
        return interpolate(template, params)
    }

    /**
     * Plural-aware text: picks `<key>.zero` (when present and count is 0),
     * `<key>.one` for 1, `<key>.other` otherwise, falling back to the
     * plain key. `{count}` is always available.
     */
    public fun plural(
        key: String,
        count: Long,
        params: Map<String, String> = emptyMap(),
    ): String {
        val forms =
            when {
                count == 0L -> listOf("$key.zero", "$key.other", key)
                count == 1L || count == -1L -> listOf("$key.one", key)
                else -> listOf("$key.other", key)
            }
        for (form in forms) {
            val template = lookup(form)
            if (template != null) {
                return interpolate(template, params + ("count" to count.toString()))
            }
        }
        missing += key
        return key
    }

    private fun interpolate(
        template: String,
        params: Map<String, String>,
    ): String {
        if (params.isEmpty() || '{' !in template) return template
        val out = StringBuilder()
        var index = 0
        while (index < template.length) {
            val open = template.indexOf('{', index)
            if (open < 0) {
                out.append(template, index, template.length)
                break
            }
            val close = template.indexOf('}', open + 1)
            if (close < 0) {
                out.append(template, index, template.length)
                break
            }
            out.append(template, index, open)
            val name = template.substring(open + 1, close)
            val value = params[name]
            if (value != null) out.append(value) else out.append(template, open, close + 1)
            index = close + 1
        }
        return out.toString()
    }

    /** Keys that were requested but not found, in first-miss order. */
    public fun missingKeys(): List<String> = missing.toList()

    public fun clearMissing() {
        missing.clear()
    }

    /**
     * Fraction of the default locale's keys translated in [locale]
     * (exact table only, no fallback): the number a localization lead
     * watches before shipping a language.
     */
    public fun coverage(locale: String): Double {
        val reference = tables[defaultLocale] ?: return 1.0
        if (reference.isEmpty()) return 1.0
        val table = tables[locale] ?: return 0.0
        val translated = reference.keys.count { it in table }
        return translated.toDouble() / reference.size.toDouble()
    }

    /** Keys present in the default locale but missing from [locale]. */
    public fun untranslatedKeys(locale: String): List<String> {
        val reference = tables[defaultLocale] ?: return emptyList()
        val table = tables[locale] ?: emptyMap()
        return reference.keys.filter { it !in table }.sorted()
    }
}

/** Registers the wave 9 host functions and returns their docs. */
@Suppress("LongMethod") // host registration table
internal fun registerWave9HostApi(
    registry: HostRegistry,
    achievements: GameAchievements,
    localization: GameLocalization,
): List<HostFunctionDoc> {
    val docs = mutableListOf<HostFunctionDoc>()

    fun register(
        name: String,
        category: String,
        summary: String,
        parameters: List<Pair<String, String>>,
        returnType: String,
        body: (List<RotValue>) -> RotValue,
    ) {
        registry.register(
            HostSignature(name, parameters.map { HostParameter(it.first, it.second) }, returnType),
            body,
        )
        val rendered = parameters.joinToString(", ") { "${it.first}: ${it.second}" }
        docs += HostFunctionDoc(name, category, summary, "$name($rendered) -> $returnType")
    }

    fun stringArg(
        args: List<RotValue>,
        index: Int,
    ): String = (args[index] as RotValue.StringValue).value

    fun longArg(
        args: List<RotValue>,
        index: Int,
    ): Long =
        when (val value = args[index]) {
            is RotValue.IntValue -> value.value
            is RotValue.FloatValue -> value.value.toLong()
            else -> 0L
        }

    fun resultMap(outcome: RotOutcome<RotValue>): RotValue = outcome.toRotValue()

    register(
        "achDefine",
        "achievements",
        "Define an achievement (typed result)",
        listOf("id" to "String", "title" to "String", "target" to "Int", "secret" to "Bool"),
        "Map",
    ) { args ->
        resultMap(
            when (
                val defined =
                    achievements.define(
                        stringArg(args, 0),
                        stringArg(args, 1),
                        target = longArg(args, 2),
                        secret = (args[3] as RotValue.BoolValue).value,
                    )
            ) {
                is RotResult.Ok -> rotOk(defined.value.toRotValue())
                is RotResult.Err -> rotErr(defined.error)
            },
        )
    }
    register(
        "achProgress",
        "achievements",
        "Add achievement progress; justUnlocked fires once (typed result)",
        listOf("id" to "String", "amount" to "Int"),
        "Map",
    ) { args ->
        resultMap(
            when (val progressed = achievements.progress(stringArg(args, 0), longArg(args, 1))) {
                is RotResult.Ok -> rotOk(progressed.value.toRotValue())
                is RotResult.Err -> rotErr(progressed.error)
            },
        )
    }
    register(
        "achUnlock",
        "achievements",
        "Unlock an achievement now (typed result)",
        listOf("id" to "String"),
        "Map",
    ) { args ->
        resultMap(
            when (val unlocked = achievements.unlock(stringArg(args, 0))) {
                is RotResult.Ok -> rotOk(unlocked.value.toRotValue())
                is RotResult.Err -> rotErr(unlocked.error)
            },
        )
    }
    register(
        "achUnlocked",
        "achievements",
        "True when the achievement is unlocked",
        listOf("id" to "String"),
        "Bool",
    ) { args -> RotValue.BoolValue(achievements.isUnlocked(stringArg(args, 0))) }
    register(
        "achFraction",
        "achievements",
        "Achievement progress fraction in [0, 1]",
        listOf("id" to "String"),
        "Float",
    ) { args -> RotValue.FloatValue(achievements.fraction(stringArg(args, 0))) }
    register(
        "achList",
        "achievements",
        "All achievements as data (secrets hidden until unlocked)",
        emptyList(),
        "List",
    ) { RotValue.ListValue(achievements.list().map { it.toRotValue() }) }
    register(
        "achSnapshot",
        "achievements",
        "Serializable achievement progress for save files",
        emptyList(),
        "Map",
    ) { achievements.snapshot() }
    register(
        "achRestore",
        "achievements",
        "Restore achievement progress from a snapshot (typed result)",
        listOf("snapshot" to "Map"),
        "Map",
    ) { args ->
        resultMap(
            when (val restored = achievements.restore(args[0])) {
                is RotResult.Ok -> rotOk(RotValue.IntValue(restored.value.toLong()))
                is RotResult.Err -> rotErr(restored.error)
            },
        )
    }

    register(
        "locSetTable",
        "localization",
        "Merge a string table for a locale",
        listOf("locale" to "String", "entries" to "Map"),
        "Unit",
    ) { args ->
        val entries =
            (args[1] as RotValue.MapValue).entries.mapValues { (_, value) ->
                (value as? RotValue.StringValue)?.value ?: ""
            }
        localization.setTable(stringArg(args, 0), entries)
        RotValue.UnitValue
    }
    register(
        "locSetLocale",
        "localization",
        "Switch the active locale (fallback chain applies)",
        listOf("locale" to "String"),
        "Unit",
    ) { args ->
        localization.setLocale(stringArg(args, 0))
        RotValue.UnitValue
    }
    register(
        "locText",
        "localization",
        "Localized text for a key",
        listOf("key" to "String"),
        "String",
    ) { args -> RotValue.StringValue(localization.text(stringArg(args, 0))) }
    register(
        "locTextParams",
        "localization",
        "Localized text with {name} interpolation",
        listOf("key" to "String", "params" to "Map"),
        "String",
    ) { args ->
        val params =
            (args[1] as RotValue.MapValue).entries.mapValues { (_, value) ->
                when (value) {
                    is RotValue.StringValue -> value.value
                    is RotValue.IntValue -> value.value.toString()
                    is RotValue.FloatValue -> value.value.toString()
                    is RotValue.BoolValue -> value.value.toString()
                    else -> ""
                }
            }
        RotValue.StringValue(localization.text(stringArg(args, 0), params))
    }
    register(
        "locPlural",
        "localization",
        "Plural-aware localized text with {count}",
        listOf("key" to "String", "count" to "Int"),
        "String",
    ) { args -> RotValue.StringValue(localization.plural(stringArg(args, 0), longArg(args, 1))) }
    register(
        "locHas",
        "localization",
        "True when a key resolves in the active locale chain",
        listOf("key" to "String"),
        "Bool",
    ) { args -> RotValue.BoolValue(localization.hasKey(stringArg(args, 0))) }
    register(
        "locMissing",
        "localization",
        "Keys requested but not found, for QA",
        emptyList(),
        "List",
    ) { RotValue.ListValue(localization.missingKeys().map { RotValue.StringValue(it) }) }
    register(
        "locCoverage",
        "localization",
        "Translated fraction of the default table for a locale",
        listOf("locale" to "String"),
        "Float",
    ) { args -> RotValue.FloatValue(localization.coverage(stringArg(args, 0))) }

    return docs
}
