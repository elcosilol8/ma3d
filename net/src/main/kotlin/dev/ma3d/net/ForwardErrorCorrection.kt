package dev.ma3d.net

/*
 * Forward error correction and congestion control for UDP game traffic.
 *
 * [ReedSolomon] is a systematic erasure code over GF(256): k data shards plus
 * m parity shards, any k of which reconstruct the original. Snapshot and
 * voice traffic can then survive loss without a retransmit round trip, which
 * matters more than the parity bandwidth on high-latency links.
 *
 * [CongestionController] combines a Jacobson/Karels RTT estimator with a
 * CUBIC-style window and a pacing budget, sized for the small, frequent
 * packets games send rather than bulk transfer.
 */

/** Galois field GF(2^8) arithmetic with the AES polynomial x^8+x^4+x^3+x+1. */
public object GaloisField256 {
    private val expTable: IntArray = IntArray(512)
    private val logTable: IntArray = IntArray(256)

    init {
        var value = 1
        for (i in 0 until 255) {
            expTable[i] = value
            logTable[value] = i
            value = value shl 1
            if (value and 0x100 != 0) value = value xor 0x11D
        }
        for (i in 255 until 512) expTable[i] = expTable[i - 255]
    }

    public fun multiply(
        a: Int,
        b: Int,
    ): Int {
        if (a == 0 || b == 0) return 0
        return expTable[logTable[a and 0xFF] + logTable[b and 0xFF]]
    }

    public fun divide(
        a: Int,
        b: Int,
    ): Int {
        require(b != 0) { "division by zero in GF(256)" }
        if (a == 0) return 0
        return expTable[(logTable[a and 0xFF] - logTable[b and 0xFF] + 255) % 255]
    }

    public fun power(
        a: Int,
        exponent: Int,
    ): Int {
        if (exponent == 0) return 1
        if (a == 0) return 0
        return expTable[(logTable[a and 0xFF] * exponent) % 255]
    }

    public fun inverse(a: Int): Int {
        require(a != 0) { "zero has no inverse in GF(256)" }
        return expTable[255 - logTable[a and 0xFF]]
    }

    /** Polynomial evaluation at [x] with coefficients in ascending order. */
    public fun evaluatePolynomial(
        coefficients: IntArray,
        x: Int,
    ): Int {
        var result = 0
        for (i in coefficients.indices.reversed()) {
            result = multiply(result, x) xor (coefficients[i] and 0xFF)
        }
        return result
    }
}

/**
 * Systematic Reed-Solomon erasure code. Encoding builds a Vandermonde matrix
 * made systematic by inversion, so data shards pass through unchanged and only
 * parity shards are computed. Decoding inverts the submatrix of surviving
 * rows; any [dataShards] of the total suffice.
 */
