package dev.ma3d.gameplay

/**
 * Deterministic replay recording and verification for fixed-step games.
 *
 * A replay is (seed, input per tick, state hash after each tick). Recording
 * folds inputs and hashes into a hash chain, so tampering with any tick
 * invalidates every later link. Verification re-runs the simulation from
 * the seed with the recorded inputs and reports the *first* tick whose
 * state hash diverges, which is the tick a desync bug report needs.
 *
 * Inputs are encoded to word arrays by an [InputCodec]; consecutive equal
 * inputs run-length encode in the text form, so idle stretches cost one
 * line. The text form is stable and diffable, like the save format.
 */

public interface InputCodec<T> {
    public fun encode(input: T): LongArray

    public fun decode(words: LongArray): T
}

/** FNV-1a 64-bit folder for building state hashes from typed fields. */
public class StateHasher(
    seed: Long = OFFSET_BASIS,
) {
    private var hash: Long = seed

    public fun fold(value: Long): StateHasher {
        hash = hash xor value
        hash *= PRIME
        return this
    }

    public fun foldInt(value: Int): StateHasher = fold(value.toLong())

    public fun foldFloat(value: Float): StateHasher = fold(value.toRawBits().toLong() and 0xFFFFFFFFL)

    public fun foldDouble(value: Double): StateHasher = fold(value.toRawBits())

    public fun foldBoolean(value: Boolean): StateHasher = fold(if (value) 1L else 0L)

    public fun foldString(value: String): StateHasher {
        foldInt(value.length)
        for (char in value) fold(char.code.toLong())
        return this
    }

    public fun foldWords(words: LongArray): StateHasher {
        foldInt(words.size)
        for (word in words) fold(word)
        return this
    }

    public fun result(): Long = hash

    public companion object {
        public const val OFFSET_BASIS: Long = -3750763034362895579L
        public const val PRIME: Long = 1099511628211L

        public fun hashOf(vararg values: Long): Long {
            val hasher = StateHasher()
            for (value in values) hasher.fold(value)
            return hasher.result()
        }

        /** Hex form used in reports and replay files (16 chars, zero padded). */
        public fun hex(hash: Long): String = hash.toULong().toString(16).padStart(16, '0')

        public fun parseHex(text: String): Long =
            text.toULongOrNull(16)?.toLong()
                ?: throw IllegalArgumentException("bad hash hex: $text")
    }
}

/** One recorded run: seed, inputs and the state hash after every tick. */
public class ReplayLog<T>(
    public val seed: Long,
    public val inputs: List<T>,
    public val tickHashes: List<Long>,
    public val chainHash: Long,
    private val codec: InputCodec<T>,
) {
    init {
        require(inputs.size == tickHashes.size) {
            "replay inputs (${inputs.size}) and hashes (${tickHashes.size}) must align"
        }
    }

    public val ticks: Int get() = inputs.size

    public val finalHash: Long get() = tickHashes.lastOrNull() ?: chainHash

    public fun inputAt(tick: Int): T = inputs[tick]

    public fun hashAt(tick: Int): Long = tickHashes[tick]

    /**
     * Stable text form:
     * ```
     * MA3D_REPLAY version=1 seed=<seed> ticks=<n> chain=<hex>
     * run <count> <word0>,<word1>,...
     * hashes <hex>,<hex>,...   (chunked, 8 per line)
     * ```
     */
    public fun serialize(): String {
        val builder = StringBuilder()
        builder.append("MA3D_REPLAY version=$VERSION seed=$seed ticks=$ticks ")
        builder.append("chain=").append(StateHasher.hex(chainHash)).append('\n')
        var index = 0
        while (index < inputs.size) {
            val words = codec.encode(inputs[index])
            var run = 1
            while (index + run < inputs.size &&
                codec.encode(inputs[index + run]).contentEquals(words)
            ) {
                run++
            }
            builder.append("run ").append(run).append(' ')
            builder.append(words.joinToString(","))
            builder.append('\n')
            index += run
        }
        var hashIndex = 0
        while (hashIndex < tickHashes.size) {
            val chunk = tickHashes.subList(hashIndex, minOf(hashIndex + 8, tickHashes.size))
            builder.append("hashes ")
            builder.append(chunk.joinToString(",") { StateHasher.hex(it) })
            builder.append('\n')
            hashIndex += chunk.size
        }
        return builder.toString()
    }

    public companion object {
        public const val VERSION: Int = 1

        public fun <T> parse(
            text: String,
            codec: InputCodec<T>,
        ): ReplayLog<T> {
            val lines = text.trim().lines().filter { it.isNotBlank() }
            require(lines.isNotEmpty()) { "empty replay" }
            val header = lines.first()
            require(header.startsWith("MA3D_REPLAY ")) { "not a Ma3d replay file" }
            val fields =
                header.removePrefix("MA3D_REPLAY ").split(" ").associate { part ->
                    val eq = part.indexOf('=')
                    require(eq > 0) { "bad replay header field: $part" }
                    part.substring(0, eq) to part.substring(eq + 1)
                }
            val version =
                fields["version"]?.toIntOrNull()
                    ?: throw IllegalArgumentException("replay header missing version")
            require(version == VERSION) { "unsupported replay version $version" }
            val seed =
                fields["seed"]?.toLongOrNull()
                    ?: throw IllegalArgumentException("replay header missing seed")
            val ticks =
                fields["ticks"]?.toIntOrNull()
                    ?: throw IllegalArgumentException("replay header missing ticks")
            val chain =
                StateHasher.parseHex(
                    fields["chain"] ?: throw IllegalArgumentException("replay header missing chain"),
                )
            val inputs = mutableListOf<T>()
            val hashes = mutableListOf<Long>()
            for (line in lines.drop(1)) {
                when {
                    line.startsWith("run ") -> {
                        val parts = line.split(" ")
                        require(parts.size == 3) { "bad replay run line: $line" }
                        val count =
                            parts[1].toIntOrNull()
                                ?: throw IllegalArgumentException("bad run count: $line")
                        require(count > 0) { "run count must be positive: $line" }
                        val words =
                            if (parts[2].isEmpty()) {
                                LongArray(0)
                            } else {
                                parts[2].split(",").map { it.toLong() }.toLongArray()
                            }
                        val input = codec.decode(words)
                        repeat(count) { inputs.add(input) }
                    }
                    line.startsWith("hashes ") -> {
                        val body = line.removePrefix("hashes ")
                        if (body.isNotEmpty()) {
                            for (part in body.split(",")) hashes.add(StateHasher.parseHex(part))
                        }
                    }
                    else -> throw IllegalArgumentException("unknown replay line: $line")
                }
            }
            require(inputs.size == ticks) {
                "replay declares $ticks ticks but carries ${inputs.size} inputs"
            }
            require(hashes.size == ticks) {
                "replay declares $ticks ticks but carries ${hashes.size} hashes"
            }
            val log = ReplayLog(seed, inputs, hashes, chain, codec)
            require(log.recomputeChain(codec) == chain) {
                "replay chain hash mismatch (corrupt or tampered)"
            }
            return log
        }
    }

    /** Recomputes the hash chain from seed, inputs and tick hashes. */
    public fun recomputeChain(codec: InputCodec<T>): Long {
        var chain = StateHasher.hashOf(seed, ticks.toLong())
        for (tick in inputs.indices) {
            chain =
                StateHasher(chain)
                    .foldInt(tick)
                    .foldWords(codec.encode(inputs[tick]))
                    .fold(tickHashes[tick])
                    .result()
        }
        return chain
    }
}

