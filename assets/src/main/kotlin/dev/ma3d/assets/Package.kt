package dev.ma3d.assets

/**
 * Cooked asset package (.ma3dpak): a table of contents with per-entry
 * compression (stored / LZ77 / deflate), content hashes and deduplication of
 * identical payloads. Format is a [BinaryEnvelope] with magic "MPAK".
 */
public enum class PackageCompression { STORED, LZ77, DEFLATE }

public class PackageEntry(
    public val path: String,
    public val kind: String,
    public val compression: PackageCompression,
    public val storedSize: Int,
    public val originalSize: Int,
    public val contentHash: ContentHash,
    internal val dataOffset: Int,
)

public class AssetPackage private constructor(
    public val entries: List<PackageEntry>,
    private val payload: ByteArray,
) {
    private val byPath: Map<String, PackageEntry> = entries.associateBy { it.path }

    public val size: Int get() = entries.size

    public fun contains(path: String): Boolean = AssetId.normalizePath(path) in byPath

    public fun entry(path: String): PackageEntry? = byPath[AssetId.normalizePath(path)]

    public fun paths(): List<String> = entries.map { it.path }

    public fun totalStoredSize(): Long = entries.sumOf { it.storedSize.toLong() }

    public fun totalOriginalSize(): Long = entries.sumOf { it.originalSize.toLong() }

    /** Extracts and verifies one entry (hash check after decompression). */
    public fun extract(path: String): ByteArray {
        val entry =
            entry(path)
                ?: throw BinaryFormatException("package has no entry: $path")
        val stored = payload.copyOfRange(entry.dataOffset, entry.dataOffset + entry.storedSize)
        val data =
            when (entry.compression) {
                PackageCompression.STORED -> stored
                PackageCompression.LZ77 -> Lz77.decode(stored)
                PackageCompression.DEFLATE -> Deflate.inflate(stored, entry.originalSize)
            }
        if (data.size != entry.originalSize) {
            throw BinaryFormatException("package entry $path size mismatch")
        }
        if (ContentHash.of(data) != entry.contentHash) {
            throw BinaryFormatException("package entry $path hash mismatch (corrupted package)")
        }
        return data
    }

    public fun extractText(path: String): String = extract(path).decodeToString()

    /** Verifies every entry; returns the paths that fail. */
    public fun verify(): List<String> {
        val failures = mutableListOf<String>()
        for (entry in entries) {
            try {
                extract(entry.path)
            } catch (e: BinaryFormatException) {
                failures.add(entry.path)
            }
        }
        return failures
    }

    public companion object {
        public const val MAGIC: String = "MPAK"
        public const val VERSION: Int = 1

        public fun read(bytes: ByteArray): AssetPackage {
            val envelope = BinaryEnvelope.unwrap(MAGIC, VERSION, bytes)
            val reader = BinaryReader(envelope.payload)
            val entryCount = reader.readVarUInt().toInt()

            data class RawEntry(
                val path: String,
                val kind: String,
                val compression: PackageCompression,
                val storedSize: Int,
                val originalSize: Int,
                val hash: ContentHash,
                val dataOffset: Int,
            )
            val rawEntries =
                List(entryCount) {
                    val path = reader.readString()
                    val kind = reader.readString()
                    val compressionOrdinal = reader.readByte()
                    val compression =
                        PackageCompression.entries.getOrNull(compressionOrdinal)
                            ?: throw BinaryFormatException("unknown package compression $compressionOrdinal")
                    val storedSize = reader.readVarUInt().toInt()
                    val originalSize = reader.readVarUInt().toInt()
                    val hashHex = reader.readString()
                    val dataOffset = reader.readVarUInt().toInt()
                    RawEntry(
                        path,
                        kind,
                        compression,
                        storedSize,
                        originalSize,
                        ContentHash(hashHex, originalSize.toLong()),
                        dataOffset,
                    )
                }
            val dataStart = reader.offset
            val entries =
                rawEntries.map { raw ->
                    val absoluteOffset = dataStart + raw.dataOffset
                    if (raw.dataOffset < 0 ||
                        absoluteOffset + raw.storedSize > envelope.payload.size
                    ) {
                        throw BinaryFormatException("package entry ${raw.path} out of bounds")
                    }
                    PackageEntry(
                        path = raw.path,
                        kind = raw.kind,
                        compression = raw.compression,
                        storedSize = raw.storedSize,
                        originalSize = raw.originalSize,
                        contentHash = raw.hash,
                        dataOffset = absoluteOffset,
                    )
                }
            return AssetPackage(entries, envelope.payload)
        }
    }
}

