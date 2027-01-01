package dev.ma3d.cli

import dev.ma3d.assets.Checksums
import dev.ma3d.assets.Deflate
import dev.ma3d.assets.DependencyResolver
import dev.ma3d.assets.Ed25519
import dev.ma3d.assets.PackageDependency
import dev.ma3d.assets.PackageManifest
import dev.ma3d.assets.PackageNames
import dev.ma3d.assets.PackageSigner
import dev.ma3d.assets.RegistryIndex
import dev.ma3d.assets.RegistryPackageVersion
import dev.ma3d.assets.ResolutionResult
import dev.ma3d.assets.SemVer
import dev.ma3d.assets.Sha256
import dev.ma3d.assets.SignedPackage
import dev.ma3d.assets.VersionRequirement

/**
 * Toolchain side of the open package registry and of game export bundles.
 *
 * Registry: publish validation (name, version, license, signed manifest,
 * checksum), search, yank, and download verification — transport-agnostic,
 * so the same code drives a static HTTPS index today and a registry server
 * later. Nothing here publishes to Maven or any store; the registry is the
 * open one from Emanuel's decision.
 *
 * Export: a deterministic ZIP writer (sorted entries, fixed timestamps,
 * stored or raw-DEFLATE) plus the bundle layout for desktop and Android —
 * runtime, Rotlang bytecode and cooked assets — so two exports of the same
 * project are byte-identical and diffable in CI.
 */
public data class PublishRequest(
    public val name: String,
    public val version: SemVer,
    public val description: String,
    public val license: String,
    public val dependencies: List<PackageDependency>,
    public val signedPackage: SignedPackage,
)

public class PublishValidation(
    public val problems: List<String>,
    public val warnings: List<String>,
) {
    public val valid: Boolean get() = problems.isEmpty()
}

public object RegistryClient {
    private val ALLOWED_LICENSES: Set<String> =
        setOf("Apache-2.0", "MIT", "BSD-2-Clause", "BSD-3-Clause", "Zlib", "MPL-2.0", "Unlicense")

    public fun validatePublish(
        request: PublishRequest,
        index: RegistryIndex,
    ): PublishValidation {
        val problems = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        if (!PackageNames.isValid(request.name)) {
            problems.add("invalid package name '${request.name}' (lowercase, digits, '-', optional @scope/)")
        }
        if (request.description.isBlank()) {
            warnings.add("package has no description; registry search will rank it poorly")
        }
        if (request.license !in ALLOWED_LICENSES) {
            problems.add("license '${request.license}' is not in the open-registry allowlist $ALLOWED_LICENSES")
        }
        val existing = index.find(request.name, request.version)
        if (existing != null && !existing.yanked) {
            problems.add("${request.name}@${request.version} already exists; versions are immutable, bump the version")
        }
        if (existing != null && existing.yanked) {
            problems.add("${request.name}@${request.version} was yanked; yanked versions cannot be republished")
        }
        val manifest = request.signedPackage.manifest
        if (manifest.packageName != request.name) {
            problems.add("signed manifest name '${manifest.packageName}' != publish name '${request.name}'")
        }
        if (manifest.version != request.version.toString()) {
            problems.add("signed manifest version '${manifest.version}' != publish version '${request.version}'")
        }
        problems.addAll(PackageSigner.verify(request.signedPackage).map { "signature: $it" })
        for (dependency in request.dependencies) {
            if (!PackageNames.isValid(dependency.name)) {
                problems.add("invalid dependency name '${dependency.name}'")
            }
            if (dependency.name == request.name) {
                problems.add("package cannot depend on itself")
            }
            if (index.versionsOf(dependency.name).isEmpty()) {
                warnings.add("dependency '${dependency.name}' is not in the registry yet")
            }
        }
        val latest = index.versionsOf(request.name).filter { !it.yanked }.maxByOrNull { it.version }
        if (latest != null && request.version < latest.version) {
            warnings.add("publishing ${request.version} below latest ${latest.version}; it will not become the default")
        }
        return PublishValidation(problems, warnings)
    }

