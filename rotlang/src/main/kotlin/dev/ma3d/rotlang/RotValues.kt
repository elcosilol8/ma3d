package dev.ma3d.rotlang

/**
 * Pure operations over [RotValue]: rendering, structural equality and ordering,
 * stable hashing, numeric coercion, immutable path access and conversion to and
 * from plain Kotlin values. Everything here is deterministic and allocation of
 * results is explicit: update operations return new values, never mutate.
 */
public object RotValues {
    /** Canonical human rendering, as used by `print`, `str` and diagnostics. */
    public fun render(value: RotValue): String =
        when (value) {
            is RotValue.IntValue -> value.value.toString()
            is RotValue.FloatValue -> renderFloat(value.value)
            is RotValue.BoolValue -> value.value.toString()
            is RotValue.StringValue -> value.value
            RotValue.UnitValue -> "Unit"
            RotValue.NullValue -> "null"
            is RotValue.ListValue -> value.values.joinToString(", ", "[", "]") { render(it) }
            is RotValue.MapValue ->
                value.entries.entries.joinToString(", ", "{", "}") { (k, v) ->
                    "$k: ${render(v)}"
                }
            is RotValue.FunctionValue -> "<fn ${value.functionName}>"
        }

    /** Debug rendering: strings quoted, structure explicit. Round-trips through [RotJson] for data values. */
    public fun debug(value: RotValue): String =
        when (value) {
            is RotValue.StringValue -> RotJson.quote(value.value)
            is RotValue.ListValue -> value.values.joinToString(", ", "[", "]") { debug(it) }
            is RotValue.MapValue ->
                value.entries.entries.joinToString(", ", "{", "}") { (k, v) ->
                    "${RotJson.quote(k)}: ${debug(v)}"
                }
            else -> render(value)
        }

    public fun renderFloat(value: Double): String =
        when {
            value.isNaN() -> "NaN"
            value == Double.POSITIVE_INFINITY -> "Infinity"
            value == Double.NEGATIVE_INFINITY -> "-Infinity"
            value == value.toLong().toDouble() && value in -1e15..1e15 -> "${value.toLong()}.0"
            else -> value.toString()
        }

    /**
     * Structural equality with numeric cross-type comparison (1 == 1.0), deep
     * list/map comparison and function identity by name plus captures.
     */
    public fun deepEquals(
        left: RotValue,
        right: RotValue,
    ): Boolean =
        when {
            left is RotValue.IntValue && right is RotValue.FloatValue ->
                left.value.toDouble() == right.value
            left is RotValue.FloatValue && right is RotValue.IntValue ->
                left.value == right.value.toDouble()
            left is RotValue.ListValue && right is RotValue.ListValue ->
                left.values.size == right.values.size &&
                    left.values.zip(right.values).all { (a, b) -> deepEquals(a, b) }
            left is RotValue.MapValue && right is RotValue.MapValue ->
                left.entries.keys == right.entries.keys &&
                    left.entries.all { (k, v) -> deepEquals(v, right.entries.getValue(k)) }
            left is RotValue.FunctionValue && right is RotValue.FunctionValue ->
                left.functionName == right.functionName &&
                    left.captures.size == right.captures.size &&
                    left.captures.zip(right.captures).all { (a, b) -> deepEquals(a, b) }
            else -> left == right
        }

    /**
     * Total order for sorting: Null < Bool < numbers < String < List < Map <
     * Function < Unit. Numbers compare numerically across Int/Float; lists and
     * maps compare lexicographically. Returns negative/zero/positive.
     */
    public fun compare(
        left: RotValue,
        right: RotValue,
    ): Int {
        val rankLeft = rank(left)
        val rankRight = rank(right)
        if (rankLeft != rankRight) return rankLeft.compareTo(rankRight)
        return when {
            left is RotValue.BoolValue && right is RotValue.BoolValue ->
                left.value.compareTo(right.value)
            isNumber(left) && isNumber(right) -> compareNumbers(left, right)
            left is RotValue.StringValue && right is RotValue.StringValue ->
                left.value.compareTo(right.value)
            left is RotValue.ListValue && right is RotValue.ListValue ->
                compareLists(left.values, right.values)
            left is RotValue.MapValue && right is RotValue.MapValue ->
                compareMaps(left.entries, right.entries)
            left is RotValue.FunctionValue && right is RotValue.FunctionValue ->
                left.functionName.compareTo(right.functionName)
            else -> 0
        }
    }

    /** Numeric compare across Int/Float; NaN sorts after every number. */
    private fun compareNumbers(
        left: RotValue,
        right: RotValue,
    ): Int {
        val a = asDouble(left) ?: 0.0
        val b = asDouble(right) ?: 0.0
        return when {
            a.isNaN() && b.isNaN() -> 0
            a.isNaN() -> 1
            b.isNaN() -> -1
            else -> a.compareTo(b)
        }
    }