/** Builds an [AssetPackage]; identical payloads are stored once (dedup by hash). */
public class PackageBuilder {
    private class Pending(
        val path: String,
        val kind: String,
        val data: ByteArray,
        val compression: PackageCompression,
    )

    private val pending: MutableList<Pending> = mutableListOf()

    public fun add(
        path: String,
        kind: String,
        data: ByteArray,
        compression: PackageCompression = PackageCompression.DEFLATE,
    ): PackageBuilder {
        val normalized = AssetId.normalizePath(path)
        require(normalized.isNotEmpty()) { "package path must not be empty" }
        require(pending.none { it.path == normalized }) { "duplicate package path: $normalized" }
        pending.add(Pending(normalized, kind, data.copyOf(), compression))
        return this
    }

    public fun addText(
        path: String,
        kind: String,
        text: String,
    ): PackageBuilder = add(path, kind, text.encodeToByteArray())

    public val entryCount: Int get() = pending.size

    public fun build(): ByteArray {
        val sorted = pending.sortedBy { it.path }
        val storedByHash = mutableMapOf<ContentHash, Pair<ByteArray, PackageCompression>>()
        val prepared =
            sorted.map { entry ->
                val hash = ContentHash.of(entry.data)
                val stored =
                    storedByHash.getOrPut(hash) {
                        val compressed =
                            when (entry.compression) {
                                PackageCompression.STORED -> entry.data
                                PackageCompression.LZ77 -> Lz77.encode(entry.data)
                                PackageCompression.DEFLATE -> Deflate.deflate(entry.data)
                            }
                        if (compressed.size >= entry.data.size &&
                            entry.compression != PackageCompression.STORED
                        ) {
                            entry.data to PackageCompression.STORED
                        } else {
                            compressed to entry.compression
                        }
                    }
                Triple(entry, hash, stored)
            }
        // Deduplication: each unique payload is written once; entries that
        // share a content hash point at the same offset in the data section.
        val uniquePayloads = LinkedHashMap<ContentHash, ByteArray>()
        for ((_, hash, stored) in prepared) {
            uniquePayloads.putIfAbsent(hash, stored.first)
        }
        val offsetByHash = HashMap<ContentHash, Int>()
        var nextOffset = 0
        for ((hash, payload) in uniquePayloads) {
            offsetByHash[hash] = nextOffset
            nextOffset += payload.size
        }
        val writer = BinaryWriter()
        writer.writeVarUInt(prepared.size.toLong())
        for ((entry, hash, stored) in prepared) {
            writer.writeString(entry.path)
            writer.writeString(entry.kind)
            writer.writeByte(stored.second.ordinal)
            writer.writeVarUInt(stored.first.size.toLong())
            writer.writeVarUInt(entry.data.size.toLong())
            writer.writeString(hash.hex)
            writer.writeVarUInt(offsetByHash.getValue(hash).toLong())
        }
        for (payload in uniquePayloads.values) {
            writer.writeBytes(payload)
        }
        return BinaryEnvelope.wrap(
            AssetPackage.MAGIC,
            AssetPackage.VERSION,
            writer.toByteArray(),
        )
    }
}

/** Dependency DAG between assets: topological order, cycle detection, invalidation. */
public class DependencyGraph {
    private val dependencies: MutableMap<String, MutableSet<String>> = mutableMapOf()
    private val dependents: MutableMap<String, MutableSet<String>> = mutableMapOf()

    public val nodeCount: Int get() = dependencies.size

    public fun addNode(node: String) {
        dependencies.getOrPut(node) { mutableSetOf() }
        dependents.getOrPut(node) { mutableSetOf() }
    }

    /** Declares that [node] depends on [dependency] (dependency cooks first). */
    public fun addDependency(
        node: String,
        dependency: String,
    ) {
        addNode(node)
        addNode(dependency)
        dependencies.getValue(node).add(dependency)
        dependents.getValue(dependency).add(node)
    }

    public fun dependenciesOf(node: String): Set<String> = dependencies[node]?.toSet() ?: emptySet()

    public fun dependentsOf(node: String): Set<String> = dependents[node]?.toSet() ?: emptySet()

    public fun nodes(): List<String> = dependencies.keys.sorted()

