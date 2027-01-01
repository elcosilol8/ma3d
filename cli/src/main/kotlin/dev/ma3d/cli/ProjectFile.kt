package dev.ma3d.cli

/**
 * Typed model of `ma3d.rot`, the Ma3d project file (ADR-0011): the
 * equivalent of Cargo.toml / build.gradle.kts, but written in Rotlang
 * as a declarative DSL at the project root.
 *
 * The file is declarative and schema-validated: the toolchain and
 * Ma3d Studio evaluate it in a sandbox with no arbitrary side effects
 * (see [ProjectFileEvaluator]), with clear typed errors and versioned
 * migration ([ProjectFileMigration]). It covers identity, targets
 * (desktop/android), window, rendering, physics, assets, Rotlang
 * dependencies, build/export and profiles. Resolved dependencies are
 * pinned in a generated `ma3d.lock`, never hand-edited ([Ma3dLockfile]).
 */
public data class WindowSettings(
    public val title: String? = null,
    public val width: Int = 1280,
    public val height: Int = 720,
    public val fullscreen: Boolean = false,
    public val vsync: Boolean = true,
    public val resizable: Boolean = true,
)

public data class RenderSettings(
    /** auto | vulkan | opengl | software */
    public val backend: String = "auto",
    public val msaa: Int = 4,
    public val hdr: Boolean = false,
    public val maxFps: Int = 0,
)

public data class PhysicsSettings(
    public val gravity: List<Double> = listOf(0.0, -9.8, 0.0),
    public val tickRate: Int = 60,
    public val substeps: Int = 1,
)

public data class DesktopTarget(
    public val enabled: Boolean = true,
)

public data class AndroidTarget(
    public val enabled: Boolean = false,
    public val minSdk: Int = 24,
    public val targetSdk: Int = 34,
    /** landscape | portrait | sensor */
    public val orientation: String = "landscape",
    public val applicationId: String? = null,
)

public data class TargetsSettings(
    public val desktop: DesktopTarget = DesktopTarget(),
    public val android: AndroidTarget = AndroidTarget(),
)

public data class AssetsSettings(
    public val include: List<String> = listOf("assets/**"),
    /** deflate | stored | lz77 */
    public val compression: String = "deflate",
)

public data class RotlangDependency(
    public val name: String,
    public val version: String,
)

public data class BuildSettings(
    public val output: String = "build",
    public val cook: Boolean = true,
    public val exportDesktop: Boolean = true,
    public val exportAndroid: Boolean = false,
)

public data class BuildProfile(
    public val name: String,
    public val optimize: Int = 0,
    public val debugSymbols: Boolean = false,
)

