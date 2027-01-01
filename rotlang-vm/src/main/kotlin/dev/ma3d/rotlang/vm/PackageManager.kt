package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.SemVer
import dev.ma3d.rotlang.VersionRange
import java.security.MessageDigest

/**
 * Local package manager for Rotlang modules: manifest parsing (TOML-lite),
 * semver dependency resolution with backtracking and conflict explanations,
 * lockfiles, and install planning. The registry is an interface; the bundled
 * implementation is in-memory, and a file registry can sit behind the same
 * shape. Nothing here touches the network.
 *
 * Manifest format:
 * ```toml
 * name = "my-game"
 * version = "1.2.0"
 * description = "A game"
 *
 * [dependencies]
 * physics = "^2.0.0"
 * ai = "~1.4.0"
 * ```
 */
public data class PackageManifest(
    public val name: String,
    public val version: SemVer,
    public val description: String = "",
    public val dependencies: Map<String, VersionRange> = emptyMap(),
    public val entry: String = "main.rot",
) {
    public fun render(): String {
        val out = StringBuilder()
        out.append("name = \"").append(name).append("\"\n")
        out.append("version = \"").append(version).append("\"\n")
        if (description.isNotEmpty()) {
            out.append("description = \"").append(description.replace("\"", "\\\"")).append("\"\n")
        }
        out.append("entry = \"").append(entry).append("\"\n")
        if (dependencies.isNotEmpty()) {
            out.append("\n[dependencies]\n")
            for ((dependency, range) in dependencies.toSortedMap()) {
                out
                    .append(dependency)
                    .append(" = \"")
                    .append(range.source)
                    .append("\"\n")
            }
        }
        return out.toString()
    }

    public companion object {
        /** Parses a manifest; errors are returned as messages, never thrown. */
        public fun parse(text: String): Pair<PackageManifest?, List<String>> {
            val errors = mutableListOf<String>()
            var name: String? = null
            var version: SemVer? = null
            var description = ""
            var entry = "main.rot"
            val dependencies = LinkedHashMap<String, VersionRange>()
            var section = ""
            text.lines().forEachIndexed { index, rawLine ->
                val line = rawLine.substringBefore('#').trim()
                if (line.isEmpty()) return@forEachIndexed
                if (line.startsWith("[") && line.endsWith("]")) {
                    section = line.substring(1, line.length - 1).trim()
                    if (section != "dependencies" && section != "package") {
                        errors += "Line ${index + 1}: unknown section [$section]"
                    }
                    return@forEachIndexed
                }
                val equals = line.indexOf('=')
                if (equals < 0) {
                    errors += "Line ${index + 1}: expected key = \"value\""
                    return@forEachIndexed
                }
                val key = line.substring(0, equals).trim()
                var value = line.substring(equals + 1).trim()
                if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
                    value =
                        value
                            .substring(1, value.length - 1)
                            .replace("\\\"", "\"")
                            .replace("\\\\", "\\")
                }
                if (section == "dependencies") {
                    parseDependencyLine(key, value, index, dependencies, errors)
                } else {
                    when (key) {
                        "name" -> name = value
                        "version" -> {
                            version = SemVer.parse(value)
                            if (version == null) {
                                errors += "Line ${index + 1}: invalid version '$value'"
                            }
                        }
                        "description" -> description = value
                        "entry" -> entry = value
                        else -> errors += "Line ${index + 1}: unknown key '$key'"
                    }
                }
            }
            val manifest = buildManifest(name, version, description, dependencies, entry, errors)
            return manifest to errors
        }

        private fun parseDependencyLine(
            key: String,
            value: String,
            index: Int,
            dependencies: MutableMap<String, VersionRange>,
            errors: MutableList<String>,
        ) {
            val range = VersionRange.parse(value)
            if (range == null) {
                errors += "Line ${index + 1}: invalid version range '$value' for '$key'"
            } else if (key in dependencies) {
                errors += "Line ${index + 1}: duplicate dependency '$key'"
            } else {
                dependencies[key] = range
            }
        }

        private fun buildManifest(
            name: String?,
            version: SemVer?,
            description: String,
            dependencies: Map<String, VersionRange>,
            entry: String,
            errors: MutableList<String>,
        ): PackageManifest? {
            if (name.isNullOrBlank()) errors += "Manifest is missing a package name"
            if (version == null && errors.none { it.contains("version") }) {
                errors += "Manifest is missing a version"
            }
            if (name != null && !name.matches(Regex("[a-z0-9][a-z0-9_-]*"))) {
                errors += "Package name '$name' must be lowercase letters, digits, '-' or '_'"
            }
            val manifest =
                if (errors.isEmpty() && name != null && version != null) {
                    PackageManifest(name, version, description, dependencies, entry)
                } else {
                    null
                }
            return manifest
        }
    }
}

