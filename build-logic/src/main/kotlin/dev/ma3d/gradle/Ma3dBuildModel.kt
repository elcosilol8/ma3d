package dev.ma3d.gradle

import java.io.File
import java.security.MessageDigest

/**
 * Build model behind the `dev.ma3d` plugin: task-graph planning with
 * content fingerprints for up-to-date checks, DSL validation with
 * actionable diagnostics, a Gradle version-catalog reader (Emanuel's rule:
 * every library/tool the build uses is declared in the catalog), and the
 * `mise.toml` generator (prepared for the developer, never run by Muse).
 *
 * The model is pure Kotlin over plain data so it unit-tests without a
 * Gradle daemon; [Ma3dPlugin] wires it into real tasks.
 */
public data class Ma3dTaskNode(
    public val name: String,
    public val dependsOn: List<String> = emptyList(),
    public val inputs: List<String> = emptyList(),
    public val outputs: List<String> = emptyList(),
    public val cacheable: Boolean = true,
)

public class Ma3dTaskGraph(
    public val nodes: List<Ma3dTaskNode>,
) {
    private val byName: Map<String, Ma3dTaskNode> = nodes.associateBy { it.name }

    public fun node(name: String): Ma3dTaskNode = byName[name] ?: throw IllegalArgumentException("unknown Ma3d task '$name'")

    /** Topological order for [targets] and their transitive dependencies. */
    public fun executionOrder(targets: List<String>): List<Ma3dTaskNode> {
        val order = mutableListOf<Ma3dTaskNode>()
        val state = mutableMapOf<String, Int>() // 1 = visiting, 2 = done

        fun visit(
            name: String,
            path: List<String>,
        ) {
            when (state[name]) {
                2 -> return
                1 -> throw IllegalArgumentException(
                    "Ma3d task cycle: ${(path + name).joinToString(" -> ")}",
                )
            }
            val node = node(name)
            state[name] = 1
            for (dependency in node.dependsOn) {
                visit(dependency, path + name)
            }
            state[name] = 2
            order.add(node)
        }
        for (target in targets) visit(target, emptyList())
        return order
    }

    /** Tasks that must rerun when [changedInputs] change (transitively). */
    public fun affectedBy(changedInputs: Set<String>): List<Ma3dTaskNode> {
        val affected = mutableSetOf<String>()
        var grew = true
        while (grew) {
            grew = false
            for (node in nodes) {
                if (node.name in affected) continue
                val inputHit =
                    node.inputs.any { input ->
                        changedInputs.any { changed -> input == changed || changed.startsWith("$input/") }
                    }
                val dependencyHit = node.dependsOn.any { it in affected }
                if (inputHit || dependencyHit) {
                    affected.add(node.name)
                    grew = true
                }
            }
        }
        return executionOrder(affected.toList())
    }

    public companion object {
        /** The standard game build graph the plugin registers. */
        public fun standard(): Ma3dTaskGraph =
            Ma3dTaskGraph(
                listOf(
                    Ma3dTaskNode("ma3dCheck", inputs = listOf("scripts", "ma3d.rot")),
                    Ma3dTaskNode(
                        "ma3dCook",
                        dependsOn = listOf("ma3dCheck"),
                        inputs = listOf("assets", "ma3d.rot"),
                        outputs = listOf("cooked"),
                    ),
                    Ma3dTaskNode(
                        "ma3dBuild",
                        dependsOn = listOf("ma3dCook"),
                        inputs = listOf("scripts", "cooked", "ma3d.rot"),
                        outputs = listOf("build"),
                    ),
                    Ma3dTaskNode("ma3dTest", dependsOn = listOf("ma3dCheck"), inputs = listOf("scripts", "tests")),
                    Ma3dTaskNode("ma3dFmt", inputs = listOf("scripts")),
                    Ma3dTaskNode(
                        "ma3dExport",
                        dependsOn = listOf("ma3dBuild"),
                        inputs = listOf("build"),
                        outputs = listOf("build/export"),
                    ),
                    Ma3dTaskNode("ma3dRun", dependsOn = listOf("ma3dBuild"), cacheable = false),
                    Ma3dTaskNode("ma3dDoctor", cacheable = false),
                    Ma3dTaskNode("ma3dInfo", inputs = listOf("ma3d.rot")),
                    Ma3dTaskNode("ma3dLock", inputs = listOf("ma3d.rot"), outputs = listOf("ma3d.lock")),
                    Ma3dTaskNode("ma3dMigrate", inputs = listOf("ma3d.rot"), outputs = listOf("ma3d.rot")),
                    Ma3dTaskNode("ma3dClean", cacheable = false),
                ),
            )
    }
}

