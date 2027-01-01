package dev.ma3d.net

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Voice chat codec: IMA ADPCM at 4 bits per sample with packet-loss
 * concealment and voice-activity detection.
 *
 * ADPCM is deliberately chosen over a complex transform codec: it is
 * royalty-free, trivially deterministic, has zero algorithmic delay beyond
 * one frame, and its state is two integers, so a lost packet resynchronises
 * from the next frame header. At 16 kHz mono it costs 8 KB/s per speaker,
 * which a relay can forward for a full squad without transcoding.
 */
public object ImaAdpcm {
    private val stepTable: IntArray =
        intArrayOf(
            7,
            8,
            9,
            10,
            11,
            12,
            13,
            14,
            16,
            17,
            19,
            21,
            23,
            25,
            28,
            31,
            34,
            37,
            41,
            45,
            50,
            55,
            60,
            66,
            73,
            80,
            88,
            97,
            107,
            118,
            130,
            143,
            157,
            173,
            190,
            209,
            230,
            253,
            279,
            307,
            337,
            371,
            408,
            449,
            494,
            544,
            598,
            658,
            724,
            796,
            876,
            963,
            1060,
            1166,
            1282,
            1411,
            1552,
            1707,
            1878,
            2066,
            2272,
            2499,
            2749,
            3024,
            3327,
            3660,
            4026,
            4428,
            4871,
            5358,
            5894,
            6484,
            7132,
            7845,
            8630,
            9493,
            10442,
            11487,
            12635,
            13899,
            15289,
            16818,
            18500,
            20350,
            22385,
            24623,
            27086,
            29794,
            32767,
        )
    private val indexTable: IntArray = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)

    /** Encoder/decoder state; travels in each frame header for resync. */
    public data class State(
        public val predictor: Int,
        public val stepIndex: Int,
    ) {
        init {
            require(predictor in -32768..32767) { "predictor out of int16 range" }
            require(stepIndex in 0..88) { "stepIndex out of range" }
        }
    }

    /** Encodes 16-bit PCM samples into packed 4-bit codes (low nibble first). */
    public class Encoder(
        initial: State = State(0, 0),
    ) {
        public var state: State = initial
            private set

        public fun encode(samples: ShortArray): ByteArray {
            val out = ByteArray((samples.size + 1) / 2)
            var predictor = state.predictor
            var stepIndex = state.stepIndex
            for (i in samples.indices) {
                val step = stepTable[stepIndex]
                val difference = samples[i].toInt() - predictor
                var code = 0
                var magnitude = difference
                if (magnitude < 0) {
                    code = 8
                    magnitude = -magnitude
                }
                var reconstructed = step / 8
                if (magnitude >= step) {
                    code = code or 4
                    magnitude -= step
                    reconstructed += step
                }
                if (magnitude >= step / 2) {
                    code = code or 2
                    magnitude -= step / 2
                    reconstructed += step / 2
                }
                if (magnitude >= step / 4) {
                    code = code or 1
                    reconstructed += step / 4
                }
                predictor = if (code and 8 != 0) predictor - reconstructed else predictor + reconstructed
                predictor = predictor.coerceIn(-32768, 32767)
                stepIndex = (stepIndex + indexTable[code and 7]).coerceIn(0, 88)
                if (i % 2 == 0) {
                    out[i / 2] = code.toByte()
                } else {
                    out[i / 2] = (out[i / 2].toInt() or (code shl 4)).toByte()
                }
            }
            state = State(predictor, stepIndex)
            return out
        }

        public fun reset(state: State = State(0, 0)) {
            this.state = state
        }
    }

    /** Decodes packed 4-bit codes back to 16-bit PCM. */
    public class Decoder(
        initial: State = State(0, 0),
    ) {
        public var state: State = initial
            private set

        public fun decode(
            data: ByteArray,
            sampleCount: Int,
        ): ShortArray {
            require(sampleCount <= data.size * 2) { "not enough coded data for $sampleCount samples" }
            val out = ShortArray(sampleCount)
            var predictor = state.predictor
            var stepIndex = state.stepIndex
            for (i in 0 until sampleCount) {
                val packed = data[i / 2].toInt()
                val code = if (i % 2 == 0) packed and 0x0F else (packed ushr 4) and 0x0F
                val step = stepTable[stepIndex]
                var reconstructed = step / 8
                if (code and 4 != 0) reconstructed += step
                if (code and 2 != 0) reconstructed += step / 2
                if (code and 1 != 0) reconstructed += step / 4
                predictor = if (code and 8 != 0) predictor - reconstructed else predictor + reconstructed
                predictor = predictor.coerceIn(-32768, 32767)
                stepIndex = (stepIndex + indexTable[code and 7]).coerceIn(0, 88)
                out[i] = predictor.toShort()
            }
            state = State(predictor, stepIndex)
            return out
        }

        public fun reset(state: State = State(0, 0)) {
            this.state = state
        }
    }
}

