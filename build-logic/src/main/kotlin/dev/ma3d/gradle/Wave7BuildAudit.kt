package dev.ma3d.gradle

import java.io.File

// Wave-7 build-logic model: catalog/lock auditing, the CI matrix as
// data, and the release gate. Pure Kotlin over plain data (like
// [Ma3dBuildModel]) so it unit-tests without a Gradle daemon; the
// plugin and CI wiring consume it.
//
// Emanuel's rules encoded here:
// - every library/tool version lives in the Gradle version catalog,
//   pinned exactly (no dynamic versions, no SNAPSHOTs in a release);
// - `ma3d.rot` declares dependencies, `ma3d.lock` is generated and
//   must pin exactly those, fresh against the project file hash;
// - nothing publishes to Maven until the domain exists — the release
//   gate fails closed on any publish request before that;
// - `mise.toml` is prepared for the developer, never run by Muse
//   (generation stays in [MiseToml]).

/** One audit finding; [severity] ERROR fails the gate, WARNING reports. */
public data class AuditFinding(
    public val severity: Severity,
    public val area: String,
    public val message: String,
) {
    public enum class Severity { ERROR, WARNING }

    public fun render(): String = "${severity.name.lowercase()} [$area] $message"
}

/** Result of an audit pass: findings plus convenience verdicts. */
public class AuditReport(
    public val findings: List<AuditFinding>,
) {
    public val errors: List<AuditFinding> get() = findings.filter { it.severity == AuditFinding.Severity.ERROR }
    public val warnings: List<AuditFinding> get() = findings.filter { it.severity == AuditFinding.Severity.WARNING }
    public val clean: Boolean get() = errors.isEmpty()

    public fun summary(): String =
        if (findings.isEmpty()) {
            "audit clean"
        } else {
            "audit: ${errors.size} errors, ${warnings.size} warnings"
        }

    public fun render(): List<String> = findings.map { it.render() } + summary()
}

/**
 * Audits a parsed [VersionCatalog]: dangling refs, unused version
 * entries, duplicate coordinates under different aliases, version skew
 * inside one group, dynamic/SNAPSHOT versions and missing versions.
 */
public object CatalogAudit {
    public fun audit(catalog: VersionCatalog): AuditReport {
        val findings = mutableListOf<AuditFinding>()
        for (dangling in catalog.danglingVersionRefs()) {
            findings += error("catalog", "dangling version ref: $dangling")
        }
        val usedRefs = mutableSetOf<String>()
        for (library in catalog.libraries.values) library.versionRef?.let { usedRefs += it }
        for (plugin in catalog.plugins.values) plugin.versionRef?.let { usedRefs += it }
        for ((alias, version) in catalog.versions) {
            if (alias !in usedRefs) {
                findings += warning("catalog", "versions.$alias = \"$version\" is not referenced by any library or plugin")
            }
            auditVersionText("versions.$alias", version, findings)
        }
        val byCoordinate = LinkedHashMap<String, MutableList<String>>()
        val groupVersions = LinkedHashMap<String, MutableMap<String, MutableList<String>>>()
        for (library in catalog.libraries.values) {
            val resolved = library.version ?: library.versionRef?.let { catalog.versions[it] }
            if (resolved == null) {
                if (library.versionRef == null) {
                    findings += error("catalog", "library '${library.alias}' (${library.group}:${library.name}) has no version")
                }
                continue
            }
            auditVersionText("library '${library.alias}'", resolved, findings)
            byCoordinate.getOrPut("${library.group}:${library.name}") { mutableListOf() } += library.alias
            groupVersions
                .getOrPut(library.group) { LinkedHashMap() }
                .getOrPut(resolved) { mutableListOf() } += library.alias
            if (library.group.isBlank() || library.name.isBlank()) {
                findings += error("catalog", "library '${library.alias}' has blank group or name")
            }
        }
        reportCoordinateDuplicates(byCoordinate, findings)
        reportGroupVersionSkew(groupVersions, findings)
        auditPlugins(catalog, findings)
        val aliasCollisions = catalog.libraries.keys intersect catalog.plugins.keys
        for (alias in aliasCollisions.sorted()) {
            findings += warning("catalog", "alias '$alias' is both a library and a plugin; Gradle accessors will collide")
        }
        return AuditReport(findings)
    }