/** Content fingerprinting for up-to-date and build-cache decisions. */
public object Ma3dFingerprints {
    public fun sha256Hex(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    public fun fileFingerprint(file: File): String = if (file.isFile) sha256Hex(file.readBytes()) else "missing"

    /**
     * Fingerprint of a task's inputs: sorted relative paths plus content
     * hashes. Timestamps never participate, so a fresh checkout with the
     * same content is up-to-date.
     */
    public fun inputsFingerprint(
        projectDir: File,
        inputs: List<String>,
        extraProperties: Map<String, String> = emptyMap(),
    ): String {
        val lines = mutableListOf<String>()
        for ((key, value) in extraProperties.toSortedMap()) {
            lines.add("prop $key=$value")
        }
        for (input in inputs.sorted()) {
            val file = File(projectDir, input)
            when {
                file.isDirectory ->
                    file
                        .walkTopDown()
                        .filter { it.isFile }
                        .sortedBy { it.relativeTo(projectDir).path }
                        .forEach { child ->
                            lines.add("${child.relativeTo(projectDir).path} ${fileFingerprint(child)}")
                        }
                file.isFile -> lines.add("$input ${fileFingerprint(file)}")
                else -> lines.add("$input missing")
            }
        }
        return sha256Hex(lines.joinToString("\n").encodeToByteArray())
    }

    public data class UpToDateResult(
        public val upToDate: Boolean,
        public val reason: String,
    )

    public fun checkUpToDate(
        node: Ma3dTaskNode,
        projectDir: File,
        recordedFingerprint: String?,
        extraProperties: Map<String, String> = emptyMap(),
    ): UpToDateResult {
        if (!node.cacheable) return UpToDateResult(false, "task ${node.name} is not cacheable")
        if (recordedFingerprint == null) return UpToDateResult(false, "no recorded fingerprint for ${node.name}")
        for (output in node.outputs) {
            if (!File(projectDir, output).exists()) {
                return UpToDateResult(false, "output '$output' of ${node.name} is missing")
            }
        }
        val current = inputsFingerprint(projectDir, node.inputs, extraProperties)
        return if (current == recordedFingerprint) {
            UpToDateResult(true, "${node.name} inputs unchanged")
        } else {
            UpToDateResult(false, "${node.name} inputs changed")
        }
    }
}

public data class Ma3dDslProblem(
    public val severity: Severity,
    public val message: String,
    public val suggestion: String? = null,
) {
    public enum class Severity { ERROR, WARNING }
}

/** Validates `ma3d { ... }` extension values before tasks run. */
public object Ma3dDslValidation {
    public val EXPORT_TARGETS: Set<String> =
        setOf("host", "windows", "linux", "macos", "android", "windows-x64", "linux-x64", "macos-arm64", "android-arm64")
    public val EXPORT_PROFILES: Set<String> = setOf("debug", "release", "profile")

