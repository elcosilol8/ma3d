package dev.ma3d.content

import dev.ma3d.assets.Zstd
import dev.ma3d.assets.ZstdException

// Coverage-guided, structure-aware fuzzing on top of [ImporterFuzzer].
//
// The base fuzzer mutates blindly; this layer keeps a corpus: an input
// joins the corpus when it reaches a new (outcome, error-signature)
// pair or a new feature bucket (size class, byte-diversity class,
// magic-prefix class), so later mutations start from inputs that
// already got deep into a parser. Structure-aware mutators target the
// fields parsers trust most — chunk/section sizes, counts, offsets,
// dimensions — with interesting values (0, 1, -1, 2^k±1, huge) instead
// of random bytes, which is where importer crashes actually live.
//
// Everything is deterministic for a given seed: same seed, same
// corpus evolution, same findings. Crashes are minimized with the
// existing delta-debugging minimizer.

/** Feature signature of one fuzz input, for corpus novelty. */
public data class FuzzFeatures(
    public val outcome: FuzzOutcome,
    public val errorSignature: String?,
    public val sizeClass: Int,
    public val diversityClass: Int,
) {
    public companion object {
        public fun of(
            input: ByteArray,
            finding: FuzzFinding,
        ): FuzzFeatures {
            val distinct = BooleanArray(256)
            for (byte in input) distinct[byte.toInt() and 0xFF] = true
            val diversity = distinct.count { it }
            return FuzzFeatures(
                outcome = finding.outcome,
                errorSignature = finding.errorMessage?.let { normalize(it) },
                sizeClass =
                    when {
                        input.isEmpty() -> 0
                        input.size < 16 -> 1
                        input.size < 64 -> 2
                        input.size < 256 -> 3
                        input.size < 1024 -> 4
                        input.size < 8192 -> 5
                        else -> 6
                    },
                diversityClass = diversity / 32,
            )
        }

        /** Strips numbers so "chunk 3 overruns" and "chunk 9 overruns" match. */
        public fun normalize(message: String): String = message.replace(Regex("-?\\d+"), "#").take(80)
    }
}

/** Report of a corpus-guided fuzz run. */
public class CorpusFuzzReport(
    public val importer: String,
    public val iterations: Int,
    public val accepted: Int,
    public val rejectedCleanly: Int,
    public val crashes: List<FuzzFinding>,
    public val minimizedCrashes: List<ByteArray>,
    public val corpusSize: Int,
    public val distinctErrors: Int,
) {
    public val clean: Boolean get() = crashes.isEmpty()

    public fun summary(): String =
        "fuzz $importer: $iterations iterations, $accepted accepted, " +
            "$rejectedCleanly rejected cleanly, ${crashes.size} crashes, " +
            "corpus $corpusSize, $distinctErrors distinct errors"
}

public object CorpusFuzzer {
    private val INTERESTING_U8: IntArray = intArrayOf(0, 1, 2, 0x7F, 0x80, 0xFF)
    private val INTERESTING_U16: IntArray =
        intArrayOf(0, 1, 2, 255, 256, 4095, 4096, 32767, 32768, 65535)
    private val INTERESTING_U32: IntArray =
        intArrayOf(0, 1, 2, 255, 256, 65535, 65536, 1 shl 20, 1 shl 30, -1, Int.MAX_VALUE)