    private fun reportCoordinateDuplicates(
        byCoordinate: Map<String, List<String>>,
        findings: MutableList<AuditFinding>,
    ) {
        for ((coordinate, aliases) in byCoordinate) {
            if (aliases.size > 1) {
                findings +=
                    warning(
                        "catalog",
                        "coordinate $coordinate declared ${aliases.size} times (${aliases.joinToString(", ")}); keep one alias",
                    )
            }
        }
    }

    private fun reportGroupVersionSkew(
        groupVersions: Map<String, Map<String, List<String>>>,
        findings: MutableList<AuditFinding>,
    ) {
        for ((group, versions) in groupVersions) {
            if (versions.size > 1) {
                val detail = versions.entries.joinToString(", ") { (version, aliases) -> "$version (${aliases.joinToString("/")})" }
                findings += warning("catalog", "group $group mixes versions: $detail")
            }
        }
    }

    private fun auditPlugins(
        catalog: VersionCatalog,
        findings: MutableList<AuditFinding>,
    ) {
        for (plugin in catalog.plugins.values) {
            val resolved = plugin.version ?: plugin.versionRef?.let { catalog.versions[it] }
            if (resolved == null && plugin.versionRef == null) {
                findings += error("catalog", "plugin '${plugin.alias}' (${plugin.id}) has no version")
            } else if (resolved != null) {
                auditVersionText("plugin '${plugin.alias}'", resolved, findings)
            }
            if (plugin.id.isBlank()) {
                findings += error("catalog", "plugin '${plugin.alias}' has blank id")
            }
        }
    }

    private fun auditVersionText(
        what: String,
        version: String,
        findings: MutableList<AuditFinding>,
    ) {
        when {
            version.isBlank() -> findings += error("catalog", "$what has a blank version")
            version.endsWith("-SNAPSHOT") ->
                findings += warning("catalog", "$what uses SNAPSHOT version $version (not reproducible)")
            version.contains('+') || version == "latest.release" || version == "latest.integration" ->
                findings += error("catalog", "$what uses dynamic version '$version'; pin an exact version in the catalog")
            version.contains('[') || version.contains('(') ->
                findings += error("catalog", "$what uses version range '$version'; pin an exact version in the catalog")
        }
    }

    private fun error(
        area: String,
        message: String,
    ): AuditFinding = AuditFinding(AuditFinding.Severity.ERROR, area, message)

    private fun warning(
        area: String,
        message: String,
    ): AuditFinding = AuditFinding(AuditFinding.Severity.WARNING, area, message)
}

/** One `[[dependency]]` pin parsed out of a ma3d.lock text. */
public data class LockPin(
    public val name: String,
    public val version: String,
    public val source: String?,
)

/**
 * ma3d.rot <-> ma3d.lock consistency: the lock is generated, pins
 * exactly the declared Rotlang dependencies, and records the hash of
 * the project file it was generated from.
 */
public object LockConsistency {
    public fun parsePins(lockText: String): List<LockPin> {
        val pins = mutableListOf<LockPin>()
        var name: String? = null
        var version: String? = null
        var source: String? = null

        fun flush() {
            val pinName = name
            val pinVersion = version
            if (pinName != null && pinVersion != null) {
                pins += LockPin(pinName, pinVersion, source)
            }
            name = null
            version = null
            source = null
        }
        for (rawLine in lockText.lines()) {
            val line = rawLine.trim()
            when {
                line == "[[dependency]]" -> flush()
                line.startsWith("name =") -> name = unquote(line.substringAfter('='))
                line.startsWith("version =") -> version = unquote(line.substringAfter('='))
                line.startsWith("source =") -> source = unquote(line.substringAfter('='))
            }
        }
        flush()
        return pins
    }

