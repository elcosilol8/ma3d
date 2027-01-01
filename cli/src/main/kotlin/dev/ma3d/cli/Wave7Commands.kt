package dev.ma3d.cli

import dev.ma3d.assets.DependencyResolver
import dev.ma3d.assets.Ed25519Fast
import dev.ma3d.assets.Encodings
import dev.ma3d.assets.PackageDependency
import dev.ma3d.assets.PackageSigner
import dev.ma3d.assets.RegistryIndex
import dev.ma3d.assets.ResolutionResult
import dev.ma3d.assets.SemVer
import dev.ma3d.assets.Sha256
import dev.ma3d.assets.VersionRequirement
import dev.ma3d.content.ExrTiledCodec
import dev.ma3d.content.ImportException
import dev.ma3d.content.VorbisDecoder
import java.io.File

/**
 * Wave-7 toolchain commands: the registry grows from search to the full
 * offline workflow (resolve against an index file, pin into ma3d.lock,
 * verify signed packages with the fast Ed25519), bundles get a
 * verifier, and cooked/source assets get an inspector so Studio and CI
 * can see what the cooker will see:
 *
 * - `ma3d registry resolve <name[@req]>... --index <file> [--lock <file>] [--write]`
 * - `ma3d registry verify <signed.ma3dpak> [--key <hex>]`
 * - `ma3d registry info <name> --index <file>`
 * - `ma3d bundle verify <bundle.zip>` (deterministic-export checks)
 * - `ma3d inspect <asset>` (Ogg Vorbis decode stats, EXR tiled/PIZ,
 *   KTX2/ETC2 header facts, signed package facts)
 * - `ma3d audit [project-dir]` (deep doctor: ma3d.rot/lock consistency,
 *   entry/scripts/tests presence, asset inventory by extension)
 *
 * Everything is offline and file-based: the open registry is served as
 * static files, nothing here publishes to Maven or any store, and
 * ma3d.lock stays generated, never hand-edited.
 */
public object Wave7Commands {
    public val registryResolveSpecs: List<OptionSpec> =
        listOf(
            OptionSpec("index", takesValue = true, valueName = "FILE", help = "registry index text file"),
            OptionSpec("lock", takesValue = true, valueName = "FILE", help = "existing lockfile to prefer pinned versions"),
            OptionSpec("write", help = "write the resolved pins to the lock file"),
        )

    public val registryVerifySpecs: List<OptionSpec> =
        listOf(
            OptionSpec("key", takesValue = true, valueName = "HEX", help = "trusted Ed25519 public key (hex)"),
        )

    public val registryInfoSpecs: List<OptionSpec> =
        listOf(
            OptionSpec("index", takesValue = true, valueName = "FILE", help = "registry index text file"),
        )

    public val bundleSpecs: List<OptionSpec> = emptyList()

    public val inspectSpecs: List<OptionSpec> = emptyList()

    public val auditSpecs: List<OptionSpec> = emptyList()

