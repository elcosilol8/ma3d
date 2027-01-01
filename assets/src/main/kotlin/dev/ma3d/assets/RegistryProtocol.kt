package dev.ma3d.assets

/**
 * Open package registry protocol (Emanuel's decision: open registry first,
 * paid store later; nothing is published to Maven until the domain exists).
 *
 * This module is the shared core the toolchain CLI, Studio and a future
 * registry server all speak: semantic versions and ranges, package metadata
 * with checksums and signer fingerprints, a backtracking dependency resolver
 * that explains conflicts, and the deterministic text index / lockfile
 * formats. Transport (HTTPS) lives in the CLI; resolution and verification
 * live here so they are testable offline and identical everywhere.
 */
public data class SemVer(
    public val major: Int,
    public val minor: Int,
    public val patch: Int,
    public val prerelease: List<String> = emptyList(),
    public val build: String = "",
) : Comparable<SemVer> {
    init {
        require(major >= 0 && minor >= 0 && patch >= 0) { "version components must not be negative" }
    }

    public val isPrerelease: Boolean get() = prerelease.isNotEmpty()

    override fun compareTo(other: SemVer): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        // A release outranks any of its prereleases.
        if (prerelease.isEmpty() && other.prerelease.isNotEmpty()) return 1
        if (prerelease.isNotEmpty() && other.prerelease.isEmpty()) return -1
        for (index in 0 until minOf(prerelease.size, other.prerelease.size)) {
            val mine = prerelease[index]
            val theirs = other.prerelease[index]
            val mineNumber = mine.toLongOrNull()
            val theirsNumber = theirs.toLongOrNull()
            val comparison =
                when {
                    mineNumber != null && theirsNumber != null -> mineNumber.compareTo(theirsNumber)
                    mineNumber != null -> -1
                    theirsNumber != null -> 1
                    else -> mine.compareTo(theirs)
                }
            if (comparison != 0) return comparison
        }
        return prerelease.size.compareTo(other.prerelease.size)
    }

    override fun toString(): String {
        val base = "$major.$minor.$patch"
        val pre = if (prerelease.isEmpty()) "" else "-" + prerelease.joinToString(".")
        val buildSuffix = if (build.isEmpty()) "" else "+$build"
        return base + pre + buildSuffix
    }

    /** Next version after a breaking change under 0.x rules (minor bumps). */
    public fun nextBreaking(): SemVer = if (major == 0) SemVer(0, minor + 1, 0) else SemVer(major + 1, 0, 0)

    public companion object {
        public fun parse(text: String): SemVer {
            val trimmed = text.trim().removePrefix("v")
            val buildSplit = trimmed.split('+', limit = 2)
            val coreAndPre = buildSplit[0].split('-', limit = 2)
            val core = coreAndPre[0].split('.')
            if (core.size != 3) {
                throw BinaryFormatException("version '$text' is not MAJOR.MINOR.PATCH")
            }
            val numbers =
                core.map { part ->
                    part.toIntOrNull()?.takeIf { it >= 0 && (part.length == 1 || !part.startsWith("0")) }
                        ?: throw BinaryFormatException("version '$text' has invalid component '$part'")
                }
            val prerelease =
                if (coreAndPre.size == 2) {
                    coreAndPre[1].split('.').also { parts ->
                        if (parts.any { it.isEmpty() }) {
                            throw BinaryFormatException("version '$text' has an empty prerelease identifier")
                        }
                    }
                } else {
                    emptyList()
                }
            return SemVer(numbers[0], numbers[1], numbers[2], prerelease, buildSplit.getOrElse(1) { "" })
        }

        public fun parseOrNull(text: String): SemVer? =
            try {
                parse(text)
            } catch (error: BinaryFormatException) {
                null
            }
    }
}

/**
 * Version requirement: comma-separated comparators (`>=1.2.0, <2.0.0`),
 * caret (`^1.2.3`, `^0.2.3` pins minor), tilde (`~1.2.3` pins minor),
 * wildcards (`1.2.x`, `*`) and exact (`=1.2.3` or bare `1.2.3`).
 */