    /**
     * Corpus-guided fuzzing of [importer] from [seeds]. Inputs that
     * reach a new feature signature join the corpus (capped at
     * [maxCorpus], oldest non-seed entries evicted first).
     */
    public fun fuzz(
        name: String,
        seeds: List<ByteArray>,
        iterations: Int = 1000,
        seed: Long = 0x4D413344L,
        maxInputSize: Int = 1 shl 20,
        maxCorpus: Int = 64,
        importer: (ByteArray) -> Unit,
    ): CorpusFuzzReport {
        require(seeds.isNotEmpty()) { "fuzzing needs at least one seed input" }
        require(iterations > 0) { "iterations must be positive" }
        require(maxCorpus >= seeds.size) { "maxCorpus must hold the seeds" }
        val random = FuzzRandom(seed)
        val corpus = seeds.map { it.copyOf() }.toMutableList()
        val seenFeatures = HashSet<FuzzFeatures>()
        val errorSignatures = HashSet<String>()
        var accepted = 0
        var rejected = 0
        val crashes = mutableListOf<FuzzFinding>()
        val minimized = mutableListOf<ByteArray>()
        for (iteration in 0 until iterations) {
            // Bias toward newer corpus entries: they got deeper.
            val baseIndex =
                if (corpus.size > seeds.size && random.chance(0.7)) {
                    seeds.size + random.nextInt(corpus.size - seeds.size)
                } else {
                    random.nextInt(corpus.size)
                }
            val base = corpus[baseIndex]
            val mutated =
                if (random.chance(0.55)) {
                    structureMutate(base, random, maxInputSize)
                } else {
                    ImporterFuzzer.mutate(base, corpus, random, maxInputSize)
                }
            val finding = ImporterFuzzer.runOnce(name, seed, iteration, mutated, importer)
            when (finding.outcome) {
                FuzzOutcome.ACCEPTED -> accepted++
                FuzzOutcome.REJECTED_CLEANLY -> rejected++
                FuzzOutcome.CRASHED -> {
                    crashes += finding
                    if (minimized.size < 4) {
                        minimized +=
                            ImporterFuzzer.minimize(mutated) { candidate ->
                                ImporterFuzzer.runOnce(name, seed, iteration, candidate, importer).outcome ==
                                    FuzzOutcome.CRASHED
                            }
                    }
                }
            }
            finding.errorMessage?.let { errorSignatures += FuzzFeatures.normalize(it) }
            val features = FuzzFeatures.of(mutated, finding)
            if (features !in seenFeatures) {
                seenFeatures += features
                if (corpus.size >= maxCorpus && corpus.size > seeds.size) {
                    corpus.removeAt(seeds.size)
                }
                if (corpus.size < maxCorpus) {
                    corpus += mutated.copyOf()
                }
            }
        }
        return CorpusFuzzReport(
            importer = name,
            iterations = iterations,
            accepted = accepted,
            rejectedCleanly = rejected,
            crashes = crashes,
            minimizedCrashes = minimized,
            corpusSize = corpus.size,
            distinctErrors = errorSignatures.size,
        )
    }

    /**
     * Structure-aware mutation: overwrites aligned u8/u16/u32 fields
     * with interesting values, splices a chunk from another offset,
     * duplicates or drops a section, or flips a count-like byte.
     */
    public fun structureMutate(
        base: ByteArray,
        random: FuzzRandom,
        maxInputSize: Int = 1 shl 20,
    ): ByteArray {
        if (base.isEmpty()) return byteArrayOf(random.nextByte())
        var data = base.copyOf()
        val steps = 1 + random.nextInt(4)
        repeat(steps) {
            data =
                when (random.nextInt(7)) {
                    0 -> overwriteField(data, random, width = 1)
                    1 -> overwriteField(data, random, width = 2)
                    2 -> overwriteField(data, random, width = 4)
                    3 -> spliceSection(data, random, maxInputSize)
                    4 -> duplicateSection(data, random, maxInputSize)
                    5 -> dropSection(data, random)
                    else -> tweakByte(data, random)
                }
            if (data.size > maxInputSize) {
                data = data.copyOf(maxInputSize)
            }
            if (data.isEmpty()) {
                data = byteArrayOf(random.nextByte())
            }
        }
        return data
    }

    private fun overwriteField(
        data: ByteArray,
        random: FuzzRandom,
        width: Int,
    ): ByteArray {
        if (data.size < width) return data
        val out = data.copyOf()
        // Bias toward the first 256 bytes: headers live there.
        val limit = minOf(data.size - width, 256)
        val offset = if (limit > 0 && random.chance(0.8)) random.nextInt(limit + 1) else random.nextInt(data.size - width + 1)
        val value =
            when (width) {
                1 -> INTERESTING_U8[random.nextInt(INTERESTING_U8.size)]
                2 -> INTERESTING_U16[random.nextInt(INTERESTING_U16.size)]
                else -> INTERESTING_U32[random.nextInt(INTERESTING_U32.size)]
            }
        val bigEndian = random.chance(0.3)
        for (i in 0 until width) {
            val shift = if (bigEndian) (width - 1 - i) * 8 else i * 8
            out[offset + i] = (value ushr shift).toByte()
        }
        return out
    }

    private fun spliceSection(
        data: ByteArray,
        random: FuzzRandom,
        maxInputSize: Int,
    ): ByteArray {
        if (data.size < 8) return data
        val sourceStart = random.nextInt(data.size)
        val length = minOf(1 + random.nextInt(64), data.size - sourceStart)
        val target = random.nextInt(data.size)
        val section = data.copyOfRange(sourceStart, sourceStart + length)
        val out = data.copyOfRange(0, target) + section + data.copyOfRange(target, data.size)
        return if (out.size > maxInputSize) out.copyOf(maxInputSize) else out
    }

    private fun duplicateSection(
        data: ByteArray,
        random: FuzzRandom,
        maxInputSize: Int,
    ): ByteArray {
        if (data.size < 4) return data
        val start = random.nextInt(data.size)
        val length = minOf(1 + random.nextInt(128), data.size - start)
        val times = 2 + random.nextInt(4)
        val section = data.copyOfRange(start, start + length)
        var out = data.copyOfRange(0, start)
        repeat(times) { out += section }
        out += data.copyOfRange(start + length, data.size)
        return if (out.size > maxInputSize) out.copyOf(maxInputSize) else out
    }