    public fun validate(
        projectName: String,
        entry: String,
        toolchainCommand: List<String>,
        exportTarget: String,
        exportProfile: String,
        projectDir: File? = null,
    ): List<Ma3dDslProblem> {
        val problems = mutableListOf<Ma3dDslProblem>()
        if (projectName.isBlank()) {
            problems.add(Ma3dDslProblem(Ma3dDslProblem.Severity.ERROR, "ma3d.projectName must not be blank"))
        }
        if (projectName.any { it.isWhitespace() }) {
            problems.add(
                Ma3dDslProblem(
                    Ma3dDslProblem.Severity.WARNING,
                    "project name '$projectName' contains whitespace",
                    "use kebab-case, e.g. '${projectName.trim().replace(Regex("\\s+"), "-").lowercase()}'",
                ),
            )
        }
        if (!entry.endsWith(".rot")) {
            problems.add(
                Ma3dDslProblem(
                    Ma3dDslProblem.Severity.ERROR,
                    "ma3d.entry '$entry' must be a Rotlang source (.rot)",
                    "game logic is written in Rotlang; point entry at scripts/main.rot",
                ),
            )
        }
        if (entry.startsWith("/") || entry.contains("..")) {
            problems.add(
                Ma3dDslProblem(
                    Ma3dDslProblem.Severity.ERROR,
                    "ma3d.entry '$entry' must stay inside the project directory",
                ),
            )
        }
        if (toolchainCommand.isEmpty() || toolchainCommand.first().isBlank()) {
            problems.add(
                Ma3dDslProblem(
                    Ma3dDslProblem.Severity.ERROR,
                    "ma3d.toolchainCommand must name the ma3d binary",
                    "leave unset for \$MA3D_TOOLCHAIN or `ma3d` on PATH",
                ),
            )
        }
        if (exportTarget !in EXPORT_TARGETS) {
            problems.add(
                Ma3dDslProblem(
                    Ma3dDslProblem.Severity.ERROR,
                    "ma3d.export.target '$exportTarget' is not supported",
                    "one of ${EXPORT_TARGETS.sorted().joinToString(", ")}",
                ),
            )
        }
        if (exportProfile !in EXPORT_PROFILES) {
            problems.add(
                Ma3dDslProblem(
                    Ma3dDslProblem.Severity.ERROR,
                    "ma3d.export.profile '$exportProfile' is not supported",
                    "one of ${EXPORT_PROFILES.sorted().joinToString(", ")}",
                ),
            )
        }
        if (projectDir != null) {
            if (!File(projectDir, entry).isFile) {
                problems.add(
                    Ma3dDslProblem(
                        Ma3dDslProblem.Severity.WARNING,
                        "entry script '$entry' does not exist yet",
                        "run `ma3d new` or create the file",
                    ),
                )
            }
            if (!File(projectDir, "ma3d.rot").isFile) {
                problems.add(
                    Ma3dDslProblem(
                        Ma3dDslProblem.Severity.WARNING,
                        "no ma3d.rot in the project directory",
                        "run `ma3d migrate` to generate one; defaults are in use",
                    ),
                )
            }
        }
        return problems
    }