    /** Builds the index entry a successful publish appends. */
    public fun indexEntryFor(request: PublishRequest): RegistryPackageVersion =
        RegistryPackageVersion(
            name = request.name,
            version = request.version,
            dependencies = request.dependencies,
            checksumSha256Hex = Sha256.hexDigest(request.signedPackage.packageBytes),
            signerFingerprint = request.signedPackage.signerFingerprint(),
            yanked = false,
            description = request.description,
            license = request.license,
        )

    /** Returns a new index with [entry] added (indexes are immutable). */
    public fun withPublished(
        index: RegistryIndex,
        entry: RegistryPackageVersion,
    ): RegistryIndex {
        val packages = index.packages.mapValues { it.value.toMutableList() }.toMutableMap()
        packages.getOrPut(entry.name) { mutableListOf() }.add(entry)
        return RegistryIndex(packages)
    }

    /** Returns a new index with one version yanked (never deleted). */
    public fun withYanked(
        index: RegistryIndex,
        name: String,
        version: SemVer,
    ): RegistryIndex {
        val packages =
            index.packages.mapValues { (packageName, versions) ->
                versions.map { entry ->
                    if (packageName == name && entry.version == version) {
                        RegistryPackageVersion(
                            name = entry.name,
                            version = entry.version,
                            dependencies = entry.dependencies,
                            checksumSha256Hex = entry.checksumSha256Hex,
                            signerFingerprint = entry.signerFingerprint,
                            yanked = true,
                            description = entry.description,
                            license = entry.license,
                        )
                    } else {
                        entry
                    }
                }
            }
        return RegistryIndex(packages)
    }

    /**
     * Verifies a downloaded signed package against its index entry:
     * checksum, signer fingerprint and manifest signature must all agree.
     */
    public fun verifyDownload(
        entry: RegistryPackageVersion,
        signedPackage: SignedPackage,
        trustedKeys: List<ByteArray> = emptyList(),
    ): List<String> {
        val problems = mutableListOf<String>()
        val checksum = Sha256.hexDigest(signedPackage.packageBytes)
        if (checksum != entry.checksumSha256Hex) {
            problems.add("checksum mismatch for ${entry.coordinate()}: index ${entry.checksumSha256Hex}, got $checksum")
        }
        if (signedPackage.signerFingerprint() != entry.signerFingerprint) {
            problems.add(
                "signer mismatch for ${entry.coordinate()}: index ${entry.signerFingerprint}, " +
                    "got ${signedPackage.signerFingerprint()}",
            )
        }
        if (signedPackage.manifest.packageName != entry.name ||
            signedPackage.manifest.version != entry.version.toString()
        ) {
            problems.add("manifest coordinate does not match index entry ${entry.coordinate()}")
        }
        problems.addAll(PackageSigner.verify(signedPackage, trustedKeys))
        return problems
    }

    /** Resolves project dependencies and renders the lockfile, or the conflict. */
    public fun resolveToLockfile(
        index: RegistryIndex,
        dependencies: Map<String, String>,
        existingLockfile: String? = null,
    ): Pair<String?, String?> {
        val roots =
            dependencies.map { (name, requirement) ->
                PackageDependency(name, VersionRequirement.parse(requirement))
            }
        val locked = existingLockfile?.let { DependencyResolver.parseLockfile(it) } ?: emptyMap()
        return when (val result = DependencyResolver.resolve(index, roots, locked)) {
            is ResolutionResult.Resolved -> result.lockfileText() to null
            is ResolutionResult.Conflict -> null to result.describe()
        }
    }

    /** Signs a package for publishing with a seed-derived key. */
    public fun signForPublish(
        name: String,
        version: SemVer,
        packageBytes: ByteArray,
        seed: ByteArray,
    ): SignedPackage = PackageSigner.sign(name, version.toString(), packageBytes, Ed25519.keyPairFromSeed(seed))

    public fun manifestOf(signedPackage: SignedPackage): PackageManifest = signedPackage.manifest
}

/** One file inside an export bundle. */
public class BundleEntry(
    public val path: String,
    public val data: ByteArray,
    public val executable: Boolean = false,
    public val compress: Boolean = true,
)

public enum class ExportPlatform(
    public val id: String,
) {
    WINDOWS_X64("windows-x64"),
    LINUX_X64("linux-x64"),
    MACOS_ARM64("macos-arm64"),
    MACOS_X64("macos-x64"),
    ANDROID_ARM64("android-arm64"),
    ANDROID_X64("android-x64"),
}