/** Records a live run tick by tick; [finish] seals it into a [ReplayLog]. */
public class ReplayRecorder<T>(
    public val seed: Long,
    private val codec: InputCodec<T>,
) {
    private val inputs: MutableList<T> = mutableListOf()
    private val hashes: MutableList<Long> = mutableListOf()
    private var chain: Long = 0L

    public val ticksRecorded: Int get() = inputs.size

    /** Records [input] for the next tick and the state hash after it ran. */
    public fun record(
        input: T,
        stateHashAfterTick: Long,
    ) {
        val tick = inputs.size
        if (tick == 0) {
            // Chain seed depends on total ticks only at seal time; the
            // running chain folds tick/input/hash, and finish() re-seeds.
            chain = StateHasher.OFFSET_BASIS
        }
        chain =
            StateHasher(chain)
                .foldInt(tick)
                .foldWords(codec.encode(input))
                .fold(stateHashAfterTick)
                .result()
        inputs.add(input)
        hashes.add(stateHashAfterTick)
    }

    public fun finish(): ReplayLog<T> {
        val log = ReplayLog(seed, inputs.toList(), hashes.toList(), 0L, codec)
        return ReplayLog(seed, log.inputs, log.tickHashes, log.recomputeChain(codec), codec)
    }

    public fun reset() {
        inputs.clear()
        hashes.clear()
        chain = 0L
    }
}

public sealed interface ReplayVerdict {
    public data class Verified(
        public val ticks: Int,
        public val finalHash: Long,
    ) : ReplayVerdict

    public data class Diverged(
        public val firstDivergentTick: Int,
        public val expectedHash: Long,
        public val actualHash: Long,
    ) : ReplayVerdict
}

public object ReplayVerifier {
    /**
     * Re-runs [replay] through [step] (tick, input) -> state hash after the
     * tick, stopping at the first divergence. The caller constructs the
     * simulation from `replay.seed` before calling.
     */
    public fun <T> verify(
        replay: ReplayLog<T>,
        step: (tick: Int, input: T) -> Long,
    ): ReplayVerdict {
        for (tick in 0 until replay.ticks) {
            val actual = step(tick, replay.inputAt(tick))
            val expected = replay.hashAt(tick)
            if (actual != expected) {
                return ReplayVerdict.Diverged(tick, expected, actual)
            }
        }
        return ReplayVerdict.Verified(replay.ticks, replay.finalHash)
    }

    /**
     * First tick where two logs disagree on input or hash, or null when one
     * is a prefix of the other. For comparing two peers' recordings.
     */
    public fun <T> firstDivergence(
        a: ReplayLog<T>,
        b: ReplayLog<T>,
        codec: InputCodec<T>,
    ): Int? {
        val shared = minOf(a.ticks, b.ticks)
        for (tick in 0 until shared) {
            if (a.hashAt(tick) != b.hashAt(tick)) return tick
            if (!codec.encode(a.inputAt(tick)).contentEquals(codec.encode(b.inputAt(tick)))) {
                return tick
            }
        }
        return null
    }
}