    public fun validateExtension(
        extension: Ma3dExtension,
        projectDir: File? = null,
    ): List<Ma3dDslProblem> =
        validate(
            projectName = extension.projectName.orNull ?: "",
            entry = extension.entry.orNull ?: "",
            toolchainCommand = extension.toolchainCommand.orNull ?: emptyList(),
            exportTarget = extension.export.target.orNull ?: "host",
            exportProfile = extension.export.profile.orNull ?: "release",
            projectDir = projectDir,
        )
}

/** Reader for `gradle/libs.versions.toml` (versions/libraries/plugins). */
public class VersionCatalog(
    public val versions: Map<String, String>,
    public val libraries: Map<String, Library>,
    public val plugins: Map<String, Plugin>,
) {
    public data class Library(
        public val alias: String,
        public val group: String,
        public val name: String,
        public val versionRef: String?,
        public val version: String?,
    ) {
        public fun coordinate(catalog: VersionCatalog): String {
            val resolved = version ?: versionRef?.let { catalog.versions[it] } ?: "unspecified"
            return "$group:$name:$resolved"
        }
    }

    public data class Plugin(
        public val alias: String,
        public val id: String,
        public val versionRef: String?,
        public val version: String?,
    )

    /** Aliases referenced by version.ref that the catalog does not define. */
    public fun danglingVersionRefs(): List<String> {
        val dangling = mutableListOf<String>()
        for (library in libraries.values) {
            val ref = library.versionRef
            if (ref != null && ref !in versions) dangling.add("${library.alias} -> versions.$ref")
        }
        for (plugin in plugins.values) {
            val ref = plugin.versionRef
            if (ref != null && ref !in versions) dangling.add("${plugin.alias} -> versions.$ref")
        }
        return dangling
    }

    public companion object {
        public fun parse(text: String): VersionCatalog {
            val versions = LinkedHashMap<String, String>()
            val libraries = LinkedHashMap<String, Library>()
            val plugins = LinkedHashMap<String, Plugin>()
            var section = ""
            for (rawLine in text.split('\n')) {
                val line = rawLine.substringBefore('#').trim()
                if (line.isEmpty()) continue
                if (line.startsWith("[") && line.endsWith("]")) {
                    section = line.substring(1, line.length - 1).trim()
                    continue
                }
                val equals = line.indexOf('=')
                if (equals <= 0) continue
                val key = line.substring(0, equals).trim()
                val value = line.substring(equals + 1).trim()
                when (section) {
                    "versions" -> versions[key] = unquote(value)
                    "libraries" -> libraries[key] = parseLibrary(key, value)
                    "plugins" -> plugins[key] = parsePlugin(key, value)
                }
            }
            return VersionCatalog(versions, libraries, plugins)
        }

        private fun unquote(value: String): String = value.trim().removeSurrounding("\"").removeSurrounding("'")

        private fun fields(value: String): Map<String, String> {
            val inner = value.trim().removeSurrounding("{", "}")
            val result = LinkedHashMap<String, String>()
            // Split on commas that are not inside quotes.
            var current = StringBuilder()
            var inQuotes = false
            val parts = mutableListOf<String>()
            for (char in inner) {
                when {
                    char == '"' -> {
                        inQuotes = !inQuotes
                        current.append(char)
                    }
                    char == ',' && !inQuotes -> {
                        parts.add(current.toString())
                        current = StringBuilder()
                    }
                    else -> current.append(char)
                }
            }
            if (current.isNotBlank()) parts.add(current.toString())
            for (part in parts) {
                val equals = part.indexOf('=')
                if (equals <= 0) continue
                result[part.substring(0, equals).trim()] = unquote(part.substring(equals + 1))
            }
            return result
        }

        private fun parseLibrary(
            alias: String,
            value: String,
        ): Library {
            if (!value.startsWith("{")) {
                val coordinate = unquote(value).split(':')
                return Library(
                    alias = alias,
                    group = coordinate.getOrElse(0) { "" },
                    name = coordinate.getOrElse(1) { "" },
                    versionRef = null,
                    version = coordinate.getOrNull(2),
                )
            }
            val fields = fields(value)
            val module = fields["module"]?.split(':')
            return Library(
                alias = alias,
                group = fields["group"] ?: module?.getOrElse(0) { "" } ?: "",
                name = fields["name"] ?: module?.getOrElse(1) { "" } ?: "",
                versionRef = fields["version.ref"],
                version = fields["version"],
            )
        }

        private fun parsePlugin(
            alias: String,
            value: String,
        ): Plugin {
            if (!value.startsWith("{")) {
                return Plugin(alias, unquote(value), null, null)
            }
            val fields = fields(value)
            return Plugin(
                alias = alias,
                id = fields["id"] ?: "",
                versionRef = fields["version.ref"],
                version = fields["version"],
            )
        }
    }
}

/**
 * Generates `mise.toml` for developers who use mise. The file is prepared
 * by the build (Emanuel's instruction) and never executed by Muse.
 */
public object MiseToml {
    public fun generate(
        javaVersion: String = "21",
        kotlinVersion: String? = null,
        extraTools: Map<String, String> = emptyMap(),
    ): String {
        val out = StringBuilder()
        out.append("# Prepared by the Ma3d build for developers using mise.\n")
        out.append("# Muse does not run mise; this file only pins tool versions.\n")
        out.append("[tools]\n")
        out.append("java = \"temurin-").append(javaVersion).append("\"\n")
        if (kotlinVersion != null) {
            out.append("kotlin = \"").append(kotlinVersion).append("\"\n")
        }
        for ((tool, version) in extraTools.toSortedMap()) {
            out
                .append(tool)
                .append(" = \"")
                .append(version)
                .append("\"\n")
        }
        out.append("\n[env]\n")
        out.append("MA3D_TOOLCHAIN = \"ma3d\"\n")
        return out.toString()
    }

    /** True when an existing mise.toml already pins the same Java major. */
    public fun pinsJava(
        text: String,
        javaVersion: String,
    ): Boolean =
        text.lines().any { line ->
            val trimmed = line.trim()
            trimmed.startsWith("java") && trimmed.contains(javaVersion)
        }
}