public class VersionRequirement private constructor(
    public val text: String,
    private val comparators: List<Comparator>,
) {
    private data class Comparator(
        val operator: String,
        val version: SemVer,
    )

    public fun satisfiedBy(version: SemVer): Boolean {
        if (version.isPrerelease && comparators.none { it.version.isPrerelease }) {
            // Prereleases only match when a comparator names one, matching
            // npm/cargo behaviour so `^1.0.0` never pulls a beta.
            if (comparators.isNotEmpty()) return false
        }
        return comparators.all { comparator ->
            val comparison = version.compareTo(comparator.version)
            when (comparator.operator) {
                "=" -> comparison == 0
                ">" -> comparison > 0
                ">=" -> comparison >= 0
                "<" -> comparison < 0
                "<=" -> comparison <= 0
                "!=" -> comparison != 0
                else -> false
            }
        }
    }

    public fun intersect(other: VersionRequirement): VersionRequirement =
        VersionRequirement("$text, ${other.text}", comparators + other.comparators)

    /** True when no version can satisfy both (checked on comparator bounds). */
    public fun conflictsWith(other: VersionRequirement): Boolean {
        val combined = comparators + other.comparators
        var lower: SemVer? = null
        var lowerInclusive = true
        var upper: SemVer? = null
        var upperInclusive = true
        val exacts = mutableSetOf<SemVer>()
        for (comparator in combined) {
            when (comparator.operator) {
                "=" -> exacts.add(comparator.version)
                ">", ">=" -> {
                    val inclusive = comparator.operator == ">="
                    if (lower == null ||
                        comparator.version > lower ||
                        (comparator.version == lower && !inclusive)
                    ) {
                        lower = comparator.version
                        lowerInclusive = inclusive
                    }
                }
                "<", "<=" -> {
                    val inclusive = comparator.operator == "<="
                    if (upper == null ||
                        comparator.version < upper ||
                        (comparator.version == upper && !inclusive)
                    ) {
                        upper = comparator.version
                        upperInclusive = inclusive
                    }
                }
            }
        }
        if (exacts.size > 1) return true
        val exact = exacts.firstOrNull()
        if (exact != null) {
            return !satisfiedBy(exact) || !other.satisfiedBy(exact)
        }
        if (lower != null && upper != null) {
            if (lower > upper) return true
            if (lower == upper && !(lowerInclusive && upperInclusive)) return true
        }
        return false
    }

    override fun toString(): String = text

    public companion object {
        public val ANY: VersionRequirement = VersionRequirement("*", emptyList())

        public fun parse(text: String): VersionRequirement {
            val trimmed = text.trim()
            if (trimmed.isEmpty() || trimmed == "*") return ANY
            val comparators = mutableListOf<Comparator>()
            for (rawPart in trimmed.split(',')) {
                val part = rawPart.trim()
                if (part.isEmpty() || part == "*") continue
                when {
                    part.startsWith("^") -> {
                        val base = SemVer.parse(part.substring(1).trim())
                        comparators.add(Comparator(">=", base))
                        comparators.add(Comparator("<", base.nextBreaking()))
                    }
                    part.startsWith("~") -> {
                        val base = SemVer.parse(part.substring(1).trim())
                        comparators.add(Comparator(">=", base))
                        comparators.add(Comparator("<", SemVer(base.major, base.minor + 1, 0)))
                    }
                    part.endsWith(".x") || part.endsWith(".*") -> {
                        val prefix = part.dropLast(2).split('.')
                        when (prefix.size) {
                            1 -> {
                                val major =
                                    prefix[0].toIntOrNull()
                                        ?: throw BinaryFormatException("invalid wildcard requirement '$part'")
                                comparators.add(Comparator(">=", SemVer(major, 0, 0)))
                                comparators.add(Comparator("<", SemVer(major + 1, 0, 0)))
                            }
                            2 -> {
                                val major =
                                    prefix[0].toIntOrNull()
                                        ?: throw BinaryFormatException("invalid wildcard requirement '$part'")
                                val minor =
                                    prefix[1].toIntOrNull()
                                        ?: throw BinaryFormatException("invalid wildcard requirement '$part'")
                                comparators.add(Comparator(">=", SemVer(major, minor, 0)))
                                comparators.add(Comparator("<", SemVer(major, minor + 1, 0)))
                            }
                            else -> throw BinaryFormatException("invalid wildcard requirement '$part'")
                        }
                    }
                    else -> {
                        val operators = listOf(">=", "<=", "!=", ">", "<", "=")
                        val operator = operators.firstOrNull { part.startsWith(it) } ?: "="
                        val versionText = part.substring(operator.length).trim()
                        comparators.add(Comparator(operator, SemVer.parse(versionText)))
                    }
                }
            }
            return VersionRequirement(trimmed, comparators)
        }
    }
}

