package dev.ma3d.content

import dev.ma3d.assets.BinaryFormatException

/**
 * Deterministic fuzzing for importers. Every importer in this module parses
 * untrusted files, so the contract is: malformed input produces an
 * [ImportException] (or a documented [IllegalArgumentException] from a
 * `require`), never an index crash, an infinite loop or a huge allocation.
 *
 * The harness mutates seed corpora with a seeded PRNG (bit flips, truncations,
 * chunk swaps, length-field corruption, splicing), classifies outcomes and
 * minimizes any input that escapes the contract with delta debugging. Runs
 * are reproducible from the seed alone, so a failure found in CI replays
 * locally byte-for-byte.
 */
public class FuzzRandom(
    seed: Long,
) {
    private var state: Long = if (seed == 0L) 0x9E3779B97F4A7C15uL.toLong() else seed

    public fun nextLong(): Long {
        // SplitMix64: small, fast, good enough for mutation choices.
        state += 0x9E3779B97F4A7C15uL.toLong()
        var z = state
        z = (z xor (z ushr 30)) * 0xBF58476D1CE4E5B9uL.toLong()
        z = (z xor (z ushr 27)) * 0x94D049BB133111EBuL.toLong()
        return z xor (z ushr 31)
    }

    public fun nextInt(bound: Int): Int {
        require(bound > 0) { "bound must be positive" }
        return ((nextLong() ushr 1) % bound).toInt()
    }

    public fun nextByte(): Byte = (nextLong() and 0xFF).toByte()

    public fun chance(probability: Double): Boolean = (nextLong() ushr 11).toDouble() / 9007199254740992.0 < probability

    public fun <T> pick(items: List<T>): T = items[nextInt(items.size)]
}

public enum class FuzzOutcome {
    /** Importer accepted the input. */
    ACCEPTED,

    /** Importer rejected it through the documented error channel. */
    REJECTED_CLEANLY,

    /** Importer crashed outside the contract: a bug to fix. */
    CRASHED,
}

public data class FuzzFinding(
    public val importer: String,
    public val seed: Long,
    public val iteration: Int,
    public val outcome: FuzzOutcome,
    public val errorClass: String?,
    public val errorMessage: String?,
    public val inputSize: Int,
)

public class FuzzReport(
    public val importer: String,
    public val iterations: Int,
    public val accepted: Int,
    public val rejectedCleanly: Int,
    public val crashes: List<FuzzFinding>,
    public val minimizedCrashes: List<ByteArray>,
) {
    public val clean: Boolean get() = crashes.isEmpty()

    public fun summary(): String =
        "$importer: $iterations iterations, $accepted accepted, " +
            "$rejectedCleanly rejected cleanly, ${crashes.size} crashes"
}

public object ImporterFuzzer {
    /**
     * Runs [importer] over mutated copies of [seeds]. The importer signals a
     * clean rejection by throwing [ImportException] or
     * [IllegalArgumentException]; anything else is a crash. [maxInputSize]
     * caps mutated inputs so a length-field mutation cannot turn the fuzz
     * run itself into an allocation test.
     */
    public fun fuzz(
        name: String,
        seeds: List<ByteArray>,
        iterations: Int = 500,
        seed: Long = 0x4D413344L,
        maxInputSize: Int = 1 shl 20,
        importer: (ByteArray) -> Unit,
    ): FuzzReport {
        require(seeds.isNotEmpty()) { "fuzzing needs at least one seed input" }
        require(iterations > 0) { "iterations must be positive" }
        val random = FuzzRandom(seed)
        var accepted = 0
        var rejected = 0
        val crashes = mutableListOf<FuzzFinding>()
        val minimized = mutableListOf<ByteArray>()
        for (iteration in 0 until iterations) {
            val base = seeds[random.nextInt(seeds.size)]
            val mutated = mutate(base, seeds, random, maxInputSize)
            val finding = runOnce(name, seed, iteration, mutated, importer)
            when (finding.outcome) {
                FuzzOutcome.ACCEPTED -> accepted++
                FuzzOutcome.REJECTED_CLEANLY -> rejected++
                FuzzOutcome.CRASHED -> {
                    crashes.add(finding)
                    if (minimized.size < 4) {
                        minimized.add(
                            minimize(mutated) { candidate ->
                                runOnce(name, seed, iteration, candidate, importer).outcome == FuzzOutcome.CRASHED
                            },
                        )
                    }
                }
            }
        }
        return FuzzReport(name, iterations, accepted, rejected, crashes, minimized)
    }

