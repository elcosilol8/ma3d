package dev.ma3d.cli

import dev.ma3d.assets.ContentHash
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.aot.AotEntry
import dev.ma3d.rotlang.aot.AotOptions
import dev.ma3d.rotlang.aot.AotResult
import dev.ma3d.rotlang.aot.RotlangAot
import dev.ma3d.rotlang.stdlib.RotlangStdlib
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * AOT export in the toolchain (`ma3d export`): Rotlang -> Rust -> native
 * library, packaging the existing rotlang-vm AOT backend
 * ([RotlangAot], ADR-0013) into a command Studio and CI can drive.
 *
 * The export directory holds the generated Rust crate (`src/lib.rs`,
 * `Cargo.toml`), the C header for the FFI shim (`include/<crate>.h`),
 * the compiled artifact (`lib<crate>.so` / `<crate>.dll` /
 * `lib<crate>.dylib`, or a standalone binary with `--entry main`) and
 * `export-report.json` with content hashes, the exact rustc command
 * and every diagnostic. Generated sources are kept by default: they
 * are the audit trail of what shipped, and `cargo build` can rebuild
 * the artifact without the toolchain.
 *
 * rustc is an external tool, never bundled: when it is missing the
 * generated crate is still written and the command fails with E602
 * plus install guidance, so `--emit-only` (generate now, compile in
 * CI) is a first-class flow. Cross targets pass `--target <triple>`
 * to rustc; the matching Rust std must be installed (`rustup target
 * add`), which rustc itself reports when absent.
 */
public enum class ExportTarget(
    public val id: String,
) {
    HOST("host"),
    LINUX("linux"),
    WINDOWS("windows"),
    MACOS("macos"),
    ;

    /** The concrete target [HOST] resolves to on this machine. */
    public fun resolved(osName: String = System.getProperty("os.name") ?: ""): ExportTarget =
        when {
            this != HOST -> this
            osName.startsWith("Windows", ignoreCase = true) -> WINDOWS
            osName.startsWith("Mac", ignoreCase = true) || osName.contains("Darwin", ignoreCase = true) -> MACOS
            else -> LINUX
        }

    /** Rust target triple for [arch] (`x86_64`, `aarch64`, ...). */
    public fun triple(arch: String): String {
        val cpu =
            when (arch.lowercase()) {
                "amd64", "x86_64" -> "x86_64"
                "aarch64", "arm64" -> "aarch64"
                else -> arch.lowercase()
            }
        return when (resolved()) {
            LINUX -> "$cpu-unknown-linux-gnu"
            WINDOWS -> "$cpu-pc-windows-msvc"
            MACOS -> "$cpu-apple-darwin"
            HOST -> error("HOST must be resolved before triple()")
        }
    }

    /** Native library file name for [crateName] on this target. */
    public fun libraryFileName(crateName: String): String =
        when (resolved()) {
            WINDOWS -> "$crateName.dll"
            MACOS -> "lib$crateName.dylib"
            else -> "lib$crateName.so"
        }

    /** Standalone binary file name for [crateName] on this target. */
    public fun binaryFileName(crateName: String): String = if (resolved() == WINDOWS) "$crateName.exe" else crateName

    public companion object {
        public fun byId(id: String): ExportTarget? = entries.firstOrNull { it.id == id.lowercase() }

        public fun ids(): List<String> = entries.map { it.id }
    }
}

/** Build profile for the native artifact. */
public enum class ExportProfile(
    public val id: String,
    public val optLevel: Int,
    public val debugInfo: Int,
) {
    DEBUG("debug", optLevel = 0, debugInfo = 2),
    RELEASE("release", optLevel = 2, debugInfo = 0),
    ;

    public companion object {
        public fun byId(id: String): ExportProfile? = entries.firstOrNull { it.id == id.lowercase() }
    }
}

/** Outcome of one external process (rustc) invocation. */
public data class ProcessOutcome(
    public val exitCode: Int?,
    public val stdout: List<String>,
    public val stderr: List<String>,
    public val timedOut: Boolean = false,
    public val launchError: String? = null,
) {
    public val succeeded: Boolean get() = exitCode == 0 && !timedOut && launchError == null
}

/**
 * External-process seam for the export engine. Production runs real
 * processes; tests inject a fake rustc so packaging is verified on
 * machines (and CI lanes) without a Rust toolchain.
 */