    private fun compareLists(
        left: List<RotValue>,
        right: List<RotValue>,
    ): Int {
        val common = minOf(left.size, right.size)
        for (i in 0 until common) {
            val c = compare(left[i], right[i])
            if (c != 0) return c
        }
        return left.size.compareTo(right.size)
    }

    private fun compareMaps(
        left: Map<String, RotValue>,
        right: Map<String, RotValue>,
    ): Int {
        val aKeys = left.keys.sorted()
        val bKeys = right.keys.sorted()
        val common = minOf(aKeys.size, bKeys.size)
        for (i in 0 until common) {
            val kc = aKeys[i].compareTo(bKeys[i])
            if (kc != 0) return kc
            val vc = compare(left.getValue(aKeys[i]), right.getValue(bKeys[i]))
            if (vc != 0) return vc
        }
        return aKeys.size.compareTo(bKeys.size)
    }

    private fun rank(value: RotValue): Int =
        when (value) {
            RotValue.NullValue -> 0
            is RotValue.BoolValue -> 1
            is RotValue.IntValue, is RotValue.FloatValue -> 2
            is RotValue.StringValue -> 3
            is RotValue.ListValue -> 4
            is RotValue.MapValue -> 5
            is RotValue.FunctionValue -> 6
            RotValue.UnitValue -> 7
        }

    /** Stable FNV-1a hash of the canonical debug form; equal values hash equally. */
    public fun stableHash(value: RotValue): Long {
        var hash = -3750763034362895579L // FNV offset basis
        val text = debug(value)
        for (ch in text) {
            hash = hash xor ch.code.toLong()
            hash *= 1099511628211L // FNV prime
        }
        return hash
    }

    public fun isNumber(value: RotValue): Boolean = value is RotValue.IntValue || value is RotValue.FloatValue

    public fun asDouble(value: RotValue): Double? =
        when (value) {
            is RotValue.IntValue -> value.value.toDouble()
            is RotValue.FloatValue -> value.value
            else -> null
        }

    public fun asLong(value: RotValue): Long? =
        when (value) {
            is RotValue.IntValue -> value.value
            is RotValue.FloatValue ->
                if (value.value == value.value.toLong().toDouble()) value.value.toLong() else null
            else -> null
        }

    public fun asString(value: RotValue): String? = (value as? RotValue.StringValue)?.value

    public fun asBool(value: RotValue): Boolean? = (value as? RotValue.BoolValue)?.value

    public fun asList(value: RotValue): List<RotValue>? = (value as? RotValue.ListValue)?.values

    public fun asMap(value: RotValue): Map<String, RotValue>? = (value as? RotValue.MapValue)?.entries

    /** Script truthiness for host-side convenience: only `false` and `null` are falsy. */
    public fun truthy(value: RotValue): Boolean =
        when (value) {
            RotValue.NullValue -> false
            is RotValue.BoolValue -> value.value
            else -> true
        }

    /** Number of scalar leaves; containers count their children recursively. */
    public fun leafCount(value: RotValue): Int =
        when (value) {
            is RotValue.ListValue -> value.values.sumOf { leafCount(it) }
            is RotValue.MapValue -> value.entries.values.sumOf { leafCount(it) }
            is RotValue.FunctionValue -> 1 + value.captures.sumOf { leafCount(it) }
            else -> 1
        }

    /** Maximum nesting depth; scalars are depth 1, empty containers depth 1. */
    public fun depth(value: RotValue): Int =
        when (value) {
            is RotValue.ListValue -> 1 + (value.values.maxOfOrNull { depth(it) } ?: 0)
            is RotValue.MapValue -> 1 + (value.entries.values.maxOfOrNull { depth(it) } ?: 0)
            else -> 1
        }

    /** Deep copy; lists/maps are rebuilt so later host mutation cannot alias. */
    public fun deepCopy(value: RotValue): RotValue =
        when (value) {
            is RotValue.ListValue -> RotValue.ListValue(value.values.map { deepCopy(it) })
            is RotValue.MapValue ->
                RotValue.MapValue(value.entries.mapValues { (_, v) -> deepCopy(v) })
            is RotValue.FunctionValue ->
                RotValue.FunctionValue(value.functionName, value.captures.map { deepCopy(it) })
            else -> value
        }

    /**
     * Reads a dotted/indexed path such as `player.stats[0].hp` or `a.b.2`.
     * Returns null when any step misses. An empty path returns [value] itself.
     */
    public fun getPath(
        value: RotValue,
        path: String,
    ): RotValue? {
        if (path.isBlank()) return value
        var current: RotValue = value
        for (segment in parsePath(path)) {
            current =
                when (segment) {
                    is PathSegment.Key ->
                        (current as? RotValue.MapValue)?.entries?.get(segment.name)
                            ?: return null
                    is PathSegment.Index ->
                        when (val c = current) {
                            is RotValue.ListValue -> c.values.getOrNull(segment.index) ?: return null
                            is RotValue.MapValue -> c.entries[segment.index.toString()] ?: return null
                            else -> return null
                        }
                }
        }
        return current
    }