public class ExportBundlePlan(
    public val gameName: String,
    public val version: String,
    public val platform: ExportPlatform,
    public val entries: List<BundleEntry>,
) {
    public val totalBytes: Long get() = entries.sumOf { it.data.size.toLong() }

    public fun manifestJson(): String {
        val files =
            entries.sortedBy { it.path }.map { entry ->
                JsonValue.Obj(
                    listOf(
                        "path" to JsonValue.Str(entry.path),
                        "size" to JsonValue.Num(entry.data.size.toLong()),
                        "sha256" to JsonValue.Str(Sha256.hexDigest(entry.data)),
                        "executable" to JsonValue.Bool(entry.executable),
                    ),
                )
            }
        return JsonValue
            .Obj(
                listOf(
                    "game" to JsonValue.Str(gameName),
                    "version" to JsonValue.Str(version),
                    "platform" to JsonValue.Str(platform.id),
                    "files" to JsonValue.Arr(files),
                ),
            ).renderPretty()
    }
}

public object ExportBundler {
    /**
     * Lays out a desktop bundle: launcher + runtime libraries next to
     * `game/` (bytecode + cooked assets) and a manifest. Android gets the
     * asset-pack layout the GameActivity shell reads (`assets/game/...`
     * plus native libraries under `lib/<abi>/`).
     */
    public fun plan(
        gameName: String,
        version: String,
        platform: ExportPlatform,
        runtimeFiles: Map<String, ByteArray>,
        bytecode: ByteArray,
        cookedAssets: Map<String, ByteArray>,
        launcherName: String = gameName,
    ): ExportBundlePlan {
        require(gameName.isNotBlank()) { "game name must not be blank" }
        val entries = mutableListOf<BundleEntry>()
        val isAndroid = platform == ExportPlatform.ANDROID_ARM64 || platform == ExportPlatform.ANDROID_X64
        if (isAndroid) {
            val abi = if (platform == ExportPlatform.ANDROID_ARM64) "arm64-v8a" else "x86_64"
            for ((path, data) in runtimeFiles.toSortedMap()) {
                val target =
                    if (path.endsWith(".so")) "lib/$abi/${path.substringAfterLast('/')}" else "assets/runtime/$path"
                entries.add(BundleEntry(target, data, executable = path.endsWith(".so")))
            }
            entries.add(BundleEntry("assets/game/main.rotbc", bytecode))
            for ((path, data) in cookedAssets.toSortedMap()) {
                entries.add(BundleEntry("assets/game/cooked/$path", data))
            }
        } else {
            val launcherExtension = if (platform == ExportPlatform.WINDOWS_X64) ".exe" else ""
            val launcherBytes = runtimeFiles["launcher"] ?: ByteArray(0)
            entries.add(BundleEntry("$launcherName$launcherExtension", launcherBytes, executable = true, compress = false))
            for ((path, data) in runtimeFiles.toSortedMap()) {
                if (path == "launcher") continue
                val executable = path.endsWith(".so") || path.endsWith(".dylib") || path.endsWith(".dll")
                entries.add(BundleEntry("runtime/$path", data, executable = executable))
            }
            entries.add(BundleEntry("game/main.rotbc", bytecode))
            for ((path, data) in cookedAssets.toSortedMap()) {
                entries.add(BundleEntry("game/cooked/$path", data))
            }
        }
        val plan = ExportBundlePlan(gameName, version, platform, entries)
        val manifestEntry =
            BundleEntry(
                path = if (isAndroid) "assets/game/bundle.json" else "bundle.json",
                data = plan.manifestJson().encodeToByteArray(),
            )
        return ExportBundlePlan(gameName, version, platform, entries + manifestEntry)
    }

    public fun writeZip(plan: ExportBundlePlan): ByteArray = DeterministicZip.write(plan.entries)
}

/**
 * Deterministic ZIP: entries sorted by path, DOS timestamp pinned to
 * 1980-01-01, no extra fields, raw DEFLATE or stored per entry. Same input,
 * same bytes — export bundles can be hashed and compared in CI.
 */