public data class PackageDependency(
    public val name: String,
    public val requirement: VersionRequirement,
)

public class RegistryPackageVersion(
    public val name: String,
    public val version: SemVer,
    public val dependencies: List<PackageDependency>,
    public val checksumSha256Hex: String,
    public val signerFingerprint: String,
    public val yanked: Boolean = false,
    public val description: String = "",
    public val license: String = "Apache-2.0",
) {
    public fun coordinate(): String = "$name@$version"
}

public class RegistryIndex(
    public val packages: Map<String, List<RegistryPackageVersion>>,
) {
    public fun versionsOf(name: String): List<RegistryPackageVersion> = (packages[name] ?: emptyList()).sortedByDescending { it.version }

    public fun find(
        name: String,
        version: SemVer,
    ): RegistryPackageVersion? = packages[name]?.firstOrNull { it.version == version }

    public fun search(
        query: String,
        limit: Int = 20,
    ): List<RegistryPackageVersion> {
        val needle = query.lowercase()
        val scored = mutableListOf<Pair<Int, RegistryPackageVersion>>()
        for ((name, versions) in packages) {
            val latest = versions.filter { !it.yanked }.maxByOrNull { it.version } ?: continue
            val score =
                when {
                    name.lowercase() == needle -> 100
                    name.lowercase().startsWith(needle) -> 80
                    name.lowercase().contains(needle) -> 60
                    latest.description.lowercase().contains(needle) -> 30
                    else -> 0
                }
            if (score > 0) scored.add(score to latest)
        }
        return scored
            .sortedWith(compareByDescending<Pair<Int, RegistryPackageVersion>> { it.first }.thenBy { it.second.name })
            .take(limit)
            .map { it.second }
    }

    /**
     * Deterministic text index: one line per version, sorted. This is the
     * format a static registry (plain HTTPS files) serves; no server needed
     * for the open registry's first incarnation.
     */
    public fun toText(): String {
        val out = StringBuilder()
        out.append("ma3d-registry/1\n")
        val all = packages.values.flatten().sortedWith(compareBy({ it.name }, { it.version }))
        for (entry in all) {
            out
                .append(entry.name)
                .append(' ')
                .append(entry.version)
                .append(' ')
                .append(entry.checksumSha256Hex)
                .append(' ')
                .append(entry.signerFingerprint)
                .append(' ')
                .append(if (entry.yanked) "yanked" else "ok")
                .append(' ')
                .append(entry.license)
                .append(' ')
                .append(
                    entry.dependencies
                        .joinToString(";") { "${it.name}:${it.requirement.text.replace(' ', '_')}" }
                        .ifEmpty { "-" },
                ).append('\n')
        }
        return out.toString()
    }

    public companion object {
        public fun parseText(text: String): RegistryIndex {
            val lines = text.split('\n').filter { it.isNotBlank() }
            if (lines.isEmpty() || lines[0] != "ma3d-registry/1") {
                throw BinaryFormatException("not a ma3d registry index")
            }
            val packages = mutableMapOf<String, MutableList<RegistryPackageVersion>>()
            for (line in lines.drop(1)) {
                val parts = line.split(' ')
                if (parts.size != 7) throw BinaryFormatException("malformed registry line: $line")
                val dependencies =
                    if (parts[6] == "-") {
                        emptyList()
                    } else {
                        parts[6].split(';').map { entry ->
                            val separator = entry.indexOf(':')
                            if (separator <= 0) throw BinaryFormatException("malformed dependency: $entry")
                            PackageDependency(
                                entry.substring(0, separator),
                                VersionRequirement.parse(entry.substring(separator + 1).replace('_', ' ')),
                            )
                        }
                    }
                val version =
                    RegistryPackageVersion(
                        name = parts[0],
                        version = SemVer.parse(parts[1]),
                        dependencies = dependencies,
                        checksumSha256Hex = parts[2],
                        signerFingerprint = parts[3],
                        yanked = parts[4] == "yanked",
                        license = parts[5],
                    )
                packages.getOrPut(parts[0]) { mutableListOf() }.add(version)
            }
            return RegistryIndex(packages)
        }
    }
}