public fun interface ProcessRunner {
    public fun run(
        command: List<String>,
        workingDir: File,
        timeoutSeconds: Long,
    ): ProcessOutcome
}

/** [ProcessRunner] over [ProcessBuilder] with bounded output capture. */
public object SystemProcessRunner : ProcessRunner {
    private const val MAX_CAPTURED_LINES: Int = 400

    override fun run(
        command: List<String>,
        workingDir: File,
        timeoutSeconds: Long,
    ): ProcessOutcome {
        val process =
            try {
                ProcessBuilder(command)
                    .directory(workingDir)
                    .redirectErrorStream(false)
                    .start()
            } catch (error: java.io.IOException) {
                return ProcessOutcome(null, emptyList(), emptyList(), launchError = error.message)
            }
        val stdout = LineCollector(process.inputStream)
        val stderr = LineCollector(process.errorStream)
        val outThread =
            Thread(stdout, "ma3d-export-stdout").apply {
                isDaemon = true
                start()
            }
        val errThread =
            Thread(stderr, "ma3d-export-stderr").apply {
                isDaemon = true
                start()
            }
        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(10, TimeUnit.SECONDS)
        }
        outThread.join(2_000)
        errThread.join(2_000)
        return ProcessOutcome(
            exitCode = if (finished) process.exitValue() else null,
            stdout = stdout.lines(),
            stderr = stderr.lines(),
            timedOut = !finished,
        )
    }

    private class LineCollector(
        private val stream: java.io.InputStream,
    ) : Runnable {
        private val collected: MutableList<String> = mutableListOf()

        override fun run() {
            stream.bufferedReader().forEachLine { line ->
                synchronized(collected) {
                    if (collected.size < MAX_CAPTURED_LINES) collected += line
                }
            }
        }

        fun lines(): List<String> = synchronized(collected) { collected.toList() }
    }
}

/** Finds `rustc`: explicit path, `$RUSTC`, PATH, then `~/.cargo/bin`. */
public object RustcLocator {
    public fun locate(
        explicit: String?,
        env: Map<String, String> = System.getenv(),
        osName: String = System.getProperty("os.name") ?: "",
        homeDir: File = File(System.getProperty("user.home") ?: "."),
    ): File? {
        val windows = osName.startsWith("Windows", ignoreCase = true)
        val binaryName = if (windows) "rustc.exe" else "rustc"
        val candidates = mutableListOf<File>()
        explicit?.takeIf { it.isNotBlank() }?.let { candidates += File(it) }
        env["RUSTC"]?.takeIf { it.isNotBlank() }?.let { candidates += File(it) }
        if (explicit == null && env["RUSTC"].isNullOrBlank()) {
            val path = env["PATH"] ?: env["Path"] ?: ""
            for (entry in path.split(File.pathSeparator)) {
                if (entry.isNotBlank()) candidates += File(entry, binaryName)
            }
            candidates += File(homeDir, ".cargo/bin/$binaryName")
        }
        return candidates.firstOrNull { it.isFile && (windows || it.canExecute()) }
    }

    /** Install guidance printed with the E602 missing-rustc diagnostic. */
    public fun installHint(): List<String> =
        listOf(
            "rustc not found: AOT export needs a Rust toolchain to compile the generated crate",
            "install it with rustup (https://rustup.rs) or your OS package manager,",
            "point --rustc <path> (or \$RUSTC) at an existing rustc,",
            "or re-run with --emit-only to generate the crate now and compile it in CI",
        )
}

/** Everything one AOT export needs; see [AotExportEngine.export]. */
public data class AotExportRequest(
    /** Display name of the Rotlang source (project or script). */
    public val sourceName: String,
    public val sourceText: String,
    public val crateName: String,
    public val entry: AotEntry = AotEntry.LIBRARY,
    public val profile: ExportProfile = ExportProfile.RELEASE,
    public val target: ExportTarget = ExportTarget.HOST,
    public val outputDir: File,
    public val rustcPath: String? = null,
    public val emitOnly: Boolean = false,
    public val cleanGenerated: Boolean = false,
    public val timeoutSeconds: Long = 600,
)

/** Result of one AOT export: artifact, report and diagnostics. */
public data class AotExportResult(
    public val ok: Boolean,
    public val diagnostics: List<Diagnostic>,
    public val outputDir: File,
    public val artifactFile: File?,
    public val reportFile: File?,
    public val generatedFiles: List<File>,
    public val rustcVersion: String?,
    public val rustcCommand: List<String>,
    public val functions: List<String>,
    public val warnings: List<String>,
)