    private fun dropSection(
        data: ByteArray,
        random: FuzzRandom,
    ): ByteArray {
        if (data.size < 4) return data
        val start = random.nextInt(data.size)
        val length = minOf(1 + random.nextInt(128), data.size - start)
        return data.copyOfRange(0, start) + data.copyOfRange(start + length, data.size)
    }

    private fun tweakByte(
        data: ByteArray,
        random: FuzzRandom,
    ): ByteArray {
        val out = data.copyOf()
        val offset = random.nextInt(out.size)
        out[offset] =
            when (random.nextInt(4)) {
                0 -> (out[offset].toInt() + 1).toByte()
                1 -> (out[offset].toInt() - 1).toByte()
                2 -> (out[offset].toInt() xor (1 shl random.nextInt(8))).toByte()
                else -> INTERESTING_U8[random.nextInt(INTERESTING_U8.size)].toByte()
            }
        return out
    }
}

/**
 * Wave-7 fuzz targets: the new decoders (EXR tiled/PIZ, Vorbis full
 * decode, ETC2/EAC blocks, Zstd frames) with seeds built by the
 * matching encoders, so mutations start from valid deep inputs.
 */
public object Wave7FuzzTargets {
    public fun exrTiledSeed(): ByteArray {
        val channel = FloatArray(32 * 32) { (it % 97) / 97f }
        val image =
            ExrImage(
                width = 32,
                height = 32,
                channels =
                    listOf(
                        ExrChannel("B", ExrPixelType.HALF),
                        ExrChannel("G", ExrPixelType.HALF),
                        ExrChannel("R", ExrPixelType.HALF),
                    ),
                channelData = mapOf("R" to channel, "G" to channel, "B" to channel),
                compression = ExrCompression.ZIP,
                attributes = emptyMap(),
            )
        return ExrTiledCodec.writeTiled(
            image,
            ExrTileDescription(16, 16, ExrTileMode.MIPMAP_LEVELS),
        )
    }

    public fun exrPizSeed(): ByteArray {
        val channel = FloatArray(32 * 32) { ((it * 7) % 251) / 251f }
        val image =
            ExrImage(
                width = 32,
                height = 32,
                channels =
                    listOf(
                        ExrChannel("B", ExrPixelType.HALF),
                        ExrChannel("G", ExrPixelType.HALF),
                        ExrChannel("R", ExrPixelType.HALF),
                    ),
                channelData = mapOf("R" to channel, "G" to channel, "B" to channel),
                compression = ExrCompression.PIZ,
                attributes = emptyMap(),
            )
        return ExrTiledCodec.writeScanlinePiz(image)
    }

    public fun etc2Seed(): ByteArray {
        val texture = TextureData(16, 16, ByteArray(16 * 16 * 4) { (it * 29 % 256).toByte() })
        return Etc2Codec.encode(texture, Etc2Format.RGBA8).data
    }

    public fun zstdSeed(): ByteArray = Zstd.compress(ByteArray(4096) { (it % 13).toByte() })

    /** All wave-7 targets: name to (seeds, importer). */
    public fun all(): Map<String, Pair<List<ByteArray>, (ByteArray) -> Unit>> =
        linkedMapOf(
            "exr-tiled" to
                (listOf(exrTiledSeed()) to { bytes: ByteArray -> ExrTiledCodec.readAny(bytes) }),
            "exr-piz" to
                (listOf(exrPizSeed()) to { bytes: ByteArray -> ExrTiledCodec.readAny(bytes) }),
            "vorbis-decode" to
                (listOf(ImporterFuzzTargets.oggSeed()) to { bytes: ByteArray -> VorbisDecoder.decodeFile(bytes) }),
            "etc2-blocks" to
                (
                    listOf(etc2Seed()) to
                        { bytes: ByteArray ->
                            val blocks = maxOf(1, bytes.size / Etc2Format.RGBA8.blockBytes)
                            val side = maxOf(4, kotlin.math.sqrt(blocks.toDouble()).toInt() * 4)
                            val size = Etc2Format.RGBA8.byteSize(side, side)
                            if (bytes.size >= size) {
                                Etc2Codec.decode(Etc2Texture(Etc2Format.RGBA8, side, side, bytes.copyOf(size)))
                            }
                        }
                ),
            "zstd" to
                (
                    listOf(zstdSeed()) to
                        { bytes: ByteArray ->
                            try {
                                Zstd.decompress(bytes)
                            } catch (error: ZstdException) {
                                throw ImportException("zstd: ${error.message}")
                            }
                        }
                ),
        )
}