public sealed interface ResolutionResult {
    public class Resolved(
        public val selected: Map<String, RegistryPackageVersion>,
    ) : ResolutionResult {
        public fun lockfileText(): String {
            val out = StringBuilder()
            out.append("# ma3d.lock - generated, do not edit\n")
            out.append("lockfile-version = 1\n")
            for (entry in selected.values.sortedBy { it.name }) {
                out.append("\n[[package]]\n")
                out.append("name = \"").append(entry.name).append("\"\n")
                out.append("version = \"").append(entry.version).append("\"\n")
                out.append("checksum = \"sha256:").append(entry.checksumSha256Hex).append("\"\n")
                out.append("signer = \"").append(entry.signerFingerprint).append("\"\n")
                if (entry.dependencies.isNotEmpty()) {
                    out.append("dependencies = [")
                    out.append(entry.dependencies.joinToString(", ") { "\"${it.name}\"" })
                    out.append("]\n")
                }
            }
            return out.toString()
        }
    }

    public class Conflict(
        public val packageName: String,
        public val requirements: List<String>,
        public val availableVersions: List<SemVer>,
    ) : ResolutionResult {
        public fun describe(): String =
            buildString {
                append("cannot resolve '").append(packageName).append("':\n")
                for (requirement in requirements) {
                    append("  required ").append(requirement).append('\n')
                }
                append("  available: ")
                append(if (availableVersions.isEmpty()) "(none in registry)" else availableVersions.joinToString(", "))
            }
    }
}

/**
 * Backtracking resolver: prefers the newest satisfying version, backtracks
 * on transitive conflicts, and reports the tightest conflict it found.
 * Yanked versions are invisible unless already locked via [locked].
 */