    /**
     * Returns a copy of [value] with [path] set to [replacement], creating
     * intermediate maps where needed. List indices must already exist.
     * Returns null when the path cannot be applied (bad list index, scalar in
     * the way of a key step on a non-map).
     */
    public fun setPath(
        value: RotValue,
        path: String,
        replacement: RotValue,
    ): RotValue? {
        val segments = parsePath(path)
        if (segments.isEmpty()) return replacement

        fun set(
            current: RotValue?,
            rest: List<PathSegment>,
        ): RotValue? {
            if (rest.isEmpty()) return replacement
            return when (val head = rest.first()) {
                is PathSegment.Key -> {
                    val base =
                        when (current) {
                            null, RotValue.NullValue -> emptyMap()
                            is RotValue.MapValue -> current.entries
                            else -> return null
                        }
                    val child = set(base[head.name], rest.drop(1)) ?: return null
                    RotValue.MapValue(base + (head.name to child))
                }
                is PathSegment.Index -> {
                    val list = (current as? RotValue.ListValue)?.values ?: return null
                    if (head.index !in list.indices) return null
                    val child = set(list[head.index], rest.drop(1)) ?: return null
                    RotValue.ListValue(list.mapIndexed { i, v -> if (i == head.index) child else v })
                }
            }
        }
        return set(value, segments)
    }

    /** Removes a map key or list element at [path]; null when the path misses. */
    public fun removePath(
        value: RotValue,
        path: String,
    ): RotValue? {
        val segments = parsePath(path)
        if (segments.isEmpty()) return null

        fun remove(
            current: RotValue,
            rest: List<PathSegment>,
        ): RotValue? {
            val head = rest.first()
            val last = rest.size == 1
            return when (head) {
                is PathSegment.Key -> {
                    val map = (current as? RotValue.MapValue)?.entries ?: return null
                    if (head.name !in map) return null
                    if (last) {
                        RotValue.MapValue(map - head.name)
                    } else {
                        val child = remove(map.getValue(head.name), rest.drop(1)) ?: return null
                        RotValue.MapValue(map + (head.name to child))
                    }
                }
                is PathSegment.Index -> {
                    val list = (current as? RotValue.ListValue)?.values ?: return null
                    if (head.index !in list.indices) return null
                    if (last) {
                        RotValue.ListValue(list.filterIndexed { i, _ -> i != head.index })
                    } else {
                        val child = remove(list[head.index], rest.drop(1)) ?: return null
                        RotValue.ListValue(list.mapIndexed { i, v -> if (i == head.index) child else v })
                    }
                }
            }
        }
        return remove(value, segments)
    }

    public sealed interface PathSegment {
        public data class Key(
            public val name: String,
        ) : PathSegment

        public data class Index(
            public val index: Int,
        ) : PathSegment
    }

    /** Parses `a.b[0].c`, `a.0` and `a["key with spaces"]` path syntax. */
    public fun parsePath(path: String): List<PathSegment> {
        val segments = mutableListOf<PathSegment>()
        var i = 0
        val n = path.length
        while (i < n) {
            when {
                path[i] == '.' -> i++
                path[i] == '[' -> {
                    val close = path.indexOf(']', i)
                    require(close > i) { "Unclosed '[' in path '$path'" }
                    val inner = path.substring(i + 1, close).trim()
                    if (inner.length >= 2 && inner.first() == '"' && inner.last() == '"') {
                        segments += PathSegment.Key(inner.substring(1, inner.length - 1))
                    } else {
                        val index =
                            inner.toIntOrNull()
                                ?: throw IllegalArgumentException("Bad index '$inner' in path '$path'")
                        segments += PathSegment.Index(index)
                    }
                    i = close + 1
                }
                else -> {
                    var j = i
                    while (j < n && path[j] != '.' && path[j] != '[') j++
                    val name = path.substring(i, j)
                    val asIndex = name.toIntOrNull()
                    if (asIndex != null && segments.isNotEmpty()) {
                        segments += PathSegment.Index(asIndex)
                    } else if (name.isNotEmpty()) {
                        segments += PathSegment.Key(name)
                    }
                    i = j
                }
            }
        }
        return segments
    }

