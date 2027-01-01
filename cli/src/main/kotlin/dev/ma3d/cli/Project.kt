package dev.ma3d.cli

import java.io.File

/**
 * Parsed `ma3d.project` descriptor: `key=value` lines, `#` comments.
 * Recognized keys: `name` (required), `version` (required, format
 * version), `entry` (entry script, default `scripts/main.rot`),
 * `template` (template the project was created from) and `studio`
 * (Ma3d Studio version that last saved the project, informational).
 * Unknown keys are preserved in [raw] and reported as warnings by
 * validation, never silently dropped.
 */
public data class ProjectDescriptor(
    public val name: String?,
    public val version: Int?,
    public val entry: String,
    public val template: String?,
    public val raw: Map<String, String>,
) {
    public fun toJson(): JsonValue =
        jsonObj(
            "name" to (name?.let { JsonValue.Str(it) } ?: JsonValue.Null),
            "version" to (version?.let { JsonValue.Num(it.toLong()) } ?: JsonValue.Null),
            "entry" to JsonValue.Str(entry),
            "template" to (template?.let { JsonValue.Str(it) } ?: JsonValue.Null),
        )

    public companion object {
        public const val DEFAULT_ENTRY: String = "scripts/main.rot"
        public val KNOWN_KEYS: Set<String> = setOf("name", "version", "entry", "template", "studio")

        /** Parses descriptor text; malformed lines become diagnostics. */
        public fun parse(
            text: String,
            sink: DiagnosticSink,
        ): ProjectDescriptor {
            val raw = LinkedHashMap<String, String>()
            text.lines().forEachIndexed { index, rawLine ->
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
                val separator = line.indexOf('=')
                if (separator <= 0) {
                    sink.error(
                        "E201",
                        "malformed descriptor line (expected key=value): $line",
                        ProjectLayout.DESCRIPTOR_FILE,
                        index + 1,
                    )
                    return@forEachIndexed
                }
                val key = line.substring(0, separator).trim()
                val value = line.substring(separator + 1).trim()
                if (key in raw) {
                    sink.warning(
                        "W201",
                        "duplicate descriptor key '$key', last value wins",
                        ProjectLayout.DESCRIPTOR_FILE,
                    )
                }
                raw[key] = value
            }
            for (key in raw.keys) {
                if (key !in KNOWN_KEYS) {
                    sink.warning("W202", "unknown descriptor key '$key'", ProjectLayout.DESCRIPTOR_FILE)
                }
            }
            val versionText = raw["version"]
            val version = versionText?.toIntOrNull()
            if (versionText != null && version == null) {
                sink.error(
                    "E202",
                    "descriptor version is not an integer: $versionText",
                    ProjectLayout.DESCRIPTOR_FILE,
                )
            }
            return ProjectDescriptor(
                name = raw["name"]?.takeIf { it.isNotEmpty() },
                version = version,
                entry = raw["entry"]?.takeIf { it.isNotEmpty() } ?: DEFAULT_ENTRY,
                template = raw["template"]?.takeIf { it.isNotEmpty() },
                raw = raw,
            )
        }
    }
}

/** Conventional project layout shared by Studio and the toolchain. */
public object ProjectLayout {
    public const val DESCRIPTOR_FILE: String = "ma3d.project"

    /** Declarative Rotlang project file (ADR-0011). */
    public const val PROJECT_FILE: String = "ma3d.rot"

    /** Generated dependency lockfile; never hand-edited. */
    public const val LOCK_FILE: String = "ma3d.lock"
    public const val PACKAGE_FILE: String = "rot.toml"
    public const val SCRIPTS_DIR: String = "scripts"
    public const val ASSETS_DIR: String = "assets"
    public const val TESTS_DIR: String = "tests"
    public const val COOKED_DIR: String = "cooked"
    public const val BUILD_DIR: String = "build"
    public const val MANIFEST_FILE: String = "manifest.txt"
    public const val PACKAGE_ARTIFACT: String = "package.ma3dpak"
    public const val BUILD_REPORT_FILE: String = "build-report.json"

