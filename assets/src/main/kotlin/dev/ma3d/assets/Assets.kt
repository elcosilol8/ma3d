package dev.ma3d.assets

/**
 * Stable asset identity. An [AssetId] is derived from the asset's logical path,
 * never from its bytes, so editing content keeps the id while the
 * [ContentHash] changes. Format: lowercase hex of the FNV-1a 64 path hash,
 * prefixed by kind, e.g. `mesh:9f2c...`. Paths are normalized before hashing.
 */
public data class AssetId(
    public val value: String,
) {
    init {
        require(value.isNotBlank()) { "AssetId must not be blank" }
        require(':' in value) { "AssetId must carry a kind prefix: $value" }
    }

    public val kind: String
        get() = value.substringBefore(':')

    override fun toString(): String = value

    public companion object {
        public fun of(
            kind: String,
            logicalPath: String,
        ): AssetId {
            require(kind.isNotBlank() && kind.all { it.isLowerCase() || it == '-' }) {
                "Asset kind must be lowercase kebab-case: $kind"
            }
            val normalized = normalizePath(logicalPath)
            require(normalized.isNotEmpty()) { "Asset path must not be empty" }
            return AssetId("$kind:${fnv1a64Hex(normalized.encodeToByteArray())}")
        }

        /** Normalizes separators, removes `.` segments and rejects `..` escapes. */
        public fun normalizePath(path: String): String {
            val segments =
                path
                    .replace('\\', '/')
                    .split('/')
                    .filter { it.isNotEmpty() && it != "." }
            require(segments.none { it == ".." }) { "Asset path must not contain '..': $path" }
            return segments.joinToString("/")
        }
    }
}

/**
 * Content fingerprint (FNV-1a 64 over the raw bytes plus length).
 * Deterministic and platform-independent; explicitly NOT cryptographic.
 * Cooked-asset integrity against tampering needs a real digest in Phase 5.
 */
public data class ContentHash(
    public val hex: String,
    public val byteLength: Long,
) {
    override fun toString(): String = "fnv1a64:$hex:$byteLength"

    public companion object {
        public fun of(bytes: ByteArray): ContentHash = ContentHash(fnv1a64Hex(bytes), bytes.size.toLong())

        public fun ofText(text: String): ContentHash = of(text.encodeToByteArray())
    }
}

private fun fnv1a64Hex(bytes: ByteArray): String {
    var hash = -3750763034362895579L
    for (byte in bytes) {
        hash = hash xor (byte.toInt() and 0xFF).toLong()
        hash *= 1099511628211L
    }
    return hash.toULong().toString(16).padStart(16, '0')
}

/** Raw source asset handed to an importer. */
public class SourceAsset(
    public val logicalPath: String,
    public val bytes: ByteArray,
) {
    public val contentHash: ContentHash = ContentHash.of(bytes)
    public val extension: String
        get() = logicalPath.substringAfterLast('.', "").lowercase()
}

/** Result of a successful import: identity, provenance hash and decoded payload. */
public data class ImportedAsset<T>(
    public val id: AssetId,
    public val sourcePath: String,
    public val contentHash: ContentHash,
    public val payload: T,
)

/** Typed import failure; importers return this instead of throwing on bad input. */
public data class ImportError(
    public val sourcePath: String,
    public val message: String,
)

/** Import outcome: exactly one of [Success] or [Failure]. */
public sealed interface ImportResult<out T> {
    public data class Success<T>(
        public val asset: ImportedAsset<T>,
    ) : ImportResult<T>

    public data class Failure(
        public val error: ImportError,
    ) : ImportResult<Nothing>
}

/**
 * Importer contract frozen in Phase 0: an importer declares the extensions it
 * accepts and converts source bytes into a payload, or fails with [ImportError].
 * Importers must be pure functions of the source bytes (reproducible cooking).
 */
public interface AssetImporter<T> {
    public val kind: String
    public val extensions: Set<String>

    public fun import(source: SourceAsset): ImportResult<T>
}

/** Real Phase 0 importer: UTF-8 text assets (scripts, shaders-as-text, data). */
public class TextAssetImporter : AssetImporter<String> {
    override val kind: String = "text"
    override val extensions: Set<String> = setOf("txt", "md", "rot", "json", "toml")

    override fun import(source: SourceAsset): ImportResult<String> {
        if (source.extension !in extensions) {
            return ImportResult.Failure(
                ImportError(source.logicalPath, "Unsupported text extension: .${source.extension}"),
            )
        }
        val text =
            try {
                source.bytes.decodeToString(throwOnInvalidSequence = true)
            } catch (e: CharacterCodingException) {
                return ImportResult.Failure(
                    ImportError(source.logicalPath, "Invalid UTF-8: ${e.message}"),
                )
            }
        return ImportResult.Success(
            ImportedAsset(
                id = AssetId.of(kind, source.logicalPath),
                sourcePath = AssetId.normalizePath(source.logicalPath),
                contentHash = source.contentHash,
                payload = text,
            ),
        )
    }
}

/**
 * In-memory catalog of imported assets keyed by [AssetId]. Re-importing the same
 * path replaces the entry and reports whether the content hash changed, which is
 * the Phase 0 form of the dependency/invalidation contract.
 */
public class AssetCatalog {
    private val entries: MutableMap<AssetId, ImportedAsset<*>> = mutableMapOf()

    public val size: Int
        get() = entries.size

    /** Returns true if this import changed stored content (new id or new hash). */
    public fun put(asset: ImportedAsset<*>): Boolean {
        val previous = entries.put(asset.id, asset)
        return previous == null || previous.contentHash != asset.contentHash
    }

    public fun get(id: AssetId): ImportedAsset<*>? = entries[id]

    public fun contains(id: AssetId): Boolean = id in entries

    public fun remove(id: AssetId): Boolean = entries.remove(id) != null

    /** All ids, sorted, for deterministic reports. */
    public fun ids(): List<AssetId> = entries.keys.sortedBy { it.value }

    public fun clear() {
        entries.clear()
    }
}
