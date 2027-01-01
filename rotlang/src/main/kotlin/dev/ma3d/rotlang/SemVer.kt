package dev.ma3d.rotlang

/**
 * Semantic versions (semver.org 2.0.0) and version ranges, the foundation of
 * the Rotlang package manager. Ranges support the npm-style grammar subset:
 * exact, `^`, `~`, comparison operators, `x` wildcards, hyphen ranges, `||`
 * alternation and space-separated conjunction.
 */
public data class SemVer(
    public val major: Long,
    public val minor: Long,
    public val patch: Long,
    public val prerelease: List<String> = emptyList(),
    public val build: String = "",
) : Comparable<SemVer> {
    init {
        require(major >= 0 && minor >= 0 && patch >= 0) { "Version components must be non-negative" }
    }

    public val isPrerelease: Boolean
        get() = prerelease.isNotEmpty()

    override fun compareTo(other: SemVer): Int {
        major.compareTo(other.major).let { if (it != 0) return it }
        minor.compareTo(other.minor).let { if (it != 0) return it }
        patch.compareTo(other.patch).let { if (it != 0) return it }
        // A release outranks any prerelease of the same core version.
        if (prerelease.isEmpty() && other.prerelease.isEmpty()) return 0
        if (prerelease.isEmpty()) return 1
        if (other.prerelease.isEmpty()) return -1
        val common = minOf(prerelease.size, other.prerelease.size)
        for (i in 0 until common) {
            val a = prerelease[i]
            val b = other.prerelease[i]
            if (a == b) continue
            val aNum = a.toLongOrNull()
            val bNum = b.toLongOrNull()
            return when {
                aNum != null && bNum != null -> aNum.compareTo(bNum)
                aNum != null -> -1 // numeric identifiers rank below alphanumeric
                bNum != null -> 1
                else -> a.compareTo(b)
            }
        }
        return prerelease.size.compareTo(other.prerelease.size)
    }

    override fun toString(): String {
        val core = "$major.$minor.$patch"
        val pre = if (prerelease.isEmpty()) "" else "-" + prerelease.joinToString(".")
        val meta = if (build.isEmpty()) "" else "+$build"
        return core + pre + meta
    }

    public fun bumpMajor(): SemVer = SemVer(major + 1, 0, 0)

    public fun bumpMinor(): SemVer = SemVer(major, minor + 1, 0)

    public fun bumpPatch(): SemVer = SemVer(major, minor, patch + 1)

    public fun release(): SemVer = SemVer(major, minor, patch)

    public companion object {
        /** Parses a full `MAJOR.MINOR.PATCH[-pre][+build]` version; null when invalid. */
        public fun parse(text: String): SemVer? {
            val trimmed = text.trim().removePrefix("v").removePrefix("=")
            if (trimmed.isEmpty()) return null
            val buildSplit = trimmed.split('+', limit = 2)
            val build = buildSplit.getOrElse(1) { "" }
            if (build.isNotEmpty() && !build.all { it.isLetterOrDigit() || it == '-' || it == '.' }) {
                return null
            }
            val preSplit = buildSplit[0].split('-', limit = 2)
            val core = preSplit[0].split('.')
            if (core.size != 3) return null
            val numbers =
                core.map { part ->
                    if (part.isEmpty() || !part.all { it.isDigit() }) return null
                    if (part.length > 1 && part.startsWith("0")) return null // no leading zeros
                    part.toLongOrNull() ?: return null
                }
            val prerelease =
                if (preSplit.size == 2) {
                    if (preSplit[1].isEmpty()) return null
                    val ids = preSplit[1].split('.')
                    for (id in ids) {
                        if (id.isEmpty() || !id.all { it.isLetterOrDigit() || it == '-' }) return null
                        if (id.all { it.isDigit() } && id.length > 1 && id.startsWith("0")) return null
                    }
                    ids
                } else {
                    emptyList()
                }
            return SemVer(numbers[0], numbers[1], numbers[2], prerelease, build)
        }
    }
}