public class ReedSolomon(
    public val dataShards: Int,
    public val parityShards: Int,
) {
    public val totalShards: Int get() = dataShards + parityShards

    private val encodeMatrix: Array<IntArray>

    init {
        require(dataShards >= 1) { "dataShards must be positive" }
        require(parityShards >= 1) { "parityShards must be positive" }
        require(dataShards + parityShards <= 256) { "total shards must not exceed 256" }
        val vandermonde =
            Array(totalShards) { row ->
                IntArray(dataShards) { column -> GaloisField256.power(row, column) }
            }
        val topInverse = invertMatrix(Array(dataShards) { vandermonde[it].copyOf() })
        encodeMatrix =
            Array(totalShards) { row ->
                IntArray(dataShards) { column ->
                    var sum = 0
                    for (k in 0 until dataShards) {
                        sum = sum xor GaloisField256.multiply(vandermonde[row][k], topInverse[k][column])
                    }
                    sum
                }
            }
    }

    /**
     * Computes parity shards for [data] (exactly [dataShards] equal-length
     * shards). Returns only the [parityShards] parity shards.
     */
    public fun encodeParity(data: Array<ByteArray>): Array<ByteArray> {
        require(data.size == dataShards) { "expected $dataShards data shards" }
        val shardSize = data[0].size
        require(data.all { it.size == shardSize }) { "shards must share a length" }
        val parity = Array(parityShards) { ByteArray(shardSize) }
        for (parityIndex in 0 until parityShards) {
            val row = encodeMatrix[dataShards + parityIndex]
            val output = parity[parityIndex]
            for (column in 0 until dataShards) {
                val coefficient = row[column]
                if (coefficient == 0) continue
                val input = data[column]
                if (coefficient == 1) {
                    for (i in 0 until shardSize) output[i] = (output[i].toInt() xor input[i].toInt()).toByte()
                } else {
                    for (i in 0 until shardSize) {
                        output[i] =
                            (output[i].toInt() xor GaloisField256.multiply(coefficient, input[i].toInt() and 0xFF)).toByte()
                    }
                }
            }
        }
        return parity
    }

    /**
     * Reconstructs the data shards from a sparse set of received shards.
     * [received] maps shard index (0 until [totalShards]) to its bytes;
     * returns null when fewer than [dataShards] shards are present.
     */
    public fun decode(received: Map<Int, ByteArray>): Array<ByteArray>? {
        val present = received.keys.filter { it in 0 until totalShards }.sorted()
        if (present.size < dataShards) return null
        val chosen = present.take(dataShards)
        val shardSize = received.getValue(chosen[0]).size
        require(chosen.all { received.getValue(it).size == shardSize }) { "shards must share a length" }
        if (chosen.indices.all { chosen[it] == it }) {
            return Array(dataShards) { received.getValue(it).copyOf() }
        }
        val subMatrix = Array(dataShards) { row -> encodeMatrix[chosen[row]].copyOf() }
        val inverse = invertMatrix(subMatrix)
        val data = Array(dataShards) { ByteArray(shardSize) }
        for (row in 0 until dataShards) {
            val output = data[row]
            for (column in 0 until dataShards) {
                val coefficient = inverse[row][column]
                if (coefficient == 0) continue
                val input = received.getValue(chosen[column])
                if (coefficient == 1) {
                    for (i in 0 until shardSize) output[i] = (output[i].toInt() xor input[i].toInt()).toByte()
                } else {
                    for (i in 0 until shardSize) {
                        output[i] =
                            (output[i].toInt() xor GaloisField256.multiply(coefficient, input[i].toInt() and 0xFF)).toByte()
                    }
                }
            }
        }
        return data
    }

    /** Verifies that parity shards match the data (detects corruption, not just loss). */
    public fun verify(
        data: Array<ByteArray>,
        parity: Array<ByteArray>,
    ): Boolean {
        if (parity.size != parityShards) return false
        val expected = encodeParity(data)
        return expected.indices.all { expected[it].contentEquals(parity[it]) }
    }

    private fun invertMatrix(matrix: Array<IntArray>): Array<IntArray> {
        val size = matrix.size
        val augmented =
            Array(size) { row ->
                IntArray(size * 2) { column ->
                    when {
                        column < size -> matrix[row][column]
                        column - size == row -> 1
                        else -> 0
                    }
                }
            }
        for (column in 0 until size) {
            var pivot = -1
            for (row in column until size) {
                if (augmented[row][column] != 0) {
                    pivot = row
                    break
                }
            }
            require(pivot >= 0) { "singular matrix over GF(256)" }
            if (pivot != column) {
                val temp = augmented[column]
                augmented[column] = augmented[pivot]
                augmented[pivot] = temp
            }
            val pivotValue = augmented[column][column]
            if (pivotValue != 1) {
                val inverse = GaloisField256.inverse(pivotValue)
                for (k in 0 until size * 2) {
                    augmented[column][k] = GaloisField256.multiply(augmented[column][k], inverse)
                }
            }
            for (row in 0 until size) {
                if (row == column) continue
                val factor = augmented[row][column]
                if (factor == 0) continue
                for (k in 0 until size * 2) {
                    augmented[row][k] =
                        augmented[row][k] xor GaloisField256.multiply(factor, augmented[column][k])
                }
            }
        }
        return Array(size) { row -> augmented[row].copyOfRange(size, size * 2) }
    }
}