    /** All transitive dependencies of [node] (excluding itself). */
    public fun transitiveDependencies(node: String): Set<String> {
        val result = mutableSetOf<String>()
        val stack = ArrayDeque<String>()
        stack.addAll(dependenciesOf(node))
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            if (result.add(current)) {
                stack.addAll(dependenciesOf(current))
            }
        }
        return result
    }

    /** Everything that must be recooked when [changed] changes (including itself). */
    public fun invalidationSet(changed: Collection<String>): Set<String> {
        val result = mutableSetOf<String>()
        val stack = ArrayDeque<String>()
        stack.addAll(changed)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            if (result.add(current)) {
                stack.addAll(dependentsOf(current))
            }
        }
        return result
    }

    /** Cook order (dependencies before dependents); null when cyclic. */
    public fun topologicalOrder(): List<String>? {
        val inDegree = mutableMapOf<String, Int>()
        for ((node, deps) in dependencies) {
            inDegree[node] = deps.size
        }
        val queue = ArrayDeque<String>()
        for (node in nodes()) {
            if (inDegree[node] == 0) queue.add(node)
        }
        val result = mutableListOf<String>()
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            result.add(node)
            for (dependent in dependentsOf(node).sorted()) {
                val remaining = inDegree.getValue(dependent) - 1
                inDegree[dependent] = remaining
                if (remaining == 0) queue.add(dependent)
            }
        }
        return if (result.size == dependencies.size) result else null
    }

    /** One cycle as a node list, or null when acyclic. */
    public fun findCycle(): List<String>? {
        val state = mutableMapOf<String, Int>()
        val stack = mutableListOf<String>()

        fun visit(node: String): List<String>? {
            state[node] = 1
            stack.add(node)
            for (dependency in dependenciesOf(node).sorted()) {
                when (state[dependency] ?: 0) {
                    1 -> {
                        val start = stack.indexOf(dependency)
                        return stack.subList(start, stack.size).toList() + dependency
                    }
                    0 -> {
                        val found = visit(dependency)
                        if (found != null) return found
                    }
                }
            }
            stack.removeAt(stack.size - 1)
            state[node] = 2
            return null
        }
        for (node in nodes()) {
            if ((state[node] ?: 0) == 0) {
                val found = visit(node)
                if (found != null) return found
            }
        }
        return null
    }

    public fun removeNode(node: String) {
        for (dependency in dependenciesOf(node)) {
            dependents[dependency]?.remove(node)
        }
        for (dependent in dependentsOf(node)) {
            dependencies[dependent]?.remove(node)
        }
        dependencies.remove(node)
        dependents.remove(node)
    }
}

/** LRU cache with byte-size accounting and hit/miss statistics. */
public class LruCache<K, V>(
    public val maxEntries: Int,
    private val sizeOf: (V) -> Long = { 1L },
    public val maxBytes: Long = Long.MAX_VALUE,
) {
    init {
        require(maxEntries >= 1) { "maxEntries must be >= 1" }
    }

    private val entries: LinkedHashMap<K, V> = LinkedHashMap(16, 0.75f, true)
    public var currentBytes: Long = 0L
        private set
    public var hits: Long = 0L
        private set
    public var misses: Long = 0L
        private set
    public var evictions: Long = 0L
        private set

    public val size: Int get() = entries.size

    public fun get(key: K): V? {
        val value = entries[key]
        if (value == null) misses++ else hits++
        return value
    }

    public fun peek(key: K): V? {
        // LinkedHashMap with accessOrder reorders on get; iterate to avoid touching order.
        for ((entryKey, value) in entries) {
            if (entryKey == key) return value
        }
        return null
    }

    public fun put(
        key: K,
        value: V,
    ): V? {
        val previous = entries.put(key, value)
        if (previous != null) currentBytes -= sizeOf(previous)
        currentBytes += sizeOf(value)
        evictIfNeeded()
        return previous
    }

    public fun getOrPut(
        key: K,
        loader: () -> V,
    ): V {
        val existing = get(key)
        if (existing != null) return existing
        val loaded = loader()
        put(key, loaded)
        return loaded
    }

    public fun remove(key: K): V? {
        val removed = entries.remove(key)
        if (removed != null) currentBytes -= sizeOf(removed)
        return removed
    }

    public fun clear() {
        entries.clear()
        currentBytes = 0L
    }

    public fun keysOldestFirst(): List<K> = entries.keys.toList()

    private fun evictIfNeeded() {
        while (entries.size > maxEntries || currentBytes > maxBytes) {
            val eldest = entries.entries.firstOrNull() ?: break
            entries.remove(eldest.key)
            currentBytes -= sizeOf(eldest.value)
            evictions++
        }
    }
}