/** The export pipeline: generate, write crate, compile, package, report. */
public class AotExportEngine(
    private val runner: ProcessRunner = SystemProcessRunner,
    private val env: Map<String, String> = System.getenv(),
    private val osName: String = System.getProperty("os.name") ?: "",
    private val arch: String = System.getProperty("os.arch") ?: "x86_64",
) {
    /** State shared by the export steps after generation succeeds. */
    private class ExportContext(
        val request: AotExportRequest,
        val target: ExportTarget,
        val generated: dev.ma3d.rotlang.aot.AotOutput,
        val generatedFiles: List<File>,
        val diagnostics: MutableList<Diagnostic>,
    ) {
        val outputDir: File get() = request.outputDir
    }

    public fun export(request: AotExportRequest): AotExportResult {
        val diagnostics = mutableListOf<Diagnostic>()
        val generated =
            when (
                val result =
                    RotlangAot.generate(
                        request.sourceText,
                        AotOptions(
                            entry = request.entry,
                            crateName = request.crateName,
                            // Full engine host table: native calls reach the
                            // Kotlin registry through the registered callback.
                            hostFunctions =
                                HostRegistry()
                                    .also { RotlangStdlib.registerAll(it) }
                                    .signatures(),
                        ),
                    )
            ) {
                is AotResult.Failed -> {
                    result.diagnostics.forEach { diagnostic ->
                        diagnostics +=
                            Diagnostic.error(
                                "E601",
                                diagnostic.message,
                                request.sourceName,
                                diagnostic.span?.line,
                            )
                    }
                    return AotExportResult(
                        ok = false,
                        diagnostics = diagnostics,
                        outputDir = request.outputDir,
                        artifactFile = null,
                        reportFile = null,
                        generatedFiles = emptyList(),
                        rustcVersion = null,
                        rustcCommand = emptyList(),
                        functions = emptyList(),
                        warnings = emptyList(),
                    )
                }
                is AotResult.Ok -> result.output
            }
        generated.warnings.forEach { warning ->
            diagnostics += Diagnostic.warning("W601", warning, request.sourceName)
        }
        val context =
            ExportContext(
                request = request,
                target = request.target.resolved(osName),
                generated = generated,
                generatedFiles = writeCrate(request, generated.rustSource, generated.cargoToml, generated.cHeader),
                diagnostics = diagnostics,
            )
        if (request.emitOnly) {
            diagnostics +=
                Diagnostic.info(
                    "I601",
                    "emit-only: generated crate written, rustc not invoked",
                    request.outputDir.path,
                )
            return finish(context, ok = true, artifact = null, rustcVersion = null, command = emptyList())
        }
        val rustc = RustcLocator.locate(request.rustcPath, env, osName)
        if (rustc == null) {
            RustcLocator.installHint().forEach { line ->
                diagnostics += Diagnostic.error("E602", line, request.rustcPath ?: "rustc")
            }
            return finish(context, ok = false, artifact = null, rustcVersion = null, command = emptyList())
        }
        return compile(context, rustc)
    }

    private fun compile(
        context: ExportContext,
        rustc: File,
    ): AotExportResult {
        val request = context.request
        val versionOutcome =
            runner.run(listOf(rustc.path, "--version"), context.outputDir, VERSION_TIMEOUT_SECONDS)
        val rustcVersion =
            versionOutcome.stdout
                .firstOrNull()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        if (rustcVersion == null) {
            context.diagnostics +=
                Diagnostic.error(
                    "E602",
                    "rustc at ${rustc.path} did not report a version" +
                        (versionOutcome.launchError?.let { ": $it" } ?: ""),
                    rustc.path,
                )
            return finish(context, ok = false, artifact = null, rustcVersion = null, command = emptyList())
        }
        val artifactName =
            if (request.entry == AotEntry.LIBRARY) {
                context.target.libraryFileName(request.crateName)
            } else {
                context.target.binaryFileName(request.crateName)
            }
        val artifact = File(context.outputDir, artifactName)
        val command = rustcCommand(request, context.target, rustc, artifact)
        val outcome = runner.run(command, context.outputDir, request.timeoutSeconds)
        if (!outcome.succeeded || !artifact.isFile || artifact.length() == 0L) {
            context.diagnostics += compileFailureDiagnostics(request, outcome, artifact)
            return finish(context, ok = false, artifact = null, rustcVersion = rustcVersion, command = command)
        }
        if (request.cleanGenerated) {
            File(context.outputDir, "src").deleteRecursively()
            File(context.outputDir, "Cargo.toml").delete()
        }
        return finish(context, ok = true, artifact = artifact, rustcVersion = rustcVersion, command = command)
    }

    /** Writes the report and builds the result for a finished export. */
    private fun finish(
        context: ExportContext,
        ok: Boolean,
        artifact: File?,
        rustcVersion: String?,
        command: List<String>,
    ): AotExportResult {
        val report =
            writeReport(
                context.request,
                context.target,
                context.diagnostics,
                artifact = artifact,
                rustcVersion = rustcVersion,
                command = command,
                context.generated.functions,
                context.generated.warnings,
            )
        return AotExportResult(
            ok = ok,
            diagnostics = context.diagnostics,
            outputDir = context.outputDir,
            artifactFile = artifact,
            reportFile = report,
            generatedFiles = context.generatedFiles,
            rustcVersion = rustcVersion,
            rustcCommand = command,
            functions = context.generated.functions,
            warnings = context.generated.warnings,
        )
    }

    private fun writeCrate(
        request: AotExportRequest,
        rustSource: String,
        cargoToml: String?,
        cHeader: String?,
    ): List<File> {
        val outputDir = request.outputDir
        val written = mutableListOf<File>()
        val libRs = File(outputDir, "src/lib.rs")
        libRs.parentFile.mkdirs()
        libRs.writeText(rustSource)
        written += libRs
        if (cargoToml != null) {
            val cargo = File(outputDir, "Cargo.toml")
            cargo.writeText(cargoToml)
            written += cargo
        }
        if (cHeader != null) {
            val header = File(outputDir, "include/${request.crateName}.h")
            header.parentFile.mkdirs()
            header.writeText(cHeader)
            written += header
        }
        val readme = File(outputDir, "EXPORT.md")
        readme.writeText(exportReadme(request))
        written += readme
        return written
    }

    private fun exportReadme(request: AotExportRequest): String {
        val target = request.target.resolved(osName)
        val artifact =
            if (request.entry == AotEntry.LIBRARY) {
                target.libraryFileName(request.crateName)
            } else {
                target.binaryFileName(request.crateName)
            }
        return """
            # AOT export: ${request.crateName}

            Generated by ${Toolchain.NAME} ${Toolchain.VERSION} from `${request.sourceName}`
            (Rotlang -> Rust -> native, ADR-0013). Do not edit `src/lib.rs` by
            hand; change the Rotlang source and re-run `ma3d export`.

            - Target: ${target.id} (`${target.triple(arch)}`)
            - Profile: ${request.profile.id} (opt-level ${request.profile.optLevel})
            - Artifact: `$artifact`
            - C ABI: `include/${request.crateName}.h`
              (`ma3d_rot_init`, `ma3d_rot_call_main`, `ma3d_rot_last_error`,
              `ma3d_rot_abi_version`, `ma3d_rot_register_host`;
              single-threaded, main results cross as rendered text,
              host calls cross as typed tagged JSON to the Kotlin
              registry registered via AotNativeLibrary.registerHost)

            Rebuild without the toolchain:

            ```sh
            cargo build --${request.profile.id}          # this platform
            cargo build --${request.profile.id} --target ${target.triple(arch)}
            ```

            AOT subset: ${RotlangAot.subsetSummary}
            """.trimIndent() + "\n"
    }

    private fun rustcCommand(
        request: AotExportRequest,
        target: ExportTarget,
        rustc: File,
        artifact: File,
    ): List<String> {
        val command =
            mutableListOf(
                rustc.path,
                "--edition=2021",
                "--crate-name",
                request.crateName,
                "--crate-type",
                if (request.entry == AotEntry.LIBRARY) "cdylib" else "bin",
                "-C",
                "opt-level=${request.profile.optLevel}",
                "-C",
                "debuginfo=${request.profile.debugInfo}",
                "-C",
                "panic=unwind",
            )
        if (request.target != ExportTarget.HOST) {
            command += listOf("--target", target.triple(arch))
        }
        command += listOf("-o", artifact.path, File(request.outputDir, "src/lib.rs").path)
        return command
    }

    private fun compileFailureDiagnostics(
        request: AotExportRequest,
        outcome: ProcessOutcome,
        artifact: File,
    ): List<Diagnostic> {
        val diagnostics = mutableListOf<Diagnostic>()
        val headline =
            when {
                outcome.timedOut ->
                    "rustc timed out after ${request.timeoutSeconds}s compiling ${request.crateName}"
                outcome.launchError != null -> "could not launch rustc: ${outcome.launchError}"
                outcome.exitCode != null && outcome.exitCode != 0 ->
                    "rustc failed with exit code ${outcome.exitCode} compiling ${request.crateName}"
                else -> "rustc reported success but produced no artifact at ${artifact.path}"
            }
        diagnostics += Diagnostic.error("E603", headline, artifact.path)
        outcome.stderr.takeLast(STDERR_TAIL_LINES).forEach { line ->
            diagnostics += Diagnostic.error("E603", line, "rustc")
        }
        if (request.target != ExportTarget.HOST) {
            diagnostics +=
                Diagnostic.info(
                    "I602",
                    "cross target ${request.target.resolved(osName).triple(arch)} needs its Rust std: " +
                        "rustup target add ${request.target.resolved(osName).triple(arch)}",
                )
        }
        return diagnostics
    }

    private fun writeReport(
        request: AotExportRequest,
        target: ExportTarget,
        diagnostics: List<Diagnostic>,
        artifact: File?,
        rustcVersion: String?,
        command: List<String>,
        functions: List<String>,
        warnings: List<String>,
    ): File {
        val rustSource = File(request.outputDir, "src/lib.rs")
        val report =
            jsonObj(
                "command" to JsonValue.Str("export"),
                "ok" to JsonValue.Bool(artifact != null || request.emitOnly),
                "toolchain" to JsonValue.Str("${Toolchain.NAME} ${Toolchain.VERSION}"),
                "source" to JsonValue.Str(request.sourceName),
                "sourceHash" to JsonValue.Str(ContentHash.ofText(request.sourceText).hex),
                "crateName" to JsonValue.Str(request.crateName),
                "entry" to JsonValue.Str(request.entry.name.lowercase()),
                "profile" to JsonValue.Str(request.profile.id),
                "target" to JsonValue.Str(target.id),
                "targetTriple" to JsonValue.Str(target.triple(arch)),
                "emitOnly" to JsonValue.Bool(request.emitOnly),
                "cleanGenerated" to JsonValue.Bool(request.cleanGenerated),
                "rustcVersion" to (rustcVersion?.let { JsonValue.Str(it) } ?: JsonValue.Null),
                "rustcCommand" to jsonStrings(command),
                "rustSource" to JsonValue.Str(rustSource.path),
                "rustSourceHash" to
                    JsonValue.Str(
                        if (rustSource.isFile) ContentHash.of(rustSource.readBytes()).hex else "",
                    ),
                "artifact" to (artifact?.let { JsonValue.Str(it.path) } ?: JsonValue.Null),
                "artifactBytes" to JsonValue.Num(artifact?.length() ?: 0),
                "artifactHash" to
                    (
                        artifact?.takeIf { it.isFile }?.let { JsonValue.Str(ContentHash.of(it.readBytes()).hex) }
                            ?: JsonValue.Null
                    ),
                "functions" to jsonStrings(functions),
                "warnings" to jsonStrings(warnings),
                "diagnostics" to JsonValue.Arr(diagnostics.map { it.toJson() }),
            )
        val reportFile = File(request.outputDir, "export-report.json")
        reportFile.parentFile.mkdirs()
        reportFile.writeText(report.renderPretty() + "\n")
        return reportFile
    }

    public companion object {
        private const val VERSION_TIMEOUT_SECONDS: Long = 30
        private const val STDERR_TAIL_LINES: Int = 20

        /**
         * Valid Rust crate name derived from a project/script name:
         * lowercase, non-alphanumerics become `_`, a leading digit
         * gets the `ma3d_` prefix.
         */
        public fun crateNameFor(name: String): String {
            val cleaned =
                name
                    .lowercase()
                    .map { char -> if (char.isLetterOrDigit() || char == '_') char else '_' }
                    .joinToString("")
                    .trim('_')
                    .ifEmpty { "ma3d_game" }
            return if (cleaned.first().isDigit()) "ma3d_$cleaned" else cleaned
        }

        public fun isValidCrateName(name: String): Boolean = name.matches(Regex("[A-Za-z][A-Za-z0-9_]*"))
    }
}