    public val PROJECT_NAME_PATTERN: Regex = Regex("[A-Za-z0-9][A-Za-z0-9_-]*")

    public fun isProjectDir(dir: File): Boolean = File(dir, DESCRIPTOR_FILE).isFile || File(dir, PROJECT_FILE).isFile

    /**
     * Finds the project containing [start] by walking up parent
     * directories, like `git` discovers `.git`. Returns null when no
     * ancestor holds a descriptor.
     */
    public fun discover(start: File): File? {
        var current: File? = start.absoluteFile
        while (current != null) {
            if (isProjectDir(current)) return current
            current = current.parentFile
        }
        return null
    }

    /** Resolves a possibly-relative, possibly-absolute path argument. */
    public fun resolve(
        workingDir: File,
        argument: String?,
    ): File =
        when {
            argument == null -> workingDir
            File(argument).isAbsolute -> File(argument)
            else -> File(workingDir, argument)
        }
}

/**
 * A Ma3d project on disk: descriptor plus deterministic inventories.
 * Script and asset lists are always sorted by project-relative path
 * with `/` separators, so cooks and builds are byte-identical across
 * machines and operating systems.
 */
public class Ma3dProject(
    public val dir: File,
    public val descriptor: ProjectDescriptor,
    /** Parsed ma3d.rot (ADR-0011) when present and valid. */
    public val projectFile: Ma3dProjectFile? = null,
) {
    public val name: String get() = descriptor.name ?: dir.name

    public fun entryFile(): File = File(dir, descriptor.entry)

    public fun scripts(): List<File> = inventory(ProjectLayout.SCRIPTS_DIR) { it.extension == "rot" }

    public fun tests(): List<File> = inventory(ProjectLayout.TESTS_DIR) { it.extension == "rot" }

    public fun assets(): List<File> = inventory(ProjectLayout.ASSETS_DIR) { true }

    public fun relativePath(file: File): String = file.relativeTo(dir).path.replace(File.separatorChar, '/')

    private fun inventory(
        subDir: String,
        accept: (File) -> Boolean,
    ): List<File> {
        val root = File(dir, subDir)
        if (!root.isDirectory) return emptyList()
        return root
            .walkTopDown()
            .filter { it.isFile && accept(it) }
            .sortedBy { relativePath(it) }
            .toList()
    }

    public fun toJson(): JsonValue =
        jsonObj(
            "name" to JsonValue.Str(name),
            "path" to JsonValue.Str(dir.path),
            "descriptor" to descriptor.toJson(),
            "projectFile" to (projectFile?.toJson() ?: JsonValue.Null),
            "scripts" to jsonStrings(scripts().map { relativePath(it) }),
            "assets" to jsonStrings(assets().map { relativePath(it) }),
            "tests" to jsonStrings(tests().map { relativePath(it) }),
        )

    public companion object {
        /**
         * Loads a project, reporting descriptor problems into [sink].
         * `ma3d.rot` (ADR-0011) is the project file going forward;
         * `ma3d.project` remains supported and either one alone is
         * enough to load. When both exist they must agree on the name.
         */
        public fun load(
            dir: File,
            sink: DiagnosticSink,
        ): Ma3dProject? {
            val descriptorFile = File(dir, ProjectLayout.DESCRIPTOR_FILE)
            val projectFile = loadProjectFile(dir, sink)
            if (!descriptorFile.isFile) {
                if (projectFile == null) {
                    sink.error(
                        "E101",
                        "missing ma3d.project and ma3d.rot",
                        ProjectLayout.DESCRIPTOR_FILE,
                    )
                    return null
                }
                val descriptor =
                    ProjectDescriptor(
                        name = projectFile.name,
                        version = Toolchain.PROJECT_FORMAT_VERSION,
                        entry = projectFile.entry,
                        template = null,
                        raw =
                            mapOf(
                                "name" to (projectFile.name ?: ""),
                                "version" to Toolchain.PROJECT_FORMAT_VERSION.toString(),
                                "entry" to projectFile.entry,
                            ),
                    )
                return Ma3dProject(dir, descriptor, projectFile)
            }
            val descriptor = ProjectDescriptor.parse(descriptorFile.readText(), sink)
            if (projectFile?.name != null &&
                descriptor.name != null &&
                projectFile.name != descriptor.name
            ) {
                sink.warning(
                    "W522",
                    "ma3d.rot name '${projectFile.name}' differs from " +
                        "ma3d.project name '${descriptor.name}'",
                    ProjectLayout.PROJECT_FILE,
                )
            }
            return Ma3dProject(dir, descriptor, projectFile)
        }

        /** Parses ma3d.rot when present; diagnostics go to [sink]. */
        public fun loadProjectFile(
            dir: File,
            sink: DiagnosticSink,
        ): Ma3dProjectFile? {
            val file = File(dir, ProjectLayout.PROJECT_FILE)
            if (!file.isFile) return null
            return DeclarativeProjectFileEvaluator.evaluate(file.readText(), sink)
        }
    }
}