/**
 * Splits a payload into FEC shards with a length header, and reassembles it
 * from any sufficient subset. Shard 0..k-1 carry data, k..k+m-1 parity; the
 * receiver needs only the shard index, which the transport header provides.
 */
public class FecPacketizer(
    dataShards: Int,
    parityShards: Int,
) {
    private val codec: ReedSolomon = ReedSolomon(dataShards, parityShards)

    public val totalShards: Int get() = codec.totalShards
    public val dataShardCount: Int get() = codec.dataShards

    /** Encodes [payload] into [totalShards] equal-length shards. */
    public fun packetize(payload: ByteArray): Array<ByteArray> {
        val headerSize = 4
        val shardSize = maxOf(1, (payload.size + headerSize + codec.dataShards - 1) / codec.dataShards)
        val data = Array(codec.dataShards) { ByteArray(shardSize) }
        val framed = ByteArray(codec.dataShards * shardSize)
        for (i in 0 until headerSize) framed[i] = ((payload.size ushr (i * 8)) and 0xFF).toByte()
        payload.copyInto(framed, headerSize)
        for (shard in 0 until codec.dataShards) {
            framed.copyInto(data[shard], 0, shard * shardSize, (shard + 1) * shardSize)
        }
        val parity = codec.encodeParity(data)
        return data + parity
    }

    /** Reassembles the payload from received shards, or null when insufficient. */
    public fun reassemble(received: Map<Int, ByteArray>): ByteArray? {
        val data = codec.decode(received) ?: return null
        val shardSize = data[0].size
        val framed = ByteArray(codec.dataShards * shardSize)
        for (shard in data.indices) data[shard].copyInto(framed, shard * shardSize)
        var length = 0
        for (i in 0 until 4) length = length or ((framed[i].toInt() and 0xFF) shl (i * 8))
        if (length < 0 || length > framed.size - 4) return null
        return framed.copyOfRange(4, 4 + length)
    }
}

/** Jacobson/Karels RTT estimator with Karn's rule handled by the caller. */
public class RttEstimator(
    initialRttMillis: Double = 100.0,
) {
    public var smoothedRttMillis: Double = initialRttMillis
        private set
    public var rttVariationMillis: Double = initialRttMillis / 2.0
        private set
    public var minRttMillis: Double = Double.POSITIVE_INFINITY
        private set
    public var sampleCount: Long = 0L
        private set

    /** Feeds one unambiguous RTT sample (never from a retransmitted packet). */
    public fun sample(rttMillis: Double) {
        require(rttMillis >= 0.0) { "RTT must not be negative" }
        if (sampleCount == 0L) {
            smoothedRttMillis = rttMillis
            rttVariationMillis = rttMillis / 2.0
        } else {
            val error = kotlin.math.abs(smoothedRttMillis - rttMillis)
            rttVariationMillis = 0.75 * rttVariationMillis + 0.25 * error
            smoothedRttMillis = 0.875 * smoothedRttMillis + 0.125 * rttMillis
        }
        minRttMillis = minOf(minRttMillis, rttMillis)
        sampleCount++
    }

    /** Retransmission timeout: SRTT + 4 * RTTVAR, clamped to sane bounds. */
    public fun retransmissionTimeoutMillis(): Double = (smoothedRttMillis + 4.0 * rttVariationMillis).coerceIn(20.0, 10_000.0)

    /** One-way delay estimate above the observed minimum (queueing delay). */
    public fun queueingDelayMillis(): Double = if (minRttMillis.isFinite()) maxOf(0.0, smoothedRttMillis - minRttMillis) else 0.0
}