    public fun recordedHash(lockText: String): String? =
        lockText
            .lines()
            .firstOrNull { it.trim().startsWith("ma3dRotHash") }
            ?.substringAfter('=')
            ?.let { unquote(it) }

    /**
     * Audits [lockText] against the parsed [rotFile] and the SHA-256 of
     * the ma3d.rot bytes it should have been generated from.
     */
    public fun audit(
        rotFile: Ma3dRotFile,
        lockText: String?,
        rotFileSha256Hex: String,
    ): AuditReport {
        val findings = mutableListOf<AuditFinding>()
        if (lockText == null) {
            if (rotFile.dependencies.isNotEmpty()) {
                findings +=
                    AuditFinding(
                        AuditFinding.Severity.ERROR,
                        "lock",
                        "ma3d.lock missing but ma3d.rot declares ${rotFile.dependencies.size} dependencies; run `ma3d lock`",
                    )
            } else {
                findings +=
                    AuditFinding(
                        AuditFinding.Severity.WARNING,
                        "lock",
                        "ma3d.lock missing; run `ma3d lock` so the pin file exists before dependencies arrive",
                    )
            }
            return AuditReport(findings)
        }
        val recorded = recordedHash(lockText)
        when {
            recorded == null ->
                findings +=
                    AuditFinding(
                        AuditFinding.Severity.ERROR,
                        "lock",
                        "ma3d.lock has no ma3dRotHash; it was not generated by the toolchain — regenerate with `ma3d lock`",
                    )
            recorded != rotFileSha256Hex ->
                findings +=
                    AuditFinding(
                        AuditFinding.Severity.ERROR,
                        "lock",
                        "ma3d.lock is stale (ma3d.rot changed since generation); run `ma3d lock`",
                    )
        }
        val pins = parsePins(lockText)
        val pinByName = pins.associateBy { it.name }
        if (pins.size != pinByName.size) {
            findings += AuditFinding(AuditFinding.Severity.ERROR, "lock", "ma3d.lock pins the same dependency more than once")
        }
        val declared = rotFile.dependencies.toMap()
        for ((name, requirement) in declared) {
            val pin = pinByName[name]
            if (pin == null) {
                findings +=
                    AuditFinding(
                        AuditFinding.Severity.ERROR,
                        "lock",
                        "dependency '$name' ($requirement) is declared in ma3d.rot but not pinned in ma3d.lock",
                    )
            } else if (pin.source != null && pin.source != "rotlang-registry") {
                findings +=
                    AuditFinding(
                        AuditFinding.Severity.WARNING,
                        "lock",
                        "dependency '$name' pinned from source '${pin.source}', expected the open rotlang-registry",
                    )
            }
        }
        for (pin in pins) {
            if (pin.name !in declared) {
                findings +=
                    AuditFinding(
                        AuditFinding.Severity.ERROR,
                        "lock",
                        "ma3d.lock pins '${pin.name}@${pin.version}' which ma3d.rot does not declare; regenerate with `ma3d lock`",
                    )
            }
            if (pin.version.endsWith("-SNAPSHOT")) {
                findings +=
                    AuditFinding(
                        AuditFinding.Severity.WARNING,
                        "lock",
                        "dependency '${pin.name}' pinned to SNAPSHOT ${pin.version} (not reproducible)",
                    )
            }
        }
        return AuditReport(findings)
    }

    /** File-based convenience: reads ma3d.rot/ma3d.lock under [dir]. */
    public fun auditDirectory(dir: File): AuditReport {
        val rot = File(dir, "ma3d.rot")
        if (!rot.isFile) {
            return AuditReport(
                listOf(AuditFinding(AuditFinding.Severity.ERROR, "lock", "no ma3d.rot in ${dir.path}")),
            )
        }
        val rotBytes = rot.readBytes()
        val rotFile = Ma3dRotFile.parse(rotBytes.decodeToString())
        val lock = File(dir, "ma3d.lock")
        return audit(rotFile, if (lock.isFile) lock.readText() else null, Ma3dFingerprints.sha256Hex(rotBytes))
    }