/** A parsed version range; [matches] follows npm semantics for the supported grammar. */
public class VersionRange private constructor(
    public val source: String,
    private val alternatives: List<List<Comparator>>,
) {
    private data class Comparator(
        val op: String,
        val version: SemVer,
    ) {
        fun test(candidate: SemVer): Boolean =
            when (op) {
                "=" -> candidate.compareTo(version) == 0
                ">" -> candidate > version
                ">=" -> candidate >= version
                "<" -> candidate < version
                "<=" -> candidate <= version
                else -> false
            }
    }

    public fun matches(candidate: SemVer): Boolean {
        return alternatives.any { comparators ->
            if (!comparators.all { it.test(candidate) }) return@any false
            // npm rule: a prerelease only matches when some comparator in the
            // alternative names a prerelease with the same core version.
            if (!candidate.isPrerelease) return@any true
            comparators.any { comparator ->
                comparator.version.isPrerelease &&
                    comparator.version.major == candidate.major &&
                    comparator.version.minor == candidate.minor &&
                    comparator.version.patch == candidate.patch
            }
        }
    }

    /** Highest version in [candidates] satisfying this range, or null. */
    public fun bestOf(candidates: Collection<SemVer>): SemVer? = candidates.filter { matches(it) }.maxOrNull()

    override fun toString(): String = source

    public companion object {
        public val ANY: VersionRange = VersionRange("*", listOf(emptyList()))

        /** Parses [text]; null when the range grammar is invalid. */
        public fun parse(text: String): VersionRange? {
            val trimmed = text.trim()
            if (trimmed.isEmpty() || trimmed == "*" || trimmed.equals("latest", ignoreCase = true)) {
                return VersionRange(if (trimmed.isEmpty()) "*" else trimmed, listOf(emptyList()))
            }
            val alternatives = mutableListOf<List<Comparator>>()
            for (alternative in trimmed.split("||")) {
                val part = alternative.trim()
                if (part.isEmpty()) return null
                val comparators = parseAlternative(part) ?: return null
                alternatives += comparators
            }
            return VersionRange(trimmed, alternatives)
        }

        private fun parseAlternative(part: String): List<Comparator>? {
            // Hyphen range: 1.2.3 - 2.3.4 (partial bounds widen like npm).
            val hyphen = Regex("""^(\S+)\s+-\s+(\S+)$""").matchEntire(part)
            if (hyphen != null) {
                val low = parsePartial(hyphen.groupValues[1]) ?: return null
                val high = parsePartial(hyphen.groupValues[2]) ?: return null
                val result = mutableListOf(Comparator(">=", low.floor()))
                val ceiling = high.ceilingExclusive()
                if (ceiling != null) {
                    result += Comparator("<", ceiling)
                } else {
                    result += Comparator("<=", high.floor())
                }
                return result
            }
            val comparators = mutableListOf<Comparator>()
            for (token in part.split(Regex("""\s+""")).filter { it.isNotEmpty() }) {
                comparators += parseComparator(token) ?: return null
            }
            return comparators
        }

        private class Partial(
            val major: Long?,
            val minor: Long?,
            val patch: Long?,
            val prerelease: List<String>,
        ) {
            fun floor(): SemVer = SemVer(major ?: 0, minor ?: 0, patch ?: 0, prerelease)

            fun ceilingExclusive(): SemVer? =
                when {
                    major == null -> null
                    minor == null -> SemVer(major + 1, 0, 0)
                    patch == null -> SemVer(major, minor + 1, 0)
                    else -> null
                }

            val isFull: Boolean get() = major != null && minor != null && patch != null
        }

        private fun parsePartial(text: String): Partial? {
            val cleaned = text.trim().removePrefix("v")
            if (cleaned.isEmpty()) return null
            val preSplit = cleaned.split('-', limit = 2)
            val core = preSplit[0].split('.')
            if (core.size > 3) return null

            fun component(index: Int): Long?? {
                val raw = core.getOrNull(index) ?: return null
                if (raw == "x" || raw == "X" || raw == "*") return null
                if (raw.isEmpty() || !raw.all { it.isDigit() }) return null
                return raw.toLongOrNull()
            }
            // Distinguish "invalid" from "wildcard": re-check raw text.
            for (raw in core) {
                if (raw != "x" &&
                    raw != "X" &&
                    raw != "*" &&
                    (raw.isEmpty() || !raw.all { it.isDigit() })
                ) {
                    return null
                }
            }
            val prerelease =
                if (preSplit.size == 2) {
                    if (preSplit[1].isEmpty()) return null
                    preSplit[1].split('.')
                } else {
                    emptyList()
                }
            return Partial(component(0), component(1), component(2), prerelease)
        }

        private fun parseComparator(token: String): List<Comparator>? {
            if (token == "*" || token == "x" || token == "X") return emptyList()
            val operators = listOf(">=", "<=", ">", "<", "=", "^", "~")
            var op = ""
            var rest = token
            for (candidate in operators) {
                if (token.startsWith(candidate)) {
                    op = candidate
                    rest = token.substring(candidate.length)
                    break
                }
            }
            val partial = parsePartial(rest) ?: return null
            val floor = partial.floor()
            return when (op) {
                "", "=" -> exactComparators(partial, floor)
                "^" -> caretComparators(partial, floor)
                "~" -> tildeComparators(partial, floor)
                ">" -> boundedComparators(partial, floor, ">=", ">")
                "<=" -> boundedComparators(partial, floor, "<", "<=")
                ">=", "<" -> listOf(Comparator(op, floor))
                else -> null
            }
        }

        private fun exactComparators(
            partial: Partial,
            floor: SemVer,
        ): List<Comparator> {
            val ceiling = partial.ceilingExclusive()
            return when {
                partial.major == null -> emptyList()
                ceiling != null -> listOf(Comparator(">=", floor), Comparator("<", ceiling))
                else -> listOf(Comparator("=", floor))
            }
        }

        private fun caretComparators(
            partial: Partial,
            floor: SemVer,
        ): List<Comparator> {
            if (partial.major == null) return emptyList()
            val ceiling =
                when {
                    floor.major > 0 -> SemVer(floor.major + 1, 0, 0)
                    floor.minor > 0 -> SemVer(0, floor.minor + 1, 0)
                    partial.minor == null -> SemVer(1, 0, 0)
                    partial.patch == null -> SemVer(0, floor.minor + 1, 0)
                    else -> SemVer(0, 0, floor.patch + 1)
                }
            return listOf(Comparator(">=", floor), Comparator("<", ceiling))
        }

        private fun tildeComparators(
            partial: Partial,
            floor: SemVer,
        ): List<Comparator> {
            if (partial.major == null) return emptyList()
            val ceiling =
                if (partial.minor == null) {
                    SemVer(floor.major + 1, 0, 0)
                } else {
                    SemVer(floor.major, floor.minor + 1, 0)
                }
            return listOf(Comparator(">=", floor), Comparator("<", ceiling))
        }

        /** `>` / `<=` over a partial version widen to the next ceiling. */
        private fun boundedComparators(
            partial: Partial,
            floor: SemVer,
            widenedOp: String,
            plainOp: String,
        ): List<Comparator> {
            val ceiling = partial.ceilingExclusive()
            return if (ceiling != null && !partial.isFull) {
                listOf(Comparator(widenedOp, ceiling))
            } else {
                listOf(Comparator(plainOp, floor))
            }
        }
    }
}