/**
 * Window-based congestion controller with CUBIC growth and loss response,
 * plus a pacing rate derived from window and RTT. The sender asks
 * [canSend] before transmitting and reports outcomes via [onAck]/[onLoss];
 * all times are caller-supplied milliseconds so behaviour is testable and
 * replayable.
 */
public class CongestionController(
    initialWindowBytes: Double = 12_000.0,
    private val maxWindowBytes: Double = 4_000_000.0,
) {
    public val rtt: RttEstimator = RttEstimator()

    public var congestionWindowBytes: Double = initialWindowBytes
        private set
    public var bytesInFlight: Long = 0L
        private set
    public var slowStartThresholdBytes: Double = Double.POSITIVE_INFINITY
        private set
    public var lossEvents: Long = 0L
        private set

    private var windowAtLoss: Double = initialWindowBytes
    private var lossEpochMillis: Long = 0L
    private var lastLossMillis: Long = -1_000_000L

    public val inSlowStart: Boolean get() = congestionWindowBytes < slowStartThresholdBytes

    public fun canSend(packetBytes: Int): Boolean = bytesInFlight + packetBytes <= congestionWindowBytes

    /** Pacing rate in bytes per second implied by the current window and RTT. */
    public fun pacingRateBytesPerSecond(): Double {
        val rttSeconds = maxOf(rtt.smoothedRttMillis, 1.0) / 1000.0
        return congestionWindowBytes / rttSeconds * 1.25
    }

    public fun onSend(packetBytes: Int) {
        bytesInFlight += packetBytes
    }

    /**
     * Acknowledgement of [ackedBytes] with an RTT sample. Window growth is
     * exponential in slow start and CUBIC afterwards.
     */
    public fun onAck(
        ackedBytes: Int,
        rttSampleMillis: Double?,
        nowMillis: Long,
    ) {
        bytesInFlight = maxOf(0L, bytesInFlight - ackedBytes)
        if (rttSampleMillis != null) rtt.sample(rttSampleMillis)
        if (inSlowStart) {
            congestionWindowBytes += ackedBytes
        } else {
            val elapsedSeconds = maxOf(0L, nowMillis - lossEpochMillis) / 1000.0
            val cubicTarget = cubicWindow(elapsedSeconds)
            val increase =
                if (cubicTarget > congestionWindowBytes) {
                    (cubicTarget - congestionWindowBytes) / congestionWindowBytes * ackedBytes
                } else {
                    ackedBytes * 0.1 * 1200.0 / congestionWindowBytes
                }
            congestionWindowBytes += increase
        }
        congestionWindowBytes = minOf(congestionWindowBytes, maxWindowBytes)
    }

    /**
     * Loss signal. Multiple losses inside one RTT collapse into a single
     * window reduction, as in TCP; returns true when the window was cut.
     */
    public fun onLoss(nowMillis: Long): Boolean {
        if (nowMillis - lastLossMillis < rtt.smoothedRttMillis) return false
        lastLossMillis = nowMillis
        lossEpochMillis = nowMillis
        lossEvents++
        windowAtLoss = congestionWindowBytes
        slowStartThresholdBytes = maxOf(congestionWindowBytes * BETA, MIN_WINDOW_BYTES)
        congestionWindowBytes = slowStartThresholdBytes
        return true
    }

    /** Timeout: the harshest signal, window resets to the minimum. */
    public fun onTimeout(nowMillis: Long) {
        lossEvents++
        lastLossMillis = nowMillis
        lossEpochMillis = nowMillis
        windowAtLoss = congestionWindowBytes
        slowStartThresholdBytes = maxOf(congestionWindowBytes / 2.0, MIN_WINDOW_BYTES)
        congestionWindowBytes = MIN_WINDOW_BYTES
        bytesInFlight = 0L
    }

    private fun cubicWindow(elapsedSeconds: Double): Double {
        val k = kotlin.math.cbrt(windowAtLoss * (1.0 - BETA) / CUBIC_C)
        val offset = elapsedSeconds - k
        return CUBIC_C * offset * offset * offset + windowAtLoss
    }

    private companion object {
        const val BETA: Double = 0.7
        const val CUBIC_C: Double = 0.4
        const val MIN_WINDOW_BYTES: Double = 2400.0
    }
}