/**
 * Voice frame format: 2-byte predictor, 1-byte step index, 1-byte flags and
 * sample count, then ADPCM payload. Self-synchronising, so loss of one frame
 * costs exactly one frame of audio.
 */
public object VoiceFrame {
    public const val HEADER_BYTES: Int = 5
    public const val FLAG_SILENCE: Int = 1

    public data class Frame(
        public val state: ImaAdpcm.State,
        public val sampleCount: Int,
        public val payload: ByteArray,
        public val silence: Boolean,
    ) {
        override fun equals(other: Any?): Boolean =
            other is Frame &&
                state == other.state &&
                sampleCount == other.sampleCount &&
                payload.contentEquals(other.payload) &&
                silence == other.silence

        override fun hashCode(): Int {
            var result = state.hashCode()
            result = 31 * result + sampleCount
            result = 31 * result + payload.contentHashCode()
            result = 31 * result + silence.hashCode()
            return result
        }
    }

    public fun pack(frame: Frame): ByteArray {
        val out = ByteArray(HEADER_BYTES + frame.payload.size)
        out[0] = (frame.state.predictor and 0xFF).toByte()
        out[1] = ((frame.state.predictor ushr 8) and 0xFF).toByte()
        out[2] = frame.state.stepIndex.toByte()
        out[3] = if (frame.silence) FLAG_SILENCE.toByte() else 0
        out[4] = (frame.sampleCount and 0xFF).toByte()
        frame.payload.copyInto(out, HEADER_BYTES)
        return out
    }

    public fun unpack(data: ByteArray): Frame? {
        if (data.size < HEADER_BYTES) return null
        val predictor = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        val signedPredictor = if (predictor >= 32768) predictor - 65536 else predictor
        val stepIndex = data[2].toInt() and 0xFF
        if (stepIndex > 88) return null
        val sampleCount = data[4].toInt() and 0xFF
        val payload = data.copyOfRange(HEADER_BYTES, data.size)
        if (payload.size * 2 < sampleCount) return null
        return Frame(
            state = ImaAdpcm.State(signedPredictor, stepIndex),
            sampleCount = sampleCount,
            payload = payload,
            silence = data[3].toInt() and FLAG_SILENCE != 0,
        )
    }
}

/**
 * Streaming voice sender: frames PCM into ADPCM packets, suppressing silence
 * (with a hangover so word endings are not clipped) to save relay bandwidth.
 */
public class VoiceSender(
    public val frameSamples: Int = 160,
    private val silenceThresholdDb: Double = -45.0,
    private val hangoverFrames: Int = 5,
) {
    private val encoder: ImaAdpcm.Encoder = ImaAdpcm.Encoder()
    private var pending: ShortArray = ShortArray(0)
    private var hangover: Int = 0

    public var framesSent: Long = 0L
        private set
    public var framesSuppressed: Long = 0L
        private set

    init {
        require(frameSamples in 1..255) { "frameSamples must fit the frame header" }
    }

    /** Feeds PCM; returns zero or more packets ready to transmit. */
    public fun push(samples: ShortArray): List<ByteArray> {
        pending += samples
        val packets = ArrayList<ByteArray>()
        while (pending.size >= frameSamples) {
            val frame = pending.copyOfRange(0, frameSamples)
            pending = pending.copyOfRange(frameSamples, pending.size)
            val level = VoiceActivity.levelDb(frame)
            val active = level >= silenceThresholdDb
            if (active) hangover = hangoverFrames
            if (!active && hangover == 0) {
                framesSuppressed++
                // Keep the encoder state warm so speech onset is not distorted.
                encoder.encode(frame)
                continue
            }
            if (!active) hangover--
            val stateBefore = encoder.state
            val payload = encoder.encode(frame)
            packets.add(
                VoiceFrame.pack(
                    VoiceFrame.Frame(stateBefore, frameSamples, payload, silence = !active),
                ),
            )
            framesSent++
        }
        return packets
    }

    public fun reset() {
        encoder.reset()
        pending = ShortArray(0)
        hangover = 0
    }
}

/**
 * Streaming voice receiver with packet-loss concealment: a missing frame is
 * synthesised by pitch-period repetition of the recent signal with a decay,
 * which sounds far better than silence or a repeated click.
 */