    private fun unquote(value: String): String = value.trim().trim('"')
}

/** One CI job: a runner image plus the Gradle tasks it executes. */
public data class CiJob(
    public val name: String,
    public val runner: String,
    public val tasks: List<String>,
    public val needs: List<String> = emptyList(),
    public val timeoutMinutes: Int = 60,
)

/**
 * The Ma3d CI matrix as data: desktop OSes, Android GameActivity, GPU
 * (lavapipe), editor and KMP targets — the same 11-job shape the real
 * GitHub Actions runs use — rendered to deterministic workflow YAML.
 */
public object CiMatrix {
    public val KNOWN_RUNNERS: Set<String> =
        setOf("ubuntu-latest", "windows-latest", "macos-latest", "ubuntu-24.04", "windows-2022", "macos-14")

    public fun standard(): List<CiJob> =
        listOf(
            CiJob("linux", "ubuntu-latest", listOf("check")),
            CiJob("windows", "windows-latest", listOf("check")),
            CiJob("macos", "macos-latest", listOf("check")),
            CiJob("android-gameactivity", "ubuntu-latest", listOf(":android:assembleDebug")),
            CiJob("gpu-lavapipe", "ubuntu-latest", listOf(":engine:test", "-Dma3d.gpu=lavapipe")),
            CiJob("editor", "ubuntu-latest", listOf(":editor:check")),
            CiJob("kmp-js", "ubuntu-latest", listOf(":rotlang:jsTest")),
            CiJob("kmp-wasm", "ubuntu-latest", listOf(":rotlang:wasmJsTest")),
            CiJob("kmp-linux", "ubuntu-latest", listOf(":rotlang:linuxX64Test")),
            CiJob("kmp-android", "ubuntu-latest", listOf(":rotlang:testDebugUnitTest")),
            CiJob("quality", "ubuntu-latest", listOf("ktlintCheck", "detekt")),
        )

    public fun validate(jobs: List<CiJob>): AuditReport {
        val findings = mutableListOf<AuditFinding>()
        val names = jobs.map { it.name }
        if (names.size != names.toSet().size) {
            findings += AuditFinding(AuditFinding.Severity.ERROR, "ci", "duplicate CI job names")
        }
        val known = names.toSet()
        for (job in jobs) {
            if (job.runner !in KNOWN_RUNNERS) {
                findings += AuditFinding(AuditFinding.Severity.ERROR, "ci", "job '${job.name}' uses unknown runner '${job.runner}'")
            }
            if (job.tasks.isEmpty()) {
                findings += AuditFinding(AuditFinding.Severity.ERROR, "ci", "job '${job.name}' runs no tasks")
            }
            if (job.timeoutMinutes <= 0) {
                findings += AuditFinding(AuditFinding.Severity.ERROR, "ci", "job '${job.name}' has non-positive timeout")
            }
            for (need in job.needs) {
                if (need !in known) {
                    findings += AuditFinding(AuditFinding.Severity.ERROR, "ci", "job '${job.name}' needs unknown job '$need'")
                }
                if (need == job.name) {
                    findings += AuditFinding(AuditFinding.Severity.ERROR, "ci", "job '${job.name}' needs itself")
                }
            }
        }
        // Cycle check over needs edges (iterative DFS).
        val byName = jobs.associateBy { it.name }
        val state = HashMap<String, Int>() // 1 = in stack, 2 = done

        fun visit(name: String): Boolean {
            when (state[name]) {
                1 -> return true
                2 -> return false
            }
            state[name] = 1
            for (need in byName[name]?.needs ?: emptyList()) {
                if (need in byName && visit(need)) return true
            }
            state[name] = 2
            return false
        }
        if (jobs.any { visit(it.name) }) {
            findings += AuditFinding(AuditFinding.Severity.ERROR, "ci", "CI job needs graph has a cycle")
        }
        return AuditReport(findings)
    }