/**
 * Adaptive jitter buffer for voice and snapshot playback: packets arrive with
 * sequence numbers and sender timestamps, the buffer estimates jitter and
 * holds packets just long enough to smooth it, dropping late arrivals instead
 * of stalling playback.
 */
public class AdaptiveJitterBuffer<T>(
    private val targetDelayMillis: Double = 60.0,
    private val maxDelayMillis: Double = 300.0,
) {
    private data class Entry<T>(
        val sequence: Long,
        val senderTimestampMillis: Long,
        val arrivalMillis: Long,
        val payload: T,
    )

    private val entries: MutableMap<Long, Entry<T>> = sortedMapOf()
    private var jitterEstimateMillis: Double = 0.0
    private var lastTransitMillis: Double? = null
    private var nextPlayoutSequence: Long? = null

    public var receivedCount: Long = 0L
        private set
    public var droppedLateCount: Long = 0L
        private set
    public var playedCount: Long = 0L
        private set

    public val bufferedCount: Int get() = entries.size

    /** Current playout delay: target plus a jitter margin, clamped. */
    public fun currentDelayMillis(): Double = (targetDelayMillis + 2.0 * jitterEstimateMillis).coerceIn(targetDelayMillis, maxDelayMillis)

    public fun jitterMillis(): Double = jitterEstimateMillis

    /** Offers a packet; returns false when it is already too late to play. */
    public fun offer(
        sequence: Long,
        senderTimestampMillis: Long,
        arrivalMillis: Long,
        payload: T,
    ): Boolean {
        val next = nextPlayoutSequence
        if (next != null && sequence < next) {
            droppedLateCount++
            return false
        }
        val transit = (arrivalMillis - senderTimestampMillis).toDouble()
        val previous = lastTransitMillis
        if (previous != null) {
            val deviation = kotlin.math.abs(transit - previous)
            jitterEstimateMillis += (deviation - jitterEstimateMillis) / 16.0
        }
        lastTransitMillis = transit
        entries[sequence] = Entry(sequence, senderTimestampMillis, arrivalMillis, payload)
        receivedCount++
        return true
    }

    /**
     * Returns payloads whose playout time has arrived by [nowMillis], in
     * sequence order. A gap older than the current delay is skipped (the
     * missing packet is declared lost) so playback never stalls forever.
     */
    public fun poll(nowMillis: Long): List<T> {
        if (entries.isEmpty()) return emptyList()
        if (nextPlayoutSequence == null) {
            nextPlayoutSequence = entries.keys.min()
        }
        val out = ArrayList<T>()
        while (true) {
            val sequence = nextPlayoutSequence ?: break
            val entry = entries[sequence]
            if (entry == null) {
                val oldest = entries.values.minByOrNull { it.sequence } ?: break
                if (nowMillis - oldest.arrivalMillis > currentDelayMillis()) {
                    nextPlayoutSequence = oldest.sequence
                    continue
                }
                break
            }
            if (nowMillis - entry.arrivalMillis < currentDelayMillis() && out.isEmpty()) break
            entries.remove(sequence)
            out.add(entry.payload)
            playedCount++
            nextPlayoutSequence = sequence + 1
        }
        return out
    }

    public fun reset() {
        entries.clear()
        nextPlayoutSequence = null
        lastTransitMillis = null
        jitterEstimateMillis = 0.0
    }
}