/**
 * Layout and descriptor validation (everything except compiling the
 * scripts, which lives with the commands). Collects every problem in
 * one pass so `ma3d check` never makes the user fix one error at a
 * time. Returns the loaded project when a descriptor exists at all.
 */
public fun validateProjectLayout(
    dir: File,
    sink: DiagnosticSink,
): Ma3dProject? {
    if (!dir.isDirectory) {
        sink.error("E100", "project directory does not exist: ${dir.path}")
        return null
    }
    val project = Ma3dProject.load(dir, sink)
    if (project != null) {
        val descriptor = project.descriptor
        if (descriptor.name == null) {
            sink.error("E203", "ma3d.project has no name", ProjectLayout.DESCRIPTOR_FILE)
        } else if (!descriptor.name.matches(ProjectLayout.PROJECT_NAME_PATTERN)) {
            sink.error(
                "E204",
                "invalid project name '${descriptor.name}' (letters, digits, '-' and '_')",
                ProjectLayout.DESCRIPTOR_FILE,
            )
        }
        if (descriptor.version == null && "version" !in descriptor.raw) {
            sink.error("E205", "ma3d.project has no version", ProjectLayout.DESCRIPTOR_FILE)
        } else if (descriptor.version != null &&
            descriptor.version > Toolchain.PROJECT_FORMAT_VERSION
        ) {
            sink.error(
                "E206",
                "project format ${descriptor.version} is newer than this toolchain " +
                    "(${Toolchain.PROJECT_FORMAT_VERSION}); upgrade ${Toolchain.NAME}",
                ProjectLayout.DESCRIPTOR_FILE,
            )
        }
        if (!project.entryFile().isFile) {
            sink.error("E207", "entry script does not exist: ${descriptor.entry}", descriptor.entry)
        }
    }
    if (!File(dir, ProjectLayout.SCRIPTS_DIR).isDirectory) {
        sink.error("E102", "missing scripts/", ProjectLayout.SCRIPTS_DIR)
    }
    if (!File(dir, ProjectLayout.ASSETS_DIR).isDirectory) {
        sink.error("E103", "missing assets/", ProjectLayout.ASSETS_DIR)
    }
    if (project != null) {
        if (project.scripts().isEmpty() && File(dir, ProjectLayout.SCRIPTS_DIR).isDirectory) {
            sink.warning("W101", "no Rotlang scripts under scripts/", ProjectLayout.SCRIPTS_DIR)
        }
        if (project.assets().isEmpty() && File(dir, ProjectLayout.ASSETS_DIR).isDirectory) {
            sink.warning("W102", "no assets under assets/", ProjectLayout.ASSETS_DIR)
        }
        if (!File(dir, ProjectLayout.TESTS_DIR).isDirectory) {
            sink.warning("W103", "no tests/ directory; add Rotlang tests for `ma3d rot test`")
        }
        val packageFile = File(dir, ProjectLayout.PACKAGE_FILE)
        if (!packageFile.isFile) {
            sink.warning("W104", "no rot.toml package manifest", ProjectLayout.PACKAGE_FILE)
        }
    }
    return project
}