public class VoiceReceiver(
    public val frameSamples: Int = 160,
) {
    private val decoder: ImaAdpcm.Decoder = ImaAdpcm.Decoder()
    private var history: ShortArray = ShortArray(0)
    private var consecutiveLosses: Int = 0

    public var framesDecoded: Long = 0L
        private set
    public var framesConcealed: Long = 0L
        private set

    /** Decodes one packet; returns PCM of [frameSamples] samples. */
    public fun receive(packet: ByteArray): ShortArray {
        val frame = VoiceFrame.unpack(packet)
        if (frame == null) return conceal()
        decoder.reset(frame.state)
        val samples = decoder.decode(frame.payload, frame.sampleCount)
        consecutiveLosses = 0
        framesDecoded++
        remember(samples)
        return samples
    }

    /** Synthesises one frame of concealment audio for a lost packet. */
    public fun conceal(): ShortArray {
        consecutiveLosses++
        framesConcealed++
        val out = ShortArray(frameSamples)
        if (history.isEmpty()) return out
        val period = estimatePitchPeriod(history)
        val decay = max(0.0, 1.0 - 0.15 * consecutiveLosses)
        val source = if (period in 1..history.size) history.copyOfRange(history.size - period, history.size) else history
        for (i in out.indices) {
            val sample = source[i % source.size].toDouble()
            val fade = 1.0 - 0.3 * (i.toDouble() / frameSamples)
            out[i] = (sample * decay * fade).toInt().coerceIn(-32768, 32767).toShort()
        }
        remember(out)
        return out
    }

    private fun remember(samples: ShortArray) {
        history = (history + samples).takeLast(MAX_HISTORY_SAMPLES).toShortArray()
    }

    private fun List<Short>.toShortArray(): ShortArray = ShortArray(size) { this[it] }

    /**
     * Pitch period by normalised autocorrelation over the plausible voice
     * range at 16 kHz (80–400 Hz). Returns 0 when no periodicity is found.
     */
    public fun estimatePitchPeriod(samples: ShortArray): Int {
        val minPeriod = 40
        val maxPeriod = min(200, samples.size / 2)
        if (maxPeriod <= minPeriod) return 0
        var energy = 0.0
        for (sample in samples) energy += sample.toDouble() * sample
        if (energy == 0.0) return 0
        var bestPeriod = 0
        var bestCorrelation = 0.3
        for (period in minPeriod..maxPeriod) {
            var correlation = 0.0
            var normaliser = 0.0
            for (i in 0 until samples.size - period) {
                correlation += samples[i].toDouble() * samples[i + period]
                normaliser += samples[i].toDouble() * samples[i]
            }
            if (normaliser == 0.0) continue
            val normalised = correlation / normaliser
            if (normalised > bestCorrelation) {
                bestCorrelation = normalised
                bestPeriod = period
            }
        }
        return bestPeriod
    }

    public fun reset() {
        decoder.reset()
        history = ShortArray(0)
        consecutiveLosses = 0
    }

    private companion object {
        const val MAX_HISTORY_SAMPLES: Int = 960
    }
}

/** Voice activity detection and level metering for push-to-talk indicators. */
public object VoiceActivity {
    /** RMS level in dBFS; silence returns -infinity clamped to -120. */
    public fun levelDb(samples: ShortArray): Double {
        if (samples.isEmpty()) return -120.0
        var sumSquares = 0.0
        for (sample in samples) {
            val normalised = sample.toDouble() / 32768.0
            sumSquares += normalised * normalised
        }
        val rms = sqrt(sumSquares / samples.size)
        if (rms <= 0.0) return -120.0
        return max(-120.0, 20.0 * log10(rms))
    }

    /** Peak level in dBFS. */
    public fun peakDb(samples: ShortArray): Double {
        var peak = 0
        for (sample in samples) peak = max(peak, abs(sample.toInt()))
        if (peak == 0) return -120.0
        return 20.0 * log10(peak / 32768.0)
    }

    /** Zero-crossing rate, a cheap fricative/noise discriminator. */
    public fun zeroCrossingRate(samples: ShortArray): Double {
        if (samples.size < 2) return 0.0
        var crossings = 0
        for (i in 1 until samples.size) {
            if ((samples[i] >= 0) != (samples[i - 1] >= 0)) crossings++
        }
        return crossings.toDouble() / (samples.size - 1)
    }

    /**
     * Adaptive noise-floor VAD: tracks the quietest recent level and declares
     * speech when the frame rises [marginDb] above it. Adapts to microphone
     * gain instead of demanding a fixed threshold.
     */
    public class AdaptiveVad(
        private val marginDb: Double = 12.0,
        private val adaptationRate: Double = 0.02,
    ) {
        public var noiseFloorDb: Double = -70.0
            private set
        public var speaking: Boolean = false
            private set

        public fun process(samples: ShortArray): Boolean {
            val level = levelDb(samples)
            speaking = level > noiseFloorDb + marginDb
            if (!speaking) {
                noiseFloorDb += (level - noiseFloorDb) * adaptationRate
                noiseFloorDb = noiseFloorDb.coerceIn(-100.0, -20.0)
            }
            return speaking
        }

        public fun reset() {
            noiseFloorDb = -70.0
            speaking = false
        }
    }
}