/** Reference-counted handle registry: assets unload when the last handle closes. */
public class HandleRegistry<T> {
    private class Slot<T>(
        val value: T,
        var refCount: Int,
    )

    private val slots: MutableMap<String, Slot<T>> = mutableMapOf()
    private var nextId: Long = 0L

    public inner class Handle internal constructor(
        public val id: String,
        public val key: String,
    ) {
        private var closed: Boolean = false

        public val value: T
            get() {
                check(!closed) { "handle $id already closed" }
                return slots[key]?.value
                    ?: throw IllegalStateException("asset $key was unloaded")
            }

        public fun close() {
            if (closed) return
            closed = true
            release(key)
        }
    }

    public val loadedCount: Int get() = slots.size

    public fun acquire(
        key: String,
        loader: () -> T,
    ): Handle {
        val slot = slots.getOrPut(key) { Slot(loader(), 0) }
        slot.refCount++
        nextId++
        return Handle("handle-$nextId", key)
    }

    private fun release(key: String) {
        val slot = slots[key] ?: return
        slot.refCount--
        if (slot.refCount <= 0) {
            slots.remove(key)
        }
    }

    public fun refCount(key: String): Int = slots[key]?.refCount ?: 0

    public fun isLoaded(key: String): Boolean = key in slots

    public fun loadedKeys(): List<String> = slots.keys.sorted()
}

/** Glob matching for asset paths: *, **, ? and [class] patterns. */
public object Glob {
    public fun matches(
        pattern: String,
        path: String,
    ): Boolean {
        val normalizedPattern = pattern.replace('\\', '/')
        val normalizedPath = path.replace('\\', '/')
        return matchHere(normalizedPattern, 0, normalizedPath, 0)
    }

    private fun matchHere(
        pattern: String,
        pIndex: Int,
        path: String,
        sIndex: Int,
    ): Boolean {
        var p = pIndex
        var s = sIndex
        while (p < pattern.length) {
            when (val c = pattern[p]) {
                '*' -> {
                    val doubleStar = p + 1 < pattern.length && pattern[p + 1] == '*'
                    if (doubleStar) {
                        var rest = p + 2
                        if (rest < pattern.length && pattern[rest] == '/') rest++
                        for (skip in s..path.length) {
                            if (matchHere(pattern, rest, path, skip)) return true
                        }
                        return false
                    }
                    for (skip in s..path.length) {
                        if (skip > s && path[skip - 1] == '/') break
                        if (matchHere(pattern, p + 1, path, skip)) return true
                    }
                    return false
                }
                '?' -> {
                    if (s >= path.length || path[s] == '/') return false
                    p++
                    s++
                }
                '[' -> {
                    if (s >= path.length) return false
                    var end = p + 1
                    val negated = end < pattern.length && (pattern[end] == '!' || pattern[end] == '^')
                    if (negated) end++
                    var matched = false
                    var first = true
                    while (end < pattern.length && (pattern[end] != ']' || first)) {
                        first = false
                        if (end + 2 < pattern.length && pattern[end + 1] == '-' && pattern[end + 2] != ']') {
                            if (path[s] in pattern[end]..pattern[end + 2]) matched = true
                            end += 3
                        } else {
                            if (pattern[end] == path[s]) matched = true
                            end++
                        }
                    }
                    if (end >= pattern.length) return false
                    if (matched == negated) return false
                    p = end + 1
                    s++
                }
                else -> {
                    if (s >= path.length || path[s] != c) return false
                    p++
                    s++
                }
            }
        }
        return s == path.length
    }

    public fun filter(
        pattern: String,
        paths: List<String>,
    ): List<String> = paths.filter { matches(pattern, it) }
}

/** Magic-byte sniffing for common asset formats. */
public object FormatSniff {
    public enum class Format {
        PNG,
        JPEG,
        GIF,
        BMP,
        WEBP,
        WAV,
        OGG,
        MP3,
        FLAC,
        ZIP,
        GZIP,
        GLB,
        TTF,
        OTF,
        WOFF,
        WOFF2,
        PDF,
        JSON,
        XML,
        TEXT,
        UNKNOWN,
    }