    /** All leaf paths of a data value, e.g. `a.b`, `items[0]`. Functions are leaves. */
    public fun leafPaths(
        value: RotValue,
        prefix: String = "",
    ): List<String> =
        when (value) {
            is RotValue.ListValue ->
                if (value.values.isEmpty()) {
                    listOf(prefix)
                } else {
                    value.values.flatMapIndexed { index, child -> leafPaths(child, "$prefix[$index]") }
                }
            is RotValue.MapValue ->
                if (value.entries.isEmpty()) {
                    listOf(prefix)
                } else {
                    value.entries.flatMap { (key, child) ->
                        leafPaths(child, if (prefix.isEmpty()) key else "$prefix.$key")
                    }
                }
            else -> listOf(prefix)
        }

    /** Converts to plain Kotlin: Long/Double/Boolean/String/List/Map/null. Unit and Function become null/name. */
    public fun toKotlin(value: RotValue): Any? =
        when (value) {
            is RotValue.IntValue -> value.value
            is RotValue.FloatValue -> value.value
            is RotValue.BoolValue -> value.value
            is RotValue.StringValue -> value.value
            RotValue.UnitValue, RotValue.NullValue -> null
            is RotValue.ListValue -> value.values.map { toKotlin(it) }
            is RotValue.MapValue -> value.entries.mapValues { (_, v) -> toKotlin(v) }
            is RotValue.FunctionValue -> "<fn ${value.functionName}>"
        }

    /** Converts plain Kotlin values; unsupported types throw [IllegalArgumentException]. */
    public fun fromKotlin(value: Any?): RotValue =
        when (value) {
            null -> RotValue.NullValue
            is RotValue -> value
            is Long -> RotValue.IntValue(value)
            is Int -> RotValue.IntValue(value.toLong())
            is Short -> RotValue.IntValue(value.toLong())
            is Byte -> RotValue.IntValue(value.toLong())
            is Double -> RotValue.FloatValue(value)
            is Float -> RotValue.FloatValue(value.toDouble())
            is Boolean -> RotValue.BoolValue(value)
            is String -> RotValue.StringValue(value)
            is Char -> RotValue.StringValue(value.toString())
            is List<*> -> RotValue.ListValue(value.map { fromKotlin(it) })
            is Array<*> -> RotValue.ListValue(value.map { fromKotlin(it) })
            is Map<*, *> ->
                RotValue.MapValue(
                    value.entries.associate { (k, v) -> k.toString() to fromKotlin(v) },
                )
            else -> throw IllegalArgumentException(
                "Cannot convert ${value::class.simpleName} to a RotValue",
            )
        }

    /** Merges two maps (right wins); non-maps are returned as [right]. */
    public fun merge(
        left: RotValue,
        right: RotValue,
    ): RotValue =
        if (left is RotValue.MapValue && right is RotValue.MapValue) {
            RotValue.MapValue(left.entries + right.entries)
        } else {
            right
        }

    /** Deep merge: nested maps merge recursively, other values are replaced by the right side. */
    public fun deepMerge(
        left: RotValue,
        right: RotValue,
    ): RotValue =
        if (left is RotValue.MapValue && right is RotValue.MapValue) {
            val result = LinkedHashMap(left.entries)
            for ((key, value) in right.entries) {
                val existing = result[key]
                result[key] = if (existing != null) deepMerge(existing, value) else value
            }
            RotValue.MapValue(result)
        } else {
            right
        }

    /** Structural diff: paths whose leaf values differ between [left] and [right]. */
    public fun diffPaths(
        left: RotValue,
        right: RotValue,
        prefix: String = "",
    ): List<String> {
        if (deepEquals(left, right)) return emptyList()
        return when {
            left is RotValue.MapValue && right is RotValue.MapValue -> {
                val keys = (left.entries.keys + right.entries.keys).sorted()
                keys.flatMap { key ->
                    val childPrefix = if (prefix.isEmpty()) key else "$prefix.$key"
                    val a = left.entries[key]
                    val b = right.entries[key]
                    if (a == null || b == null) listOf(childPrefix) else diffPaths(a, b, childPrefix)
                }
            }
            left is RotValue.ListValue && right is RotValue.ListValue -> {
                val size = maxOf(left.values.size, right.values.size)
                (0 until size).flatMap { index ->
                    val childPrefix = "$prefix[$index]"
                    val a = left.values.getOrNull(index)
                    val b = right.values.getOrNull(index)
                    if (a == null || b == null) listOf(childPrefix) else diffPaths(a, b, childPrefix)
                }
            }
            else -> listOf(prefix)
        }
    }

    public fun int(value: Long): RotValue = RotValue.IntValue(value)

    public fun float(value: Double): RotValue = RotValue.FloatValue(value)

    public fun bool(value: Boolean): RotValue = RotValue.BoolValue(value)

    public fun string(value: String): RotValue = RotValue.StringValue(value)

    public fun list(vararg values: RotValue): RotValue = RotValue.ListValue(values.toList())

    public fun map(vararg entries: Pair<String, RotValue>): RotValue = RotValue.MapValue(linkedMapOf(*entries))
}