    /** Routes `ma3d registry <search|resolve|verify|info> ...`. */
    public fun registry(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult =
        when (args.firstOrNull()) {
            "search" -> Wave6Commands.registry(args, workingDir, json)
            "resolve" -> registryResolve(args.drop(1), workingDir, json)
            "verify" -> registryVerify(args.drop(1), workingDir, json)
            "info" -> registryInfo(args.drop(1), workingDir, json)
            else ->
                usage(
                    json,
                    "registry",
                    "usage: ma3d registry <search|resolve|verify|info> ...",
                )
        }

    public fun registryResolve(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val parsed = Options.parse(args, registryResolveSpecs)
        if (!parsed.isValid || parsed.positional.isEmpty()) {
            return usage(
                json,
                "registry",
                "usage: ma3d registry resolve <name[@requirement]>... --index <file> [--lock <file>] [--write]",
            )
        }
        val index =
            loadIndex(parsed.value("index"), workingDir)
                ?: return failure(json, "registry", "registry index not found or invalid: ${parsed.value("index")}")
        val roots = mutableListOf<PackageDependency>()
        for (spec in parsed.positional) {
            val at = spec.lastIndexOf('@')
            val name = if (at > 0) spec.substring(0, at) else spec
            val requirementText = if (at > 0) spec.substring(at + 1) else "*"
            val requirement =
                try {
                    VersionRequirement.parse(requirementText)
                } catch (error: IllegalArgumentException) {
                    return failure(json, "registry", "invalid requirement '$requirementText' for $name: ${error.message}")
                }
            roots.add(PackageDependency(name, requirement))
        }
        val lockFile = parsed.value("lock")?.let { File(workingDir, it) }
        val locked = lockFile?.takeIf { it.isFile }?.let { parseLockPins(it.readText()) } ?: emptyMap()
        return when (val result = DependencyResolver.resolve(index, roots, locked)) {
            is ResolutionResult.Resolved -> {
                val lines = mutableListOf("resolved ${result.selected.size} packages:")
                for ((_, entry) in result.selected.toSortedMap()) {
                    val yanked = if (entry.yanked) " (yanked, kept by lock)" else ""
                    lines +=
                        "  ${entry.coordinate()}$yanked sha256:${entry.checksumSha256Hex.take(12)}… " +
                        "signer:${entry.signerFingerprint}"
                }
                if (parsed.hasFlag("write")) {
                    val target = lockFile ?: File(workingDir, ProjectLayout.LOCK_FILE)
                    target.writeText(result.lockfileText())
                    lines += "pins written to ${target.path}"
                } else {
                    lines += "dry run (pass --write to pin into ${lockFile?.path ?: ProjectLayout.LOCK_FILE})"
                }
                ok(json, "registry", lines, "resolved" to JsonValue.Num(result.selected.size.toLong()))
            }
            is ResolutionResult.Conflict ->
                result(
                    json,
                    "registry",
                    ExitCodes.FAILURE,
                    listOf("resolution conflict:", result.describe()),
                    "conflict" to JsonValue.Str(result.packageName),
                )
        }
    }

    public fun registryVerify(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val parsed = Options.parse(args, registryVerifySpecs)
        val path = parsed.positional.firstOrNull()
        if (!parsed.isValid || path == null) {
            return usage(json, "registry", "usage: ma3d registry verify <signed-package> [--key <hex>]")
        }
        val file = File(workingDir, path)
        if (!file.isFile) return failure(json, "registry", "file not found: ${file.path}")
        val signed =
            try {
                PackageSigner.decode(file.readBytes())
            } catch (error: Exception) {
                return failure(json, "registry", "not a signed Ma3d package: ${error.message}")
            }
        val problems = mutableListOf<String>()
        val trustedKey = parsed.value("key")
        if (trustedKey != null) {
            val keyBytes =
                try {
                    Encodings.hexDecode(trustedKey)
                } catch (error: IllegalArgumentException) {
                    return failure(json, "registry", "invalid --key hex: ${error.message}")
                }
            if (!keyBytes.contentEquals(signed.publicKey)) {
                problems += "signer ${signed.signerFingerprint()} is not the trusted key"
            }
        }
        // Fast-path signature check (radix-2^26 field arithmetic); the
        // manifest/entry cross-check below mirrors PackageSigner.verify.
        val signatureValid =
            Ed25519Fast.verify(
                signed.publicKey,
                signed.manifest.canonicalText().encodeToByteArray(),
                signed.signature,
            )
        if (!signatureValid) problems += "manifest signature does not verify (Ed25519Fast)"
        problems += PackageSigner.verify(signed).filter { it != "manifest signature does not verify" }
        val lines =
            mutableListOf(
                "package ${signed.manifest.packageName}@${signed.manifest.version}",
                "signer ${signed.signerFingerprint()} entries ${signed.manifest.entries.size}",
            )
        return if (problems.isEmpty()) {
            lines += "signature and manifest verify"
            ok(
                json,
                "registry",
                lines,
                "entries" to
                    JsonValue.Num(
                        signed.manifest.entries.size
                            .toLong(),
                    ),
            )
        } else {
            lines += problems.map { "problem: $it" }
            result(json, "registry", ExitCodes.FAILURE, lines, "problems" to JsonValue.Num(problems.size.toLong()))
        }
    }

    public fun registryInfo(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val parsed = Options.parse(args, registryInfoSpecs)
        val name = parsed.positional.firstOrNull()
        if (!parsed.isValid || name == null) {
            return usage(json, "registry", "usage: ma3d registry info <name> --index <file>")
        }
        val index =
            loadIndex(parsed.value("index"), workingDir)
                ?: return failure(json, "registry", "registry index not found or invalid: ${parsed.value("index")}")
        val versions = index.versionsOf(name)
        if (versions.isEmpty()) {
            return failure(json, "registry", "package '$name' not in index (${index.packages.size} packages)")
        }
        val lines = mutableListOf("$name — ${versions.size} versions")
        for (entry in versions) {
            val yanked = if (entry.yanked) " (yanked)" else ""
            lines += "  ${entry.version}$yanked [${entry.license}] ${entry.description}"
            for (dependency in entry.dependencies) {
                lines += "    depends on ${dependency.name} ${dependency.requirement.text}"
            }
            lines += "    sha256:${entry.checksumSha256Hex} signer:${entry.signerFingerprint}"
        }
        return ok(json, "registry", lines, "versions" to JsonValue.Num(versions.size.toLong()))
    }

    /** `ma3d bundle verify <bundle.zip>`: deterministic export checks. */
    public fun bundle(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        if (args.firstOrNull() != "verify") {
            return usage(json, "bundle", "usage: ma3d bundle verify <bundle.zip>")
        }
        val parsed = Options.parse(args.drop(1), bundleSpecs)
        val path = parsed.positional.firstOrNull()
        if (!parsed.isValid || path == null) {
            return usage(json, "bundle", "usage: ma3d bundle verify <bundle.zip>")
        }
        val file = File(workingDir, path)
        if (!file.isFile) return failure(json, "bundle", "file not found: ${file.path}")
        val bytes = file.readBytes()
        val entries =
            try {
                DeterministicZip.read(bytes)
            } catch (error: IllegalArgumentException) {
                return failure(json, "bundle", "unreadable bundle: ${error.message}")
            }
        val problems = mutableListOf<String>()
        val names = entries.map { it.path }
        if (names != names.sorted()) problems += "entries are not sorted (exports must be deterministic)"
        if (names.size != names.toSet().size) problems += "duplicate entry names"
        for (name in names) {
            if (name.startsWith("/") || name.contains("..")) problems += "unsafe entry path: $name"
            if (name.contains('\\')) problems += "entry path uses backslashes: $name"
        }
        val manifest = entries.firstOrNull { it.path == "manifest.txt" || it.path.endsWith("/manifest.txt") }
        if (manifest == null) {
            problems += "no manifest.txt entry"
        } else {
            problems += verifyManifestHashes(manifest.data.decodeToString(), entries)
        }
        val totalBytes = entries.sumOf { it.data.size }
        val lines =
            mutableListOf(
                "bundle ${file.name}: ${entries.size} entries, $totalBytes bytes uncompressed",
                "sha256 ${Encodings.hexEncode(Sha256.digest(bytes))}",
            )
        lines += entries.map { "  ${it.path} (${it.data.size} bytes)" }
        return if (problems.isEmpty()) {
            lines += "bundle verifies (sorted, manifest hashes match)"
            ok(json, "bundle", lines, "entries" to JsonValue.Num(entries.size.toLong()))
        } else {
            lines += problems.map { "problem: $it" }
            result(json, "bundle", ExitCodes.FAILURE, lines, "problems" to JsonValue.Num(problems.size.toLong()))
        }
    }

    /** `ma3d inspect <asset>`: what the cooker sees in one file. */
    public fun inspect(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val parsed = Options.parse(args, inspectSpecs)
        val path = parsed.positional.firstOrNull()
        if (!parsed.isValid || path == null) {
            return usage(json, "inspect", "usage: ma3d inspect <asset-file>")
        }
        val file = File(workingDir, path)
        if (!file.isFile) return failure(json, "inspect", "file not found: ${file.path}")
        val bytes = file.readBytes()
        val lines =
            mutableListOf(
                "inspect ${file.name}: ${bytes.size} bytes",
                "sha256 ${Encodings.hexEncode(Sha256.digest(bytes))}",
            )
        val kind = detectKind(bytes, file.extension.lowercase())
        lines += "kind: $kind"
        try {
            when (kind) {
                "ogg-vorbis" -> {
                    val audio = VorbisDecoder.decodeFile(bytes)
                    lines += "decoded: ${audio.sampleRate} Hz, ${audio.channels} channels, ${audio.frameCount} frames"
                    lines +=
                        "duration ${"%.3f".format(audio.durationSeconds)} s, " +
                        "peak ${"%.4f".format(audio.peak())}, rms ${"%.4f".format(audio.rms())}"
                }
                "exr" -> {
                    val image = ExrTiledCodec.readAny(bytes)
                    lines += "image: ${image.width}x${image.height}, channels ${image.channels.joinToString(",") { it.name }}"
                    lines += "compression: ${image.compression}"
                    for ((name, data) in image.channelData) {
                        val finite = data.filter { it.isFinite() }
                        if (finite.isNotEmpty()) {
                            lines += "  $name range ${finite.min()}..${finite.max()}"
                        }
                    }
                }
                "ktx2" -> lines += ktx2Facts(bytes)
                "signed-package" -> {
                    val signed = PackageSigner.decode(bytes)
                    lines += "package ${signed.manifest.packageName}@${signed.manifest.version}, signer ${signed.signerFingerprint()}"
                    lines += "entries ${signed.manifest.entries.size}"
                    val valid =
                        Ed25519Fast.verify(
                            signed.publicKey,
                            signed.manifest.canonicalText().encodeToByteArray(),
                            signed.signature,
                        )
                    lines += "signature ${if (valid) "verifies" else "DOES NOT VERIFY"}"
                }
                else -> lines += "no deep inspector for this kind yet; header facts only"
            }
        } catch (error: ImportException) {
            lines += "decode problem: ${error.message}"
            return result(json, "inspect", ExitCodes.FAILURE, lines, "kind" to JsonValue.Str(kind))
        } catch (error: Exception) {
            lines += "decode problem: ${error.message}"
            return result(json, "inspect", ExitCodes.FAILURE, lines, "kind" to JsonValue.Str(kind))
        }
        return ok(json, "inspect", lines, "kind" to JsonValue.Str(kind))
    }

    /** `ma3d audit [project-dir]`: deep doctor over project files. */
    public fun audit(
        args: List<String>,
        workingDir: File,
        json: Boolean,
    ): CliResult {
        val parsed = Options.parse(args, auditSpecs)
        if (!parsed.isValid) return usage(json, "audit", "usage: ma3d audit [project-dir]")
        val dir = parsed.positional.firstOrNull()?.let { File(workingDir, it) } ?: workingDir
        if (!dir.isDirectory) return failure(json, "audit", "not a directory: ${dir.path}")
        val problems = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val lines = mutableListOf("audit ${dir.path}")
        val projectFile = File(dir, ProjectLayout.PROJECT_FILE)
        val descriptorFile = File(dir, ProjectLayout.DESCRIPTOR_FILE)
        val lockFile = File(dir, ProjectLayout.LOCK_FILE)
        when {
            projectFile.isFile -> {
                lines += "ma3d.rot present (${projectFile.length()} bytes)"
                val hash = Encodings.hexEncode(Sha256.digest(projectFile.readBytes()))
                if (!lockFile.isFile) {
                    warnings += "ma3d.lock missing; run `ma3d lock` to pin dependencies"
                } else {
                    val recorded = Ma3dLockfile.recordedHash(lockFile.readText())
                    if (recorded == null) {
                        problems += "ma3d.lock has no ma3dRotHash; regenerate with `ma3d lock`"
                    } else if (recorded != hash) {
                        problems += "ma3d.lock is stale (ma3d.rot changed); run `ma3d lock`"
                    } else {
                        lines += "ma3d.lock pins match ma3d.rot"
                    }
                    val pins = parseLockPins(lockFile.readText())
                    lines += "locked dependencies: ${pins.size}"
                    for ((name, version) in pins.toSortedMap()) {
                        lines += "  $name@$version"
                    }
                }
            }
            descriptorFile.isFile ->
                warnings += "legacy ma3d.project only; run `ma3d migrate` to generate ma3d.rot + ma3d.lock"
            else -> problems += "no ma3d.rot or ma3d.project in ${dir.path}"
        }
        val scriptsDir = File(dir, ProjectLayout.SCRIPTS_DIR)
        val scripts = scriptsDir.walkTopDown().filter { it.isFile && it.extension == "rot" }.count()
        lines += "scripts: $scripts .rot files"
        if (scripts == 0) warnings += "no Rotlang scripts under ${ProjectLayout.SCRIPTS_DIR}/"
        val testsDir = File(dir, ProjectLayout.TESTS_DIR)
        val tests = testsDir.walkTopDown().filter { it.isFile && it.extension == "rot" }.count()
        lines += "tests: $tests .rot files"
        if (tests == 0) warnings += "no Rotlang tests under ${ProjectLayout.TESTS_DIR}/ (testing is first-class)"
        val assetsDir = File(dir, ProjectLayout.ASSETS_DIR)
        val assetFiles = assetsDir.walkTopDown().filter { it.isFile }.toList()
        val byExtension = assetFiles.groupingBy { it.extension.lowercase().ifEmpty { "(none)" } }.eachCount()
        lines += "assets: ${assetFiles.size} files"
        for ((extension, count) in byExtension.toSortedMap()) {
            lines += "  .$extension: $count"
        }
        val openFormats = setOf("png", "jpg", "jpeg", "exr", "hdr", "wav", "ogg", "flac", "gltf", "glb", "obj", "ktx2", "ttf", "otf")
        for (file in assetFiles) {
            val extension = file.extension.lowercase()
            if (extension.isNotEmpty() && extension !in openFormats) {
                warnings += "asset ${file.relativeTo(dir).path}: '.$extension' is not an open source format the cooker reads"
            }
        }
        lines += warnings.map { "warning: $it" }
        lines += problems.map { "problem: $it" }
        val exit = if (problems.isEmpty()) ExitCodes.OK else ExitCodes.FAILURE
        return result(
            json,
            "audit",
            exit,
            lines,
            "problems" to JsonValue.Num(problems.size.toLong()),
        )
    }

    /** Parses `name@version` pins from a lockfile text (both formats). */
    public fun parseLockPins(lockText: String): Map<String, SemVer> {
        val pins = LinkedHashMap<String, SemVer>()
        var pendingName: String? = null
        for (rawLine in lockText.lines()) {
            val line = rawLine.trim()
            when {
                line.startsWith("name =") ->
                    pendingName = line.substringAfter('=').trim().trim('"')
                line.startsWith("version =") && pendingName != null -> {
                    val version = SemVer.parseOrNull(line.substringAfter('=').trim().trim('"'))
                    if (version != null) pins[pendingName] = version
                    pendingName = null
                }
                line.contains('@') && !line.startsWith("#") -> {
                    val at = line.lastIndexOf('@')
                    val name = line.substring(0, at).trim()
                    val version = SemVer.parseOrNull(line.substring(at + 1).trim().substringBefore(' '))
                    if (name.isNotEmpty() && version != null) pins[name] = version
                }
            }
        }
        return pins
    }

    private fun loadIndex(
        indexPath: String?,
        workingDir: File,
    ): RegistryIndex? {
        if (indexPath == null) return RegistryIndex(emptyMap())
        val file = File(workingDir, indexPath)
        if (!file.isFile) return null
        return try {
            RegistryIndex.parseText(file.readText())
        } catch (error: IllegalArgumentException) {
            null
        }
    }

    private fun verifyManifestHashes(
        manifestText: String,
        entries: List<BundleEntry>,
    ): List<String> {
        val problems = mutableListOf<String>()
        val byName = entries.associateBy { it.path }
        for (rawLine in manifestText.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            // Manifest lines: "<sha256hex>  <path>" (sha256sum style) or
            // "<path> <sha256hex>"; accept both, verify what parses.
            val parts = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (parts.size < 2) continue
            val hash = parts.firstOrNull { it.length == 64 && it.all { c -> c.isDigit() || c in 'a'..'f' } } ?: continue
            val path = parts.firstOrNull { it != hash } ?: continue
            val entry = byName[path] ?: byName.entries.firstOrNull { it.key.endsWith("/$path") }?.value
            if (entry == null) {
                problems += "manifest lists missing entry: $path"
            } else if (Encodings.hexEncode(Sha256.digest(entry.data)) != hash) {
                problems += "manifest hash mismatch: $path"
            }
        }
        return problems
    }

    private fun detectKind(
        bytes: ByteArray,
        extension: String,
    ): String {
        fun startsWith(vararg magic: Int): Boolean =
            bytes.size >= magic.size && magic.indices.all { (bytes[it].toInt() and 0xFF) == magic[it] }
        return when {
            startsWith(0x4F, 0x67, 0x67, 0x53) -> "ogg-vorbis" // OggS
            startsWith(0x76, 0x2F, 0x31, 0x01) -> "exr" // 20000630 LE
            startsWith(0xAB, 0x4B, 0x54, 0x58, 0x20, 0x32, 0x30, 0xBB) -> "ktx2"
            extension == "ma3dpak" -> "signed-package"
            extension == "ogg" -> "ogg-vorbis"
            extension == "exr" -> "exr"
            extension == "ktx2" -> "ktx2"
            else -> "unknown"
        }
    }

    private fun ktx2Facts(bytes: ByteArray): List<String> {
        if (bytes.size < 80) return listOf("truncated KTX2 header")

        fun u32(at: Int): Int =
            (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8) or
                ((bytes[at + 2].toInt() and 0xFF) shl 16) or ((bytes[at + 3].toInt() and 0xFF) shl 24)
        val vkFormat = u32(12)
        val width = u32(20)
        val height = u32(24)
        val levels = u32(40)
        val supercompression = u32(44)
        val scheme =
            when (supercompression) {
                0 -> "none"
                1 -> "BasisLZ"
                2 -> "Zstd"
                3 -> "ZLIB"
                else -> "unknown($supercompression)"
            }
        return listOf(
            "vkFormat $vkFormat, ${width}x$height, ${maxOf(1, levels)} mip levels",
            "supercompression: $scheme",
        )
    }

    private fun ok(
        json: Boolean,
        command: String,
        lines: List<String>,
        extra: Pair<String, JsonValue>,
    ): CliResult = result(json, command, ExitCodes.OK, lines, extra)

    private fun failure(
        json: Boolean,
        command: String,
        message: String,
    ): CliResult = result(json, command, ExitCodes.FAILURE, listOf(message), "error" to JsonValue.Str(message))

    private fun usage(
        json: Boolean,
        command: String,
        message: String,
    ): CliResult = result(json, command, ExitCodes.USAGE, listOf(message), "error" to JsonValue.Str(message))

    private fun result(
        json: Boolean,
        command: String,
        exit: Int,
        lines: List<String>,
        extra: Pair<String, JsonValue>,
    ): CliResult =
        if (json) {
            CliResult(
                exit,
                listOf(
                    jsonObj(
                        "command" to JsonValue.Str(command),
                        "ok" to JsonValue.Bool(exit == ExitCodes.OK),
                        "exitCode" to JsonValue.Num(exit.toLong()),
                        extra,
                        "lines" to jsonStrings(lines),
                    ).render(),
                ),
            )
        } else {
            CliResult(exit, lines)
        }
}