/** One published package version in a registry. */
public data class PackageRelease(
    public val manifest: PackageManifest,
    public val source: String,
) {
    public val name: String
        get() = manifest.name
    public val version: SemVer
        get() = manifest.version

    /** SHA-256 of the package source, recorded in lockfiles. */
    public val checksum: String
        get() =
            MessageDigest
                .getInstance("SHA-256")
                .digest(source.toByteArray(Charsets.UTF_8))
                .joinToString("") { byte -> "%02x".format(byte) }
}

/** Registry of available package releases. */
public interface PackageRegistry {
    public fun versions(name: String): List<SemVer>

    public fun release(
        name: String,
        version: SemVer,
    ): PackageRelease?

    public fun packageNames(): List<String>
}

/** In-memory registry for tests, embedded tooling and offline mirrors. */
public class InMemoryPackageRegistry : PackageRegistry {
    private val releases: MutableMap<String, MutableMap<SemVer, PackageRelease>> =
        mutableMapOf()

    public fun publish(release: PackageRelease): InMemoryPackageRegistry {
        releases.getOrPut(release.name) { mutableMapOf() }[release.version] = release
        return this
    }

    public fun publish(
        name: String,
        version: String,
        dependencies: Map<String, String> = emptyMap(),
        source: String = "",
    ): InMemoryPackageRegistry {
        val parsedVersion =
            SemVer.parse(version)
                ?: throw IllegalArgumentException("Invalid version '$version'")
        val parsedDependencies =
            dependencies.mapValues { (_, range) ->
                VersionRange.parse(range)
                    ?: throw IllegalArgumentException("Invalid range '$range'")
            }
        return publish(
            PackageRelease(
                PackageManifest(name, parsedVersion, dependencies = parsedDependencies),
                source,
            ),
        )
    }

    override fun versions(name: String): List<SemVer> = releases[name]?.keys?.sortedDescending() ?: emptyList()

    override fun release(
        name: String,
        version: SemVer,
    ): PackageRelease? = releases[name]?.get(version)

    override fun packageNames(): List<String> = releases.keys.sorted()
}

/** One resolved dependency in a lockfile / install plan. */
public data class LockedPackage(
    public val name: String,
    public val version: SemVer,
    public val checksum: String,
    public val dependencies: List<String> = emptyList(),
)

/** Resolution outcome: a full assignment, or a human-readable conflict. */
public sealed interface ResolveResult {
    public data class Ok(
        public val packages: List<LockedPackage>,
    ) : ResolveResult

    public data class Conflict(
        public val explanation: String,
    ) : ResolveResult
}

/**
 * Backtracking dependency resolver: picks the highest version satisfying all
 * constraints, backtracks on conflicts, and explains unsatisfiable graphs
 * with the constraint chain that failed.
 */
public class PackageResolver(
    private val registry: PackageRegistry,
) {
    private data class Constraint(
        val range: VersionRange,
        val requiredBy: String,
    )

    public fun resolve(root: PackageManifest): ResolveResult {
        val constraints = mutableMapOf<String, MutableList<Constraint>>()
        for ((name, range) in root.dependencies) {
            constraints.getOrPut(name) { mutableListOf() } +=
                Constraint(range, "${root.name}@${root.version}")
        }
        val assignment = mutableMapOf<String, SemVer>()
        var lastConflict = "No solution found"
        var steps = 0

        fun search(): Boolean {
            if (++steps > MAX_STEPS) {
                lastConflict = "Resolution exceeded $MAX_STEPS steps (graph too complex)"
                return false
            }
            val unresolved =
                constraints.keys.firstOrNull { it !in assignment }
                    ?: return true
            val required = constraints.getValue(unresolved)
            val candidates =
                registry
                    .versions(unresolved)
                    .filter { version -> required.all { it.range.matches(version) } }
            if (candidates.isEmpty()) {
                lastConflict =
                    buildString {
                        append("No version of '").append(unresolved).append("' satisfies:\n")
                        for (constraint in required) {
                            append("  ")
                                .append(constraint.range.source)
                                .append(" (required by ")
                                .append(constraint.requiredBy)
                                .append(")\n")
                        }
                        val available = registry.versions(unresolved)
                        append(
                            if (available.isEmpty()) {
                                "  (package not found in registry)"
                            } else {
                                "  available: ${available.joinToString(", ")}"
                            },
                        )
                    }
                return false
            }
            for (candidate in candidates) {
                val release = registry.release(unresolved, candidate) ?: continue
                assignment[unresolved] = candidate
                val added = mutableListOf<String>()
                var consistent = true
                for ((dependency, range) in release.manifest.dependencies) {
                    constraints.getOrPut(dependency) { mutableListOf() } +=
                        Constraint(range, "$unresolved@$candidate")
                    added += dependency
                    val assigned = assignment[dependency]
                    if (assigned != null && !range.matches(assigned)) {
                        lastConflict = "'$dependency@$assigned' does not satisfy " +
                            "'${range.source}' required by $unresolved@$candidate"
                        consistent = false
                    }
                }
                if (consistent && search()) return true
                for (dependency in added) {
                    val list = constraints.getValue(dependency)
                    list.removeAt(list.size - 1)
                    if (list.isEmpty()) constraints.remove(dependency)
                }
                assignment.remove(unresolved)
            }
            return false
        }

        if (!search()) return ResolveResult.Conflict(lastConflict)
        val packages =
            assignment.entries.map { (name, version) ->
                val release = registry.release(name, version)!!
                LockedPackage(
                    name = name,
                    version = version,
                    checksum = release.checksum,
                    dependencies =
                        release.manifest.dependencies.keys
                            .sorted(),
                )
            }
        return ResolveResult.Ok(topologicalOrder(packages))
    }

    /** Dependencies before dependents; alphabetical tie-break for determinism. */
    private fun topologicalOrder(packages: List<LockedPackage>): List<LockedPackage> {
        val byName = packages.associateBy { it.name }
        val visited = mutableSetOf<String>()
        val result = mutableListOf<LockedPackage>()

        fun visit(
            name: String,
            stack: Set<String>,
        ) {
            if (name in visited || name in stack) return
            val locked = byName[name] ?: return
            for (dependency in locked.dependencies.sorted()) {
                visit(dependency, stack + name)
            }
            visited += name
            result += locked
        }
        for (name in byName.keys.sorted()) visit(name, emptySet())
        return result
    }

    private companion object {
        const val MAX_STEPS: Int = 100_000
    }
}