    public fun runOnce(
        name: String,
        seed: Long,
        iteration: Int,
        input: ByteArray,
        importer: (ByteArray) -> Unit,
    ): FuzzFinding =
        try {
            importer(input.copyOf())
            FuzzFinding(name, seed, iteration, FuzzOutcome.ACCEPTED, null, null, input.size)
        } catch (error: ImportException) {
            FuzzFinding(name, seed, iteration, FuzzOutcome.REJECTED_CLEANLY, error.javaClass.simpleName, error.message, input.size)
        } catch (error: JsonParseException) {
            FuzzFinding(name, seed, iteration, FuzzOutcome.REJECTED_CLEANLY, error.javaClass.simpleName, error.message, input.size)
        } catch (error: BinaryFormatException) {
            FuzzFinding(name, seed, iteration, FuzzOutcome.REJECTED_CLEANLY, error.javaClass.simpleName, error.message, input.size)
        } catch (error: IllegalArgumentException) {
            FuzzFinding(name, seed, iteration, FuzzOutcome.REJECTED_CLEANLY, error.javaClass.simpleName, error.message, input.size)
        } catch (error: Throwable) {
            // OutOfMemoryError and friends are crashes too, but rethrow the
            // truly fatal ones so the test JVM does not limp on corrupted.
            if (error is VirtualMachineError && error !is OutOfMemoryError) throw error
            FuzzFinding(name, seed, iteration, FuzzOutcome.CRASHED, error.javaClass.name, error.message, input.size)
        }

    /** One mutation step; several strategies compose per call. */
    public fun mutate(
        base: ByteArray,
        corpus: List<ByteArray>,
        random: FuzzRandom,
        maxInputSize: Int = 1 shl 20,
    ): ByteArray {
        var data = base.copyOf()
        val steps = 1 + random.nextInt(6)
        repeat(steps) {
            if (data.isEmpty()) {
                data = byteArrayOf(random.nextByte())
                return@repeat
            }
            data =
                when (random.nextInt(10)) {
                    0 -> flipBits(data, random)
                    1 -> truncate(data, random)
                    2 -> insertBytes(data, random, maxInputSize)
                    3 -> deleteRange(data, random)
                    4 -> overwriteRange(data, random)
                    5 -> corruptLengthField(data, random)
                    6 -> splice(data, corpus, random, maxInputSize)
                    7 -> repeatChunk(data, random, maxInputSize)
                    8 -> swapChunks(data, random)
                    else -> arithmetic(data, random)
                }
        }
        return if (data.size > maxInputSize) data.copyOf(maxInputSize) else data
    }

    private fun flipBits(
        data: ByteArray,
        random: FuzzRandom,
    ): ByteArray {
        val out = data.copyOf()
        repeat(1 + random.nextInt(8)) {
            val index = random.nextInt(out.size)
            out[index] = (out[index].toInt() xor (1 shl random.nextInt(8))).toByte()
        }
        return out
    }

    private fun truncate(
        data: ByteArray,
        random: FuzzRandom,
    ): ByteArray = data.copyOf(random.nextInt(data.size + 1))

    private fun insertBytes(
        data: ByteArray,
        random: FuzzRandom,
        maxInputSize: Int,
    ): ByteArray {
        val count = minOf(1 + random.nextInt(32), maxInputSize - data.size)
        if (count <= 0) return data
        val at = random.nextInt(data.size + 1)
        val out = ByteArray(data.size + count)
        data.copyInto(out, 0, 0, at)
        for (i in 0 until count) out[at + i] = random.nextByte()
        data.copyInto(out, at + count, at)
        return out
    }