public object DeterministicZip {
    public fun write(entries: List<BundleEntry>): ByteArray {
        val sorted = entries.sortedBy { it.path }
        val out = ArrayList<Byte>()
        val central = ArrayList<Byte>()

        fun addInt(
            target: MutableList<Byte>,
            value: Int,
        ) {
            for (i in 0 until 4) target.add((value ushr (i * 8)).toByte())
        }

        fun addShort(
            target: MutableList<Byte>,
            value: Int,
        ) {
            target.add(value.toByte())
            target.add((value ushr 8).toByte())
        }

        fun addBytes(
            target: MutableList<Byte>,
            bytes: ByteArray,
        ) {
            for (byte in bytes) target.add(byte)
        }
        for (entry in sorted) {
            val nameBytes = entry.path.encodeToByteArray()
            val crc = Checksums.crc32(entry.data)
            val compressed = if (entry.compress && entry.data.isNotEmpty()) Deflate.deflate(entry.data) else entry.data
            val method = if (entry.compress && entry.data.isNotEmpty() && compressed.size < entry.data.size) 8 else 0
            val stored = if (method == 8) compressed else entry.data
            val localOffset = out.size
            addInt(out, 0x04034B50)
            addShort(out, 20) // version needed
            addShort(out, 0x0800) // UTF-8 flag
            addShort(out, method)
            addShort(out, 0) // mod time
            addShort(out, 0x21) // mod date: 1980-01-01
            addInt(out, crc)
            addInt(out, stored.size)
            addInt(out, entry.data.size)
            addShort(out, nameBytes.size)
            addShort(out, 0) // extra length
            addBytes(out, nameBytes)
            addBytes(out, stored)

            addInt(central, 0x02014B50)
            addShort(central, 0x0314) // version made by: Unix, 2.0
            addShort(central, 20)
            addShort(central, 0x0800)
            addShort(central, method)
            addShort(central, 0)
            addShort(central, 0x21)
            addInt(central, crc)
            addInt(central, stored.size)
            addInt(central, entry.data.size)
            addShort(central, nameBytes.size)
            addShort(central, 0) // extra
            addShort(central, 0) // comment
            addShort(central, 0) // disk number
            addShort(central, 0) // internal attributes
            val unixMode = if (entry.executable) 0x81ED else 0x81A4
            addInt(central, unixMode shl 16)
            addInt(central, localOffset)
            addBytes(central, nameBytes)
        }
        val centralOffset = out.size
        addBytes(out, ByteArray(central.size) { central[it] })
        addInt(out, 0x06054B50)
        addShort(out, 0)
        addShort(out, 0)
        addShort(out, sorted.size)
        addShort(out, sorted.size)
        addInt(out, central.size)
        addInt(out, centralOffset)
        addShort(out, 0) // comment length
        return ByteArray(out.size) { out[it] }
    }

    /** Reads back a ZIP written here (and ordinary stored/deflated ZIPs). */
    public fun read(bytes: ByteArray): List<BundleEntry> {
        val entries = mutableListOf<BundleEntry>()
        var offset = 0

        fun u16(at: Int): Int = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)

        fun u32(at: Int): Int =
            (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8) or
                ((bytes[at + 2].toInt() and 0xFF) shl 16) or ((bytes[at + 3].toInt() and 0xFF) shl 24)
        while (offset + 30 <= bytes.size && u32(offset) == 0x04034B50) {
            val method = u16(offset + 8)
            val compressedSize = u32(offset + 18)
            val uncompressedSize = u32(offset + 22)
            val nameLength = u16(offset + 26)
            val extraLength = u16(offset + 28)
            val nameStart = offset + 30
            val dataStart = nameStart + nameLength + extraLength
            if (dataStart + compressedSize > bytes.size) {
                throw IllegalArgumentException("ZIP entry overruns file at $offset")
            }
            val name = bytes.copyOfRange(nameStart, nameStart + nameLength).decodeToString()
            val stored = bytes.copyOfRange(dataStart, dataStart + compressedSize)
            val data =
                when (method) {
                    0 -> stored
                    8 -> Deflate.inflate(stored, uncompressedSize)
                    else -> throw IllegalArgumentException("unsupported ZIP method $method for $name")
                }
            if (data.size != uncompressedSize) {
                throw IllegalArgumentException("ZIP entry $name decoded to ${data.size}, expected $uncompressedSize")
            }
            entries.add(BundleEntry(name, data))
            offset = dataStart + compressedSize
        }
        return entries
    }
}