    /** Deterministic GitHub Actions workflow YAML for [jobs]. */
    public fun renderWorkflow(
        workflowName: String,
        jobs: List<CiJob>,
        javaVersion: String = "21",
    ): String {
        val out = StringBuilder()
        out.appendLine("name: $workflowName")
        out.appendLine("on: [push, pull_request]")
        out.appendLine("jobs:")
        for (job in jobs) {
            out.appendLine("  ${job.name}:")
            out.appendLine("    runs-on: ${job.runner}")
            out.appendLine("    timeout-minutes: ${job.timeoutMinutes}")
            if (job.needs.isNotEmpty()) {
                out.appendLine("    needs: [${job.needs.joinToString(", ")}]")
            }
            out.appendLine("    steps:")
            out.appendLine("      - uses: actions/checkout@v4")
            out.appendLine("      - uses: actions/setup-java@v4")
            out.appendLine("        with:")
            out.appendLine("          distribution: temurin")
            out.appendLine("          java-version: '$javaVersion'")
            out.appendLine("      - uses: gradle/actions/setup-gradle@v4")
            val gradle = if (job.runner.startsWith("windows")) ".\\gradlew.bat" else "./gradlew"
            out.appendLine("      - run: $gradle ${job.tasks.joinToString(" ")}")
        }
        return out.toString()
    }
}

/** Inputs the release gate judges; all plain data for testability. */
public data class ReleaseGateInput(
    public val catalog: VersionCatalog,
    public val rotFile: Ma3dRotFile,
    public val lockText: String?,
    public val rotFileSha256Hex: String,
    public val ciJobs: List<CiJob> = CiMatrix.standard(),
    public val publishToMaven: Boolean = false,
    public val domainOwned: Boolean = false,
    public val version: String,
)

/**
 * Fails closed before an export/release: catalog must audit clean,
 * the lock must be fresh, CI must be well-formed, the version must be
 * a real semver, and Maven publishing stays off until Emanuel owns
 * the domain (coordinates `dev.ma3d:*` come after that, not before).
 */
public object ReleaseGate {
    private val SEMVER: Regex = Regex("""\d+\.\d+\.\d+(-[0-9A-Za-z.-]+)?""")

    public fun evaluate(input: ReleaseGateInput): AuditReport {
        val findings = mutableListOf<AuditFinding>()
        findings += CatalogAudit.audit(input.catalog).findings
        findings += LockConsistency.audit(input.rotFile, input.lockText, input.rotFileSha256Hex).findings
        findings += CiMatrix.validate(input.ciJobs).findings
        if (!SEMVER.matches(input.version)) {
            findings +=
                AuditFinding(
                    AuditFinding.Severity.ERROR,
                    "release",
                    "version '${input.version}' is not semver (MAJOR.MINOR.PATCH[-prerelease])",
                )
        }
        if (input.version.endsWith("-SNAPSHOT")) {
            findings +=
                AuditFinding(
                    AuditFinding.Severity.ERROR,
                    "release",
                    "version '${input.version}' is a SNAPSHOT; releases pin exact versions",
                )
        }
        if (input.publishToMaven && !input.domainOwned) {
            findings +=
                AuditFinding(
                    AuditFinding.Severity.ERROR,
                    "release",
                    "Maven publishing is disabled until the dev.ma3d domain is owned; " +
                        "dependencies stay manual/local until then",
                )
        }
        if (input.rotFile.dependencies.isEmpty()) {
            findings +=
                AuditFinding(
                    AuditFinding.Severity.WARNING,
                    "release",
                    "ma3d.rot declares no Rotlang dependencies; the open registry is unused",
                )
        }
        return AuditReport(findings)
    }
}