    private fun deleteRange(
        data: ByteArray,
        random: FuzzRandom,
    ): ByteArray {
        if (data.size <= 1) return data
        val at = random.nextInt(data.size)
        val count = minOf(1 + random.nextInt(32), data.size - at)
        return data.copyOfRange(0, at) + data.copyOfRange(at + count, data.size)
    }

    private fun overwriteRange(
        data: ByteArray,
        random: FuzzRandom,
    ): ByteArray {
        val out = data.copyOf()
        val at = random.nextInt(out.size)
        val count = minOf(1 + random.nextInt(16), out.size - at)
        val pattern = random.nextByte()
        for (i in 0 until count) {
            out[at + i] = if (random.chance(0.5)) pattern else random.nextByte()
        }
        return out
    }

    /** Writes boundary values into aligned 2/4-byte fields: 0, -1, 2^31-1... */
    private fun corruptLengthField(
        data: ByteArray,
        random: FuzzRandom,
    ): ByteArray {
        val out = data.copyOf()
        val interesting = intArrayOf(0, 1, -1, Int.MAX_VALUE, Int.MIN_VALUE, 0x7FFFFFFF, 65535, 65536, -65536)
        val value = interesting[random.nextInt(interesting.size)]
        if (out.size >= 4 && random.chance(0.7)) {
            val at = random.nextInt(out.size - 3)
            for (i in 0 until 4) out[at + i] = (value ushr (i * 8)).toByte()
        } else if (out.size >= 2) {
            val at = random.nextInt(out.size - 1)
            out[at] = value.toByte()
            out[at + 1] = (value ushr 8).toByte()
        }
        return out
    }

    private fun splice(
        data: ByteArray,
        corpus: List<ByteArray>,
        random: FuzzRandom,
        maxInputSize: Int,
    ): ByteArray {
        val donor = corpus[random.nextInt(corpus.size)]
        if (donor.isEmpty()) return data
        val donorStart = random.nextInt(donor.size)
        val donorLength = minOf(1 + random.nextInt(64), donor.size - donorStart)
        val at = random.nextInt(data.size + 1)
        val out =
            data.copyOfRange(0, at) + donor.copyOfRange(donorStart, donorStart + donorLength) +
                data.copyOfRange(at, data.size)
        return if (out.size > maxInputSize) out.copyOf(maxInputSize) else out
    }

    private fun repeatChunk(
        data: ByteArray,
        random: FuzzRandom,
        maxInputSize: Int,
    ): ByteArray {
        val at = random.nextInt(data.size)
        val length = minOf(1 + random.nextInt(64), data.size - at)
        val chunk = data.copyOfRange(at, at + length)
        var out = data
        repeat(1 + random.nextInt(4)) {
            if (out.size + chunk.size > maxInputSize) return out
            val insertAt = random.nextInt(out.size + 1)
            out = out.copyOfRange(0, insertAt) + chunk + out.copyOfRange(insertAt, out.size)
        }
        return out
    }

    private fun swapChunks(
        data: ByteArray,
        random: FuzzRandom,
    ): ByteArray {
        if (data.size < 4) return data
        val out = data.copyOf()
        val length = 1 + random.nextInt(minOf(32, data.size / 2))
        val first = random.nextInt(data.size - length)
        val second = random.nextInt(data.size - length)
        val temp = out.copyOfRange(first, first + length)
        out.copyInto(out, first, second, second + length)
        temp.copyInto(out, second)
        return out
    }

    private fun arithmetic(
        data: ByteArray,
        random: FuzzRandom,
    ): ByteArray {
        val out = data.copyOf()
        repeat(1 + random.nextInt(4)) {
            val index = random.nextInt(out.size)
            val delta = random.nextInt(35) - 17
            out[index] = (out[index].toInt() + delta).toByte()
        }
        return out
    }