/** Lockfile rendering/parsing: one `name version checksum deps...` per line. */
public object Lockfile {
    public const val HEADER: String = "# rotlang lockfile v1"

    public fun render(
        root: PackageManifest,
        packages: List<LockedPackage>,
    ): String {
        val out = StringBuilder()
        out.append(HEADER).append("\n")
        out
            .append("# root: ")
            .append(root.name)
            .append("@")
            .append(root.version)
            .append("\n")
        for (locked in packages.sortedBy { it.name }) {
            out
                .append(locked.name)
                .append(" ")
                .append(locked.version)
                .append(" ")
                .append(locked.checksum)
            if (locked.dependencies.isNotEmpty()) {
                out.append(" ").append(locked.dependencies.joinToString(","))
            }
            out.append("\n")
        }
        return out.toString()
    }

    public fun parse(text: String): Pair<List<LockedPackage>?, List<String>> {
        val errors = mutableListOf<String>()
        val packages = mutableListOf<LockedPackage>()
        text.lines().forEachIndexed { index, rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val parts = line.split(Regex("\\s+"))
            if (parts.size < 3) {
                errors += "Line ${index + 1}: expected 'name version checksum [deps]'"
                return@forEachIndexed
            }
            val version = SemVer.parse(parts[1])
            if (version == null) {
                errors += "Line ${index + 1}: invalid version '${parts[1]}'"
                return@forEachIndexed
            }
            if (!parts[2].matches(Regex("[0-9a-f]{64}"))) {
                errors += "Line ${index + 1}: invalid checksum '${parts[2]}'"
                return@forEachIndexed
            }
            packages +=
                LockedPackage(
                    name = parts[0],
                    version = version,
                    checksum = parts[2],
                    dependencies =
                        parts
                            .getOrNull(3)
                            ?.split(",")
                            ?.filter { it.isNotEmpty() }
                            ?: emptyList(),
                )
        }
        return (if (errors.isEmpty()) packages else null) to errors
    }

    /** Verifies lockfile checksums against a registry; returns mismatches. */
    public fun verify(
        packages: List<LockedPackage>,
        registry: PackageRegistry,
    ): List<String> {
        val problems = mutableListOf<String>()
        for (locked in packages) {
            val release = registry.release(locked.name, locked.version)
            when {
                release == null ->
                    problems += "${locked.name}@${locked.version} not found in registry"
                release.checksum != locked.checksum ->
                    problems += "${locked.name}@${locked.version} checksum mismatch " +
                        "(lockfile ${locked.checksum.take(12)}…, registry ${release.checksum.take(12)}…)"
            }
        }
        return problems
    }
}

/** Install plan: packages in install order with their module sources. */
public data class InstallPlan(
    public val packages: List<LockedPackage>,
    public val moduleSource: InMemoryModuleSource,
)

/** Builds an install plan whose module source serves each package by name. */
public fun installPlan(
    packages: List<LockedPackage>,
    registry: PackageRegistry,
): InstallPlan {
    val sources = LinkedHashMap<String, String>()
    for (locked in packages) {
        val release = registry.release(locked.name, locked.version)
        if (release != null) {
            sources[locked.name] = release.source
        }
    }
    return InstallPlan(packages, InMemoryModuleSource(sources))
}