/**
 * Verifies an export directory against its `export-report.json`:
 * the generated Rust source and the native artifact must hash to
 * exactly what the export recorded, and the C header must exist.
 * This is the check CI runs after copying an export between lanes,
 * and the one a user runs before shipping a library they did not
 * just build. Diagnostics use E604; a missing/unreadable report is
 * E605. Everything is local file hashing (ADR-0027).
 */
public object AotExportVerifier {
    public data class Verification(
        public val ok: Boolean,
        public val diagnostics: List<Diagnostic>,
        public val crateName: String?,
        public val artifactFile: File?,
    )

    public fun verify(exportDir: File): Verification {
        val diagnostics = mutableListOf<Diagnostic>()
        val reportFile = File(exportDir, "export-report.json")
        if (!reportFile.isFile) {
            diagnostics +=
                Diagnostic.error(
                    "E605",
                    "no export-report.json in ${exportDir.path}; not an AOT export directory",
                    exportDir.path,
                )
            return Verification(false, diagnostics, null, null)
        }
        val report =
            when (val parsed = JsonParser.parse(reportFile.readText())) {
                is JsonParser.Result.Ok -> parsed.value
                is JsonParser.Result.Failed -> {
                    diagnostics +=
                        Diagnostic.error(
                            "E605",
                            "export-report.json is not valid JSON: ${parsed.message} " +
                                "at ${parsed.locationIn(reportFile.readText())}",
                            reportFile.path,
                        )
                    return Verification(false, diagnostics, null, null)
                }
            }
        val crateName = report.member("crateName")?.asString()
        if (crateName == null) {
            diagnostics += Diagnostic.error("E605", "export report has no crateName", reportFile.path)
        }
        verifyHash(
            diagnostics,
            label = "generated Rust source",
            file = File(exportDir, "src/lib.rs"),
            expectedHash = report.member("rustSourceHash")?.asString(),
            required = report.member("cleanGenerated")?.asBoolean() != true,
        )
        val artifactPath = report.member("artifact")?.asString()
        val artifactFile =
            artifactPath?.let { path ->
                val recorded = File(path)
                if (recorded.isFile) recorded else File(exportDir, recorded.name)
            }
        if (artifactPath != null) {
            verifyHash(
                diagnostics,
                label = "native artifact",
                file = artifactFile ?: File(exportDir, "missing"),
                expectedHash = report.member("artifactHash")?.asString(),
                required = true,
            )
            val expectedBytes = (report.member("artifactBytes") as? JsonValue.Num)?.value
            if (artifactFile != null &&
                artifactFile.isFile &&
                expectedBytes != null &&
                artifactFile.length() != expectedBytes
            ) {
                diagnostics +=
                    Diagnostic.error(
                        "E604",
                        "native artifact size ${artifactFile.length()} != recorded $expectedBytes bytes",
                        artifactFile.path,
                    )
            }
        }
        if (crateName != null) {
            val header = File(exportDir, "include/$crateName.h")
            if (!header.isFile) {
                diagnostics +=
                    Diagnostic.error("E604", "missing C header include/$crateName.h", header.path)
            }
        }
        if (diagnostics.none { it.severity == Severity.ERROR }) {
            diagnostics +=
                Diagnostic.info(
                    "I603",
                    "export verified: ${crateName ?: "unknown crate"} in ${exportDir.path} " +
                        "matches export-report.json",
                    exportDir.path,
                )
        }
        return Verification(
            ok = diagnostics.none { it.severity == Severity.ERROR },
            diagnostics = diagnostics,
            crateName = crateName,
            artifactFile = artifactFile,
        )
    }

    private fun verifyHash(
        diagnostics: MutableList<Diagnostic>,
        label: String,
        file: File,
        expectedHash: String?,
        required: Boolean,
    ) {
        if (expectedHash.isNullOrEmpty()) {
            if (required) {
                diagnostics +=
                    Diagnostic.error("E604", "export report records no hash for $label", file.path)
            }
            return
        }
        if (!file.isFile) {
            if (required) {
                diagnostics += Diagnostic.error("E604", "$label missing: ${file.path}", file.path)
            }
            return
        }
        val actual = ContentHash.of(file.readBytes()).hex
        if (actual != expectedHash) {
            diagnostics +=
                Diagnostic.error(
                    "E604",
                    "$label hash mismatch: recorded $expectedHash, actual $actual " +
                        "(file changed since export; re-run `ma3d export`)",
                    file.path,
                )
        }
    }
}