    public fun sniff(bytes: ByteArray): Format = sniffImage(bytes) ?: sniffAudio(bytes) ?: sniffArchiveOrFont(bytes) ?: sniffText(bytes)

    private fun startsWith(
        bytes: ByteArray,
        vararg expected: Int,
    ): Boolean {
        if (bytes.size < expected.size) return false
        for (i in expected.indices) {
            if ((bytes[i].toInt() and 0xFF) != expected[i]) return false
        }
        return true
    }

    private fun asciiAt(
        bytes: ByteArray,
        offset: Int,
        text: String,
    ): Boolean {
        if (bytes.size < offset + text.length) return false
        for (i in text.indices) {
            if (bytes[offset + i] != text[i].code.toByte()) return false
        }
        return true
    }

    private fun sniffImage(bytes: ByteArray): Format? =
        when {
            startsWith(bytes, 0x89, 0x50, 0x4E, 0x47) -> Format.PNG
            startsWith(bytes, 0xFF, 0xD8, 0xFF) -> Format.JPEG
            asciiAt(bytes, 0, "GIF8") -> Format.GIF
            asciiAt(bytes, 0, "BM") -> Format.BMP
            asciiAt(bytes, 0, "RIFF") && asciiAt(bytes, 8, "WEBP") -> Format.WEBP
            else -> null
        }

    private fun sniffAudio(bytes: ByteArray): Format? =
        when {
            asciiAt(bytes, 0, "RIFF") && asciiAt(bytes, 8, "WAVE") -> Format.WAV
            asciiAt(bytes, 0, "OggS") -> Format.OGG
            asciiAt(bytes, 0, "ID3") || startsWith(bytes, 0xFF, 0xFB) -> Format.MP3
            asciiAt(bytes, 0, "fLaC") -> Format.FLAC
            else -> null
        }

    private fun sniffArchiveOrFont(bytes: ByteArray): Format? =
        when {
            startsWith(bytes, 0x50, 0x4B, 0x03, 0x04) -> Format.ZIP
            startsWith(bytes, 0x1F, 0x8B) -> Format.GZIP
            asciiAt(bytes, 0, "glTF") -> Format.GLB
            startsWith(bytes, 0x00, 0x01, 0x00, 0x00) || asciiAt(bytes, 0, "true") -> Format.TTF
            asciiAt(bytes, 0, "OTTO") -> Format.OTF
            asciiAt(bytes, 0, "wOFF") -> Format.WOFF
            asciiAt(bytes, 0, "wOF2") -> Format.WOFF2
            asciiAt(bytes, 0, "%PDF") -> Format.PDF
            else -> null
        }

    private fun sniffText(bytes: ByteArray): Format {
        val sample = bytes.copyOf(minOf(bytes.size, 512))
        val text =
            try {
                sample.decodeToString(throwOnInvalidSequence = true)
            } catch (e: CharacterCodingException) {
                return Format.UNKNOWN
            }
        val trimmed = text.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        return when {
            trimmed.startsWith("{") || trimmed.startsWith("[") -> Format.JSON
            trimmed.startsWith("<") -> Format.XML
            trimmed.isNotEmpty() && trimmed.all { !it.isISOControl() || it in "\n\r\t" } -> Format.TEXT
            else -> Format.UNKNOWN
        }
    }

    public fun mimeType(format: Format): String =
        when (format) {
            Format.PNG -> "image/png"
            Format.JPEG -> "image/jpeg"
            Format.GIF -> "image/gif"
            Format.BMP -> "image/bmp"
            Format.WEBP -> "image/webp"
            Format.WAV -> "audio/wav"
            Format.OGG -> "audio/ogg"
            Format.MP3 -> "audio/mpeg"
            Format.FLAC -> "audio/flac"
            Format.ZIP -> "application/zip"
            Format.GZIP -> "application/gzip"
            Format.GLB -> "model/gltf-binary"
            Format.TTF -> "font/ttf"
            Format.OTF -> "font/otf"
            Format.WOFF -> "font/woff"
            Format.WOFF2 -> "font/woff2"
            Format.PDF -> "application/pdf"
            Format.JSON -> "application/json"
            Format.XML -> "application/xml"
            Format.TEXT -> "text/plain"
            Format.UNKNOWN -> "application/octet-stream"
        }
}