public object DependencyResolver {
    public fun resolve(
        index: RegistryIndex,
        roots: List<PackageDependency>,
        locked: Map<String, SemVer> = emptyMap(),
    ): ResolutionResult {
        val requirements = LinkedHashMap<String, MutableList<Pair<String, VersionRequirement>>>()
        for (root in roots) {
            requirements.getOrPut(root.name) { mutableListOf() }.add("by project" to root.requirement)
        }
        var bestConflict: ResolutionResult.Conflict? = null
        var bestConflictDepth = -1

        fun search(selected: LinkedHashMap<String, RegistryPackageVersion>): Map<String, RegistryPackageVersion>? {
            val pending =
                requirements.keys.firstOrNull { name ->
                    val chosen = selected[name]
                    chosen == null || !requirements.getValue(name).all { it.second.satisfiedBy(chosen.version) }
                } ?: return selected
            val pendingRequirements = requirements.getValue(pending)
            val lockedVersion = locked[pending]
            val candidates =
                index.versionsOf(pending).filter { candidate ->
                    (!candidate.yanked || candidate.version == lockedVersion) &&
                        pendingRequirements.all { it.second.satisfiedBy(candidate.version) }
                }
            if (candidates.isEmpty()) {
                if (selected.size > bestConflictDepth) {
                    bestConflictDepth = selected.size
                    bestConflict =
                        ResolutionResult.Conflict(
                            packageName = pending,
                            requirements = pendingRequirements.map { "${it.second.text} (${it.first})" },
                            availableVersions = index.versionsOf(pending).filter { !it.yanked }.map { it.version },
                        )
                }
                return null
            }
            val ordered =
                if (lockedVersion != null) {
                    candidates.sortedByDescending { it.version == lockedVersion }
                } else {
                    candidates
                }
            for (candidate in ordered) {
                val nextSelected = LinkedHashMap(selected)
                nextSelected[pending] = candidate
                val addedRequirements = mutableListOf<String>()
                var consistent = true
                for (dependency in candidate.dependencies) {
                    val list = requirements.getOrPut(dependency.name) { mutableListOf() }
                    list.add("by ${candidate.coordinate()}" to dependency.requirement)
                    addedRequirements.add(dependency.name)
                    val alreadySelected = nextSelected[dependency.name]
                    if (alreadySelected != null && !dependency.requirement.satisfiedBy(alreadySelected.version)) {
                        consistent = false
                    }
                }
                if (consistent) {
                    val result = search(nextSelected)
                    if (result != null) return result
                } else if (nextSelected.size > bestConflictDepth) {
                    val conflicting =
                        candidate.dependencies.first { dependency ->
                            val alreadySelected = nextSelected[dependency.name]
                            alreadySelected != null && !dependency.requirement.satisfiedBy(alreadySelected.version)
                        }
                    bestConflictDepth = nextSelected.size
                    bestConflict =
                        ResolutionResult.Conflict(
                            packageName = conflicting.name,
                            requirements =
                                requirements
                                    .getValue(conflicting.name)
                                    .map { "${it.second.text} (${it.first})" },
                            availableVersions =
                                index.versionsOf(conflicting.name).filter { !it.yanked }.map { it.version },
                        )
                }
                for (name in addedRequirements.asReversed()) {
                    val list = requirements.getValue(name)
                    list.removeAt(list.size - 1)
                    if (list.isEmpty() && roots.none { it.name == name }) {
                        requirements.remove(name)
                    }
                }
            }
            return null
        }

        val resolved = search(LinkedHashMap())
        return if (resolved != null) {
            ResolutionResult.Resolved(resolved)
        } else {
            bestConflict ?: ResolutionResult.Conflict(
                packageName = roots.firstOrNull()?.name ?: "",
                requirements = roots.map { it.requirement.text },
                availableVersions = emptyList(),
            )
        }
    }

    /** Parses the lockfile format [ResolutionResult.Resolved.lockfileText] writes. */
    public fun parseLockfile(text: String): Map<String, SemVer> {
        val result = LinkedHashMap<String, SemVer>()
        var currentName: String? = null
        for (rawLine in text.split('\n')) {
            val line = rawLine.trim()
            when {
                line.startsWith("name = \"") -> currentName = line.removePrefix("name = \"").removeSuffix("\"")
                line.startsWith("version = \"") -> {
                    val name = currentName ?: continue
                    val versionText = line.removePrefix("version = \"").removeSuffix("\"")
                    result[name] = SemVer.parse(versionText)
                }
            }
        }
        return result
    }
}

/** Validates a package name for the open registry (DNS-label-ish, scoped). */
public object PackageNames {
    private val NAME_PATTERN: Regex = Regex("^[a-z][a-z0-9-]{0,63}$")

    public fun isValid(name: String): Boolean {
        val parts = name.split('/')
        return when (parts.size) {
            1 -> NAME_PATTERN.matches(parts[0])
            2 ->
                parts[0].startsWith("@") &&
                    NAME_PATTERN.matches(parts[0].substring(1)) &&
                    NAME_PATTERN.matches(parts[1])
            else -> false
        }
    }

    public fun validate(name: String) {
        if (!isValid(name)) {
            throw BinaryFormatException(
                "invalid package name '$name': use lowercase letters, digits and '-', optionally @scope/name",
            )
        }
    }
}