/** One parsed, schema-validated `ma3d.rot`. */
public data class Ma3dProjectFile(
    public val schema: Int = CURRENT_SCHEMA,
    public val name: String? = null,
    public val version: String = "0.1.0",
    public val entry: String = ProjectDescriptor.DEFAULT_ENTRY,
    public val window: WindowSettings = WindowSettings(),
    public val render: RenderSettings = RenderSettings(),
    public val physics: PhysicsSettings = PhysicsSettings(),
    public val targets: TargetsSettings = TargetsSettings(),
    public val assets: AssetsSettings = AssetsSettings(),
    public val dependencies: List<RotlangDependency> = emptyList(),
    public val build: BuildSettings = BuildSettings(),
    public val profiles: List<BuildProfile> = DEFAULT_PROFILES,
) {
    public fun profile(name: String): BuildProfile? = profiles.firstOrNull { it.name == name }

    public fun toJson(): JsonValue =
        jsonObj(
            "schema" to JsonValue.Num(schema.toLong()),
            "name" to (name?.let { JsonValue.Str(it) } ?: JsonValue.Null),
            "version" to JsonValue.Str(version),
            "entry" to JsonValue.Str(entry),
            "window" to
                jsonObj(
                    "title" to (window.title?.let { JsonValue.Str(it) } ?: JsonValue.Null),
                    "width" to JsonValue.Num(window.width.toLong()),
                    "height" to JsonValue.Num(window.height.toLong()),
                    "fullscreen" to JsonValue.Bool(window.fullscreen),
                    "vsync" to JsonValue.Bool(window.vsync),
                    "resizable" to JsonValue.Bool(window.resizable),
                ),
            "render" to
                jsonObj(
                    "backend" to JsonValue.Str(render.backend),
                    "msaa" to JsonValue.Num(render.msaa.toLong()),
                    "hdr" to JsonValue.Bool(render.hdr),
                    "maxFps" to JsonValue.Num(render.maxFps.toLong()),
                ),
            "physics" to
                jsonObj(
                    "gravity" to JsonValue.Arr(physics.gravity.map { JsonValue.Real(it) }),
                    "tickRate" to JsonValue.Num(physics.tickRate.toLong()),
                    "substeps" to JsonValue.Num(physics.substeps.toLong()),
                ),
            "targets" to
                jsonObj(
                    "desktop" to jsonObj("enabled" to JsonValue.Bool(targets.desktop.enabled)),
                    "android" to
                        jsonObj(
                            "enabled" to JsonValue.Bool(targets.android.enabled),
                            "minSdk" to JsonValue.Num(targets.android.minSdk.toLong()),
                            "targetSdk" to JsonValue.Num(targets.android.targetSdk.toLong()),
                            "orientation" to JsonValue.Str(targets.android.orientation),
                            "applicationId" to
                                (targets.android.applicationId?.let { JsonValue.Str(it) } ?: JsonValue.Null),
                        ),
                ),
            "assets" to
                jsonObj(
                    "include" to jsonStrings(assets.include),
                    "compression" to JsonValue.Str(assets.compression),
                ),
            "dependencies" to
                JsonValue.Arr(
                    dependencies.map { dependency ->
                        jsonObj(
                            "name" to JsonValue.Str(dependency.name),
                            "version" to JsonValue.Str(dependency.version),
                        )
                    },
                ),
            "build" to
                jsonObj(
                    "output" to JsonValue.Str(build.output),
                    "cook" to JsonValue.Bool(build.cook),
                    "exportDesktop" to JsonValue.Bool(build.exportDesktop),
                    "exportAndroid" to JsonValue.Bool(build.exportAndroid),
                ),
            "profiles" to
                JsonValue.Arr(
                    profiles.map { profile ->
                        jsonObj(
                            "name" to JsonValue.Str(profile.name),
                            "optimize" to JsonValue.Num(profile.optimize.toLong()),
                            "debugSymbols" to JsonValue.Bool(profile.debugSymbols),
                        )
                    },
                ),
        )

    /**
     * Canonical DSL rendering: what templates generate and migration
     * writes. Deterministic — same model, same bytes — so diffs in
     * version control stay meaningful.
     */
    public fun render(): String {
        val out = StringBuilder()
        out.appendLine("// ma3d.rot — Ma3d project file (ADR-0011).")
        out.appendLine("// Declarative Rotlang DSL, schema-validated by the Ma3d Toolchain")
        out.appendLine("// and Ma3d Studio. No code runs from this file.")
        out.appendLine()
        out.appendLine("project {")
        out.appendLine("    schema = $schema")
        name?.let { out.appendLine("    name = ${quote(it)}") }
        out.appendLine("    version = ${quote(version)}")
        out.appendLine("    entry = ${quote(entry)}")
        out.appendLine("}")
        out.appendLine()
        out.appendLine("window {")
        window.title?.let { out.appendLine("    title = ${quote(it)}") }
        out.appendLine("    width = ${window.width}")
        out.appendLine("    height = ${window.height}")
        out.appendLine("    fullscreen = ${window.fullscreen}")
        out.appendLine("    vsync = ${window.vsync}")
        out.appendLine("    resizable = ${window.resizable}")
        out.appendLine("}")
        out.appendLine()
        out.appendLine("render {")
        out.appendLine("    backend = ${quote(render.backend)}")
        out.appendLine("    msaa = ${render.msaa}")
        out.appendLine("    hdr = ${render.hdr}")
        out.appendLine("    maxFps = ${render.maxFps}")
        out.appendLine("}")
        out.appendLine()
        out.appendLine("physics {")
        out.appendLine("    gravity = [${physics.gravity.joinToString(", ") { renderNumber(it) }}]")
        out.appendLine("    tickRate = ${physics.tickRate}")
        out.appendLine("    substeps = ${physics.substeps}")
        out.appendLine("}")
        out.appendLine()
        out.appendLine("targets {")
        out.appendLine("    desktop {")
        out.appendLine("        enabled = ${targets.desktop.enabled}")
        out.appendLine("    }")
        out.appendLine("    android {")
        out.appendLine("        enabled = ${targets.android.enabled}")
        out.appendLine("        minSdk = ${targets.android.minSdk}")
        out.appendLine("        targetSdk = ${targets.android.targetSdk}")
        out.appendLine("        orientation = ${quote(targets.android.orientation)}")
        targets.android.applicationId?.let {
            out.appendLine("        applicationId = ${quote(it)}")
        }
        out.appendLine("    }")
        out.appendLine("}")
        out.appendLine()
        out.appendLine("assets {")
        out.appendLine("    include = [${assets.include.joinToString(", ") { quote(it) }}]")
        out.appendLine("    compression = ${quote(assets.compression)}")
        out.appendLine("}")
        if (dependencies.isNotEmpty()) {
            out.appendLine()
            out.appendLine("dependencies {")
            for (dependency in dependencies.sortedBy { it.name }) {
                out.appendLine("    rotlang(${quote(dependency.name)}, ${quote(dependency.version)})")
            }
            out.appendLine("}")
        }
        out.appendLine()
        out.appendLine("build {")
        out.appendLine("    output = ${quote(build.output)}")
        out.appendLine("    cook = ${build.cook}")
        out.appendLine("    exportDesktop = ${build.exportDesktop}")
        out.appendLine("    exportAndroid = ${build.exportAndroid}")
        out.appendLine("}")
        out.appendLine()
        out.appendLine("profiles {")
        for (profile in profiles) {
            out.appendLine("    ${profile.name} {")
            out.appendLine("        optimize = ${profile.optimize}")
            out.appendLine("        debugSymbols = ${profile.debugSymbols}")
            out.appendLine("    }")
        }
        out.appendLine("}")
        return out.toString()
    }

    public companion object {
        public const val CURRENT_SCHEMA: Int = 1
        public val DEFAULT_PROFILES: List<BuildProfile> =
            listOf(
                BuildProfile("debug", optimize = 0, debugSymbols = true),
                BuildProfile("release", optimize = 2, debugSymbols = false),
            )

        internal fun quote(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

        internal fun renderNumber(value: Double): String =
            if (value == value.toLong().toDouble()) "${value.toLong()}.0" else value.toString()
    }
}

/**
 * Sandbox evaluator for `ma3d.rot`. The declarative implementation in
 * the toolchain ([DeclarativeProjectFileEvaluator]) parses only the
 * declarative subset — sections, literal assignments, dependency
 * calls — and rejects anything executable (functions, imports,
 * expressions, host calls) with a clear error, so evaluating a
 * project file can never run arbitrary code. When the Rotlang VM
 * grows a sandboxed declarative mode, it can implement this same
 * interface without changing callers.
 */
public interface ProjectFileEvaluator {
    public fun evaluate(
        source: String,
        sink: DiagnosticSink,
    ): Ma3dProjectFile?
}

/** Versioned migration of `ma3d.rot` between schema versions. */
public object ProjectFileMigration {
    /**
     * Migrates a parsed file to [Ma3dProjectFile.CURRENT_SCHEMA].
     * Schema 0 was the pre-release flat format (`title`/`width` at the
     * top level, no profiles); its values were already folded into the
     * model by the parser's legacy key handling, so migration here is
     * stamping the current schema and filling new defaults.
     */
    public fun migrate(
        file: Ma3dProjectFile,
        sink: DiagnosticSink,
    ): Ma3dProjectFile? {
        if (file.schema > Ma3dProjectFile.CURRENT_SCHEMA) {
            sink.error(
                "E501",
                "ma3d.rot schema ${file.schema} is newer than this toolchain " +
                    "(${Ma3dProjectFile.CURRENT_SCHEMA}); upgrade ${Toolchain.NAME}",
                ProjectLayout.PROJECT_FILE,
            )
            return null
        }
        if (file.schema < Ma3dProjectFile.CURRENT_SCHEMA) {
            sink.info(
                "I501",
                "ma3d.rot schema ${file.schema} migrated to " +
                    "${Ma3dProjectFile.CURRENT_SCHEMA}; run `ma3d migrate` to rewrite it",
                ProjectLayout.PROJECT_FILE,
            )
            return file.copy(
                schema = Ma3dProjectFile.CURRENT_SCHEMA,
                profiles = file.profiles.ifEmpty { Ma3dProjectFile.DEFAULT_PROFILES },
            )
        }
        return file
    }
}

/**
 * `ma3d.lock`: generated lockfile pinning the Rotlang dependencies
 * declared in `ma3d.rot` plus a content hash of the project file, so
 * a stale lock is detectable. Never hand-edited; regenerate with
 * `ma3d lock` (build does it too). Deterministic rendering.
 */
public object Ma3dLockfile {
    public const val HEADER: String =
        "# ma3d.lock — generated by the Ma3d Toolchain. Do not edit; run `ma3d lock`."

    public fun render(
        file: Ma3dProjectFile,
        projectFileHashHex: String,
    ): String {
        val out = StringBuilder()
        out.appendLine(HEADER)
        out.appendLine("schema = ${Ma3dProjectFile.CURRENT_SCHEMA}")
        out.appendLine("project = ${Ma3dProjectFile.quote(file.name ?: "unnamed")}")
        out.appendLine("projectVersion = ${Ma3dProjectFile.quote(file.version)}")
        out.appendLine("ma3dRotHash = ${Ma3dProjectFile.quote(projectFileHashHex)}")
        for (dependency in file.dependencies.sortedBy { it.name }) {
            out.appendLine()
            out.appendLine("[[dependency]]")
            out.appendLine("name = ${Ma3dProjectFile.quote(dependency.name)}")
            out.appendLine("version = ${Ma3dProjectFile.quote(dependency.version)}")
            out.appendLine("source = \"rotlang-registry\"")
        }
        return out.toString()
    }

    /** Hash recorded in an existing lockfile, or null when absent. */
    public fun recordedHash(lockText: String): String? =
        lockText
            .lines()
            .firstOrNull { it.trim().startsWith("ma3dRotHash") }
            ?.substringAfter('=')
            ?.trim()
            ?.trim('"')
}