    /**
     * Delta-debugging minimization: removes chunks while [stillCrashes]
     * holds, then zeroes bytes. Bounded work so CI stays fast.
     */
    public fun minimize(
        input: ByteArray,
        stillCrashes: (ByteArray) -> Boolean,
    ): ByteArray {
        var current = input.copyOf()
        if (!stillCrashes(current)) return current
        var chunkSize = maxOf(1, current.size / 2)
        var guard = 0
        while (chunkSize >= 1 && guard < 200) {
            var removedAny = false
            var index = 0
            while (index < current.size && guard < 200) {
                guard++
                val end = minOf(current.size, index + chunkSize)
                val candidate = current.copyOfRange(0, index) + current.copyOfRange(end, current.size)
                if (candidate.isNotEmpty() && stillCrashes(candidate)) {
                    current = candidate
                    removedAny = true
                } else {
                    index = end
                }
            }
            if (!removedAny) chunkSize /= 2
        }
        for (i in current.indices) {
            if (current[i].toInt() == 0) continue
            val candidate = current.copyOf()
            candidate[i] = 0
            if (stillCrashes(candidate)) current = candidate
        }
        return current
    }
}

/**
 * Ready-made seed corpora and importer bindings for the formats this module
 * owns, so tests and the `ma3d fuzz` toolchain command share one definition.
 */
public object ImporterFuzzTargets {
    public fun pngSeed(): ByteArray {
        val texture = TextureData(8, 8, ByteArray(8 * 8 * 4) { (it * 37 % 256).toByte() })
        return PngCodec.encode(texture)
    }

    public fun ktx2Seed(): ByteArray {
        val texture = TextureData(16, 16, ByteArray(16 * 16 * 4) { (it * 13 % 256).toByte() })
        return Ktx2Codec.writeTexture(texture, supercompression = Ktx2Supercompression.ZLIB)
    }

    public fun exrSeed(): ByteArray {
        val channel = FloatArray(16 * 16) { it / 256f }
        return ExrCodec.write(16, 16, mapOf("R" to channel, "G" to channel, "B" to channel))
    }

    public fun oggSeed(): ByteArray {
        val identification = ByteArray(30)
        identification[0] = 1
        "vorbis".encodeToByteArray().copyInto(identification, 1)
        identification[11] = 2
        val rate = 44100
        for (i in 0 until 4) identification[12 + i] = (rate ushr (i * 8)).toByte()
        identification[28] = 0xB8.toByte() // block sizes 256 / 2048
        identification[29] = 1
        val comment = ByteArray(7 + 4 + 4 + 1)
        comment[0] = 3
        "vorbis".encodeToByteArray().copyInto(comment, 1)
        comment[comment.size - 1] = 1
        return OggContainer.writeStream(7, listOf(identification, comment, ByteArray(64) { it.toByte() }))
    }

    public fun gltfSeed(): ByteArray {
        val json =
            """{"asset":{"version":"2.0"},"nodes":[{"name":"root","children":[1]},""" +
                """{"name":"joint","translation":[0,1,0]}],"scenes":[{"nodes":[0]}]}"""
        return json.encodeToByteArray()
    }

    /** All targets: name to (seeds, importer). */
    public fun all(): Map<String, Pair<List<ByteArray>, (ByteArray) -> Unit>> =
        linkedMapOf(
            "png" to (listOf(pngSeed()) to { bytes: ByteArray -> PngCodec.decode(bytes) }),
            "ktx2" to (listOf(ktx2Seed()) to { bytes: ByteArray -> Ktx2Codec.read(bytes) }),
            "exr" to (listOf(exrSeed()) to { bytes: ByteArray -> ExrCodec.read(bytes) }),
            "ogg" to (listOf(oggSeed()) to { bytes: ByteArray -> OggContainer.parseStreams(bytes) }),
            "vorbis-headers" to (listOf(oggSeed()) to { bytes: ByteArray -> VorbisHeaders.parse(bytes) }),
            "gltf-rig" to (listOf(gltfSeed()) to { bytes: ByteArray -> GltfRigLoader.load(bytes.decodeToString()) }),
        )
}
