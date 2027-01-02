package dev.ma3d.content

/**
 * FLAC (Free Lossless Audio Codec) decoder for cooked-audio sources.
 *
 * Implemented from the format specification: STREAMINFO and the other
 * metadata blocks (Vorbis comment, picture, seek table, cue sheet are
 * parsed into summaries), frame headers with CRC-8, constant /
 * verbatim / fixed / LPC subframes, Rice-coded residuals with
 * partitions and escape partitions, wasted-bits handling, the three
 * interchannel decorrelation modes (left+side, right+side, mid+side),
 * and frame CRC-16 verification.
 *
 * Interop: verified sample-exact against ffmpeg-encoded FLAC files
 * (stereo sine pair with interchannel decorrelation, mono sine, both
 * 16-bit) in Wave8AudioTest, which embeds the reference files and the
 * SHA-256 of ffmpeg's decoded PCM. Lossless means exact: any sample
 * difference is a bug, and the test would catch it.
 *
 * Honest limits: Ogg-FLAC framing is not unwrapped (native FLAC only),
 * and MD5 of the unencoded audio in STREAMINFO is reported but not
 * verified (the cooker has no MD5; frame CRC-16s are verified, which
 * covers stream corruption).
 *
 * Decoded FLAC audio: interleaved signed samples at native depth. */
public class FlacAudio(
    public val sampleRate: Int,
    public val channels: Int,
    public val bitsPerSample: Int,
    public val samples: IntArray,
    public val metadata: FlacMetadata,
) {
    public val frameCount: Int get() = if (channels == 0) 0 else samples.size / channels

    /** Float PCM normalized to [-1, 1] by the native bit depth. */
    public fun toPcmAudio(): PcmAudio {
        val scale = 1.0f / (1 shl (bitsPerSample - 1)).toFloat()
        return PcmAudio(sampleRate, channels, FloatArray(samples.size) { samples[it] * scale })
    }

    /** 16-bit PCM bytes, little-endian, for hashing or WAV wrapping. */
    public fun toS16Le(): ByteArray {
        val shift = bitsPerSample - 16
        val out = ByteArray(samples.size * 2)
        for ((index, sample) in samples.withIndex()) {
            val value =
                when {
                    shift > 0 -> sample shr shift
                    shift < 0 -> sample shl -shift
                    else -> sample
                }.coerceIn(-32768, 32767)
            out[index * 2] = value.toByte()
            out[index * 2 + 1] = (value shr 8).toByte()
        }
        return out
    }
}

/** STREAMINFO plus parsed metadata-block summaries. */
@Suppress("LongParameterList") // STREAMINFO record: one field per spec word
public class FlacMetadata(
    public val minBlockSize: Int,
    public val maxBlockSize: Int,
    public val minFrameSize: Int,
    public val maxFrameSize: Int,
    public val sampleRate: Int,
    public val channels: Int,
    public val bitsPerSample: Int,
    public val totalSamples: Long,
    public val md5: ByteArray,
    public val blocks: List<FlacMetadataBlock>,
    public val vendor: String?,
    public val comments: List<String>,
    public val picture: FlacPicture?,
)

public data class FlacMetadataBlock(
    public val type: Int,
    public val length: Int,
    public val isLast: Boolean,
) {
    public val typeName: String
        get() =
            when (type) {
                0 -> "STREAMINFO"
                1 -> "PADDING"
                2 -> "APPLICATION"
                3 -> "SEEKTABLE"
                4 -> "VORBIS_COMMENT"
                5 -> "CUESHEET"
                6 -> "PICTURE"
                else -> "RESERVED_$type"
            }
}

public class FlacPicture(
    public val pictureType: Int,
    public val mimeType: String,
    public val description: String,
    public val width: Int,
    public val height: Int,
    public val colorDepth: Int,
    public val indexedColors: Int,
    public val data: ByteArray,
)

public object FlacDecoder {
    /** True when [bytes] starts with the native FLAC marker. */
    public fun isFlac(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 'f'.code.toByte() &&
            bytes[1] == 'L'.code.toByte() &&
            bytes[2] == 'a'.code.toByte() &&
            bytes[3] == 'C'.code.toByte()

    /** Parses metadata only; frames are not decoded. */
    public fun readMetadata(bytes: ByteArray): FlacMetadata = parseMetadata(bytes).first

    /**
     * Decodes the whole stream. Frame CRC-16s are verified unless
     * [verifyCrc] is false (recovery of slightly damaged files).
     */
    public fun decode(
        bytes: ByteArray,
        verifyCrc: Boolean = true,
    ): FlacAudio {
        val (metadata, framesStart) = parseMetadata(bytes)
        val reader = BitReader(bytes, framesStart)
        val output = mutableListOf<Int>()
        var frameIndex = 0
        while (reader.remainingBytes() > 0) {
            val frame = decodeFrame(reader, metadata, verifyCrc, frameIndex)
            for (sample in frame) output += sample
            frameIndex++
        }
        if (metadata.totalSamples > 0 && metadata.channels > 0) {
            val expected = metadata.totalSamples * metadata.channels
            if (output.size.toLong() != expected) {
                throw ImportException(
                    "FLAC decoded ${output.size / metadata.channels} frames, " +
                        "STREAMINFO declares ${metadata.totalSamples}",
                )
            }
        }
        return FlacAudio(
            sampleRate = metadata.sampleRate,
            channels = metadata.channels,
            bitsPerSample = metadata.bitsPerSample,
            samples = output.toIntArray(),
            metadata = metadata,
        )
    }

    // ------------------------------------------------------------------
    // Metadata
    // ------------------------------------------------------------------

    private fun parseMetadata(bytes: ByteArray): Pair<FlacMetadata, Int> {
        if (!isFlac(bytes)) throw ImportException("not a FLAC stream (missing fLaC marker)")
        var cursor = 4
        var streamInfo: FlacMetadata? = null
        val blocks = mutableListOf<FlacMetadataBlock>()
        var vendor: String? = null
        var comments: List<String> = emptyList()
        var picture: FlacPicture? = null
        while (true) {
            if (cursor + 4 > bytes.size) throw ImportException("FLAC metadata block header truncated")
            val header = bytes[cursor].toInt() and 0xFF
            val isLast = header and 0x80 != 0
            val type = header and 0x7F
            val length =
                ((bytes[cursor + 1].toInt() and 0xFF) shl 16) or
                    ((bytes[cursor + 2].toInt() and 0xFF) shl 8) or
                    (bytes[cursor + 3].toInt() and 0xFF)
            cursor += 4
            if (cursor + length > bytes.size) {
                throw ImportException("FLAC metadata block type $type overruns file")
            }
            val body = bytes.copyOfRange(cursor, cursor + length)
            blocks += FlacMetadataBlock(type, length, isLast)
            when (type) {
                0 -> streamInfo = parseStreamInfo(body, blocks)
                4 -> {
                    val parsed = parseVorbisComment(body)
                    vendor = parsed.first
                    comments = parsed.second
                }
                6 -> picture = parsePicture(body)
                127 -> throw ImportException("FLAC metadata block type 127 is invalid")
            }
            cursor += length
            if (isLast) break
        }
        val info = streamInfo ?: throw ImportException("FLAC stream has no STREAMINFO block")
        val metadata =
            FlacMetadata(
                minBlockSize = info.minBlockSize,
                maxBlockSize = info.maxBlockSize,
                minFrameSize = info.minFrameSize,
                maxFrameSize = info.maxFrameSize,
                sampleRate = info.sampleRate,
                channels = info.channels,
                bitsPerSample = info.bitsPerSample,
                totalSamples = info.totalSamples,
                md5 = info.md5,
                blocks = blocks.toList(),
                vendor = vendor,
                comments = comments,
                picture = picture,
            )
        return metadata to cursor
    }

    private fun parseStreamInfo(
        body: ByteArray,
        blocks: List<FlacMetadataBlock>,
    ): FlacMetadata {
        if (body.size != 34) throw ImportException("FLAC STREAMINFO is ${body.size} bytes, expected 34")

        fun u16(offset: Int): Int = ((body[offset].toInt() and 0xFF) shl 8) or (body[offset + 1].toInt() and 0xFF)

        fun u24(offset: Int): Int =
            ((body[offset].toInt() and 0xFF) shl 16) or
                ((body[offset + 1].toInt() and 0xFF) shl 8) or
                (body[offset + 2].toInt() and 0xFF)
        val sampleRate =
            ((body[10].toInt() and 0xFF) shl 12) or
                ((body[11].toInt() and 0xFF) shl 4) or
                ((body[12].toInt() and 0xFF) ushr 4)
        val channels = ((body[12].toInt() ushr 1) and 0x7) + 1
        val bitsPerSample = (((body[12].toInt() and 1) shl 4) or ((body[13].toInt() and 0xFF) ushr 4)) + 1
        var totalSamples = (body[13].toInt() and 0xF).toLong()
        for (offset in 14 until 18) {
            totalSamples = (totalSamples shl 8) or (body[offset].toInt() and 0xFF).toLong()
        }
        if (sampleRate == 0) throw ImportException("FLAC STREAMINFO sample rate is zero")
        return FlacMetadata(
            minBlockSize = u16(0),
            maxBlockSize = u16(2),
            minFrameSize = u24(4),
            maxFrameSize = u24(7),
            sampleRate = sampleRate,
            channels = channels,
            bitsPerSample = bitsPerSample,
            totalSamples = totalSamples,
            md5 = body.copyOfRange(18, 34),
            blocks = blocks,
            vendor = null,
            comments = emptyList(),
            picture = null,
        )
    }

    private fun parseVorbisComment(body: ByteArray): Pair<String?, List<String>> {
        var cursor = 0

        fun u32Le(): Int {
            if (cursor + 4 > body.size) throw ImportException("FLAC Vorbis comment truncated")
            val value =
                (body[cursor].toInt() and 0xFF) or
                    ((body[cursor + 1].toInt() and 0xFF) shl 8) or
                    ((body[cursor + 2].toInt() and 0xFF) shl 16) or
                    ((body[cursor + 3].toInt() and 0xFF) shl 24)
            cursor += 4
            return value
        }

        fun text(length: Int): String {
            if (length < 0 || cursor + length > body.size) {
                throw ImportException("FLAC Vorbis comment string overruns block")
            }
            val value = body.copyOfRange(cursor, cursor + length).decodeToString()
            cursor += length
            return value
        }
        val vendor = text(u32Le())
        val count = u32Le()
        if (count < 0 || count > 100000) throw ImportException("FLAC Vorbis comment count $count implausible")
        val comments = List(count) { text(u32Le()) }
        return vendor to comments
    }

    private fun parsePicture(body: ByteArray): FlacPicture {
        var cursor = 0

        fun u32Be(): Int {
            if (cursor + 4 > body.size) throw ImportException("FLAC picture block truncated")
            var value = 0
            repeat(4) { value = (value shl 8) or (body[cursor++].toInt() and 0xFF) }
            return value
        }

        fun text(length: Int): String {
            if (length < 0 || cursor + length > body.size) {
                throw ImportException("FLAC picture string overruns block")
            }
            val value = body.copyOfRange(cursor, cursor + length).decodeToString()
            cursor += length
            return value
        }
        val pictureType = u32Be()
        val mime = text(u32Be())
        val description = text(u32Be())
        val width = u32Be()
        val height = u32Be()
        val depth = u32Be()
        val indexed = u32Be()
        val dataLength = u32Be()
        if (dataLength < 0 || cursor + dataLength > body.size) {
            throw ImportException("FLAC picture data overruns block")
        }
        return FlacPicture(
            pictureType,
            mime,
            description,
            width,
            height,
            depth,
            indexed,
            body.copyOfRange(cursor, cursor + dataLength),
        )
    }

    // ------------------------------------------------------------------
    // Frames
    // ------------------------------------------------------------------

    private class FrameHeader(
        val blockSize: Int,
        val sampleRate: Int,
        val channelAssignment: Int,
        val bitsPerSample: Int,
        val codedNumber: Long,
    )

    private fun decodeFrame(
        reader: BitReader,
        metadata: FlacMetadata,
        verifyCrc: Boolean,
        frameIndex: Int,
    ): IntArray {
        val frameStart = reader.bytePosition()
        val header = readFrameHeader(reader, metadata, frameIndex)
        val channels =
            when (header.channelAssignment) {
                in 0..7 -> header.channelAssignment + 1
                in 8..10 -> 2
                else -> throw ImportException("FLAC reserved channel assignment ${header.channelAssignment}")
            }
        val channelSamples = Array(channels) { IntArray(header.blockSize) }
        for (channel in 0 until channels) {
            // The side channel of a decorrelated pair carries one
            // extra bit of precision.
            val sideChannel =
                (header.channelAssignment == 8 && channel == 1) ||
                    (header.channelAssignment == 9 && channel == 0) ||
                    (header.channelAssignment == 10 && channel == 1)
            val bps = header.bitsPerSample + if (sideChannel) 1 else 0
            channelSamples[channel] = decodeSubframe(reader, header.blockSize, bps)
        }
        when (header.channelAssignment) {
            8 -> {
                // left + side -> right = left - side
                for (i in 0 until header.blockSize) {
                    channelSamples[1][i] = channelSamples[0][i] - channelSamples[1][i]
                }
            }
            9 -> {
                // side + right -> left = right + side
                for (i in 0 until header.blockSize) {
                    channelSamples[0][i] = channelSamples[1][i] + channelSamples[0][i]
                }
            }
            10 -> {
                // mid + side
                for (i in 0 until header.blockSize) {
                    val side = channelSamples[1][i]
                    var mid = channelSamples[0][i] shl 1
                    mid = mid or (side and 1)
                    channelSamples[0][i] = (mid + side) shr 1
                    channelSamples[1][i] = (mid - side) shr 1
                }
            }
        }
        reader.alignToByte()
        if (reader.remainingBytes() < 2) throw ImportException("FLAC frame $frameIndex missing CRC-16")
        val crcStart = reader.bytePosition()
        val storedCrc = reader.readBits(16)
        if (verifyCrc) {
            val computed = crc16(reader.bytes, frameStart, crcStart - frameStart)
            if (computed != storedCrc) {
                throw ImportException(
                    "FLAC frame $frameIndex CRC-16 mismatch: stored $storedCrc, computed $computed",
                )
            }
        }
        val interleaved = IntArray(header.blockSize * channels)
        for (i in 0 until header.blockSize) {
            for (channel in 0 until channels) {
                interleaved[i * channels + channel] = channelSamples[channel][i]
            }
        }
        return interleaved
    }

    private fun readFrameHeader(
        reader: BitReader,
        metadata: FlacMetadata,
        frameIndex: Int,
    ): FrameHeader {
        val headerStart = reader.bytePosition()
        val sync = reader.readBits(14)
        if (sync != 0x3FFE) {
            throw ImportException("FLAC frame $frameIndex bad sync code ${sync.toString(16)}")
        }
        reader.readBits(1) // reserved
        reader.readBits(1) // blocking strategy
        val blockSizeCode = reader.readBits(4)
        val sampleRateCode = reader.readBits(4)
        val channelAssignment = reader.readBits(4)
        val sampleSizeCode = reader.readBits(3)
        reader.readBits(1) // reserved
        val codedNumber = readUtf8Number(reader)
        val blockSize = frameBlockSize(reader, blockSizeCode)
        val sampleRate = frameSampleRate(reader, sampleRateCode, metadata)
        val bitsPerSample = frameBitsPerSample(sampleSizeCode, metadata)
        val crcPosition = reader.bytePosition()
        val storedCrc = reader.readBits(8)
        val computedCrc = crc8(reader.bytes, headerStart, crcPosition - headerStart)
        if (computedCrc != storedCrc) {
            throw ImportException(
                "FLAC frame $frameIndex header CRC-8 mismatch: stored $storedCrc, computed $computedCrc",
            )
        }
        return FrameHeader(blockSize, sampleRate, channelAssignment, bitsPerSample, codedNumber)
    }

    private fun frameBlockSize(
        reader: BitReader,
        code: Int,
    ): Int =
        when (code) {
            0 -> throw ImportException("FLAC reserved block size code 0")
            1 -> 192
            in 2..5 -> 576 shl (code - 2)
            6 -> reader.readBits(8) + 1
            7 -> reader.readBits(16) + 1
            else -> 256 shl (code - 8)
        }

    private fun frameSampleRate(
        reader: BitReader,
        code: Int,
        metadata: FlacMetadata,
    ): Int =
        when (code) {
            0 -> metadata.sampleRate
            1 -> 88200
            2 -> 176400
            3 -> 192000
            4 -> 8000
            5 -> 16000
            6 -> 22050
            7 -> 24000
            8 -> 32000
            9 -> 44100
            10 -> 48000
            11 -> 96000
            12 -> reader.readBits(8) * 1000
            13 -> reader.readBits(16)
            14 -> reader.readBits(16) * 10
            else -> throw ImportException("FLAC invalid sample rate code 15")
        }

    private fun frameBitsPerSample(
        code: Int,
        metadata: FlacMetadata,
    ): Int =
        when (code) {
            0 -> metadata.bitsPerSample
            1 -> 8
            2 -> 12
            4 -> 16
            5 -> 20
            6 -> 24
            else -> throw ImportException("FLAC reserved sample size code $code")
        }

    /** FLAC's extended UTF-8 coded frame/sample number (up to 36 bits). */
    private fun readUtf8Number(reader: BitReader): Long {
        val first = reader.readBits(8)
        if (first and 0x80 == 0) return first.toLong()
        var extraBytes = 0
        var mask = 0x40
        while (first and mask != 0) {
            extraBytes++
            mask = mask ushr 1
            if (extraBytes > 6) throw ImportException("FLAC coded frame number too long")
        }
        if (extraBytes == 0) throw ImportException("FLAC coded frame number has invalid lead byte")
        var value = (first and (0x7F ushr (extraBytes + 1))).toLong()
        repeat(extraBytes) {
            val next = reader.readBits(8)
            if (next and 0xC0 != 0x80) throw ImportException("FLAC coded frame number bad continuation")
            value = (value shl 6) or (next and 0x3F).toLong()
        }
        return value
    }

    // ------------------------------------------------------------------
    // Subframes
    // ------------------------------------------------------------------

    private fun decodeSubframe(
        reader: BitReader,
        blockSize: Int,
        bitsPerSample: Int,
    ): IntArray {
        val padding = reader.readBits(1)
        if (padding != 0) throw ImportException("FLAC subframe padding bit set")
        val type = reader.readBits(6)
        val wastedFlag = reader.readBits(1)
        var wastedBits = 0
        if (wastedFlag == 1) {
            wastedBits = 1
            while (reader.readBits(1) == 0) {
                wastedBits++
                if (wastedBits >= bitsPerSample) throw ImportException("FLAC wasted bits exceed sample size")
            }
        }
        val bps = bitsPerSample - wastedBits
        val samples =
            when {
                type == 0 -> {
                    val value = reader.readSigned(bps)
                    IntArray(blockSize) { value }
                }
                type == 1 -> IntArray(blockSize) { reader.readSigned(bps) }
                type in 8..12 -> decodeFixed(reader, blockSize, bps, order = type - 8)
                type >= 32 -> decodeLpc(reader, blockSize, bps, order = type - 31)
                else -> throw ImportException("FLAC reserved subframe type $type")
            }
        if (wastedBits > 0) {
            for (i in samples.indices) samples[i] = samples[i] shl wastedBits
        }
        return samples
    }

    private fun decodeFixed(
        reader: BitReader,
        blockSize: Int,
        bps: Int,
        order: Int,
    ): IntArray {
        val samples = IntArray(blockSize)
        for (i in 0 until order) samples[i] = reader.readSigned(bps)
        val residual = decodeResidual(reader, blockSize, order)
        val coefficients =
            when (order) {
                0 -> intArrayOf()
                1 -> intArrayOf(1)
                2 -> intArrayOf(2, -1)
                3 -> intArrayOf(3, -3, 1)
                4 -> intArrayOf(4, -6, 4, -1)
                else -> throw ImportException("FLAC fixed predictor order $order out of range")
            }
        for (i in order until blockSize) {
            var prediction = 0L
            for (tap in 0 until order) {
                prediction += coefficients[tap].toLong() * samples[i - 1 - tap]
            }
            samples[i] = (residual[i - order] + prediction).toInt()
        }
        return samples
    }

    private fun decodeLpc(
        reader: BitReader,
        blockSize: Int,
        bps: Int,
        order: Int,
    ): IntArray {
        val samples = IntArray(blockSize)
        for (i in 0 until order) samples[i] = reader.readSigned(bps)
        val precisionCode = reader.readBits(4)
        if (precisionCode == 15) throw ImportException("FLAC LPC precision code 15 is invalid")
        val precision = precisionCode + 1
        val shift = reader.readSigned(5)
        val coefficients = IntArray(order) { reader.readSigned(precision) }
        val residual = decodeResidual(reader, blockSize, order)
        for (i in order until blockSize) {
            var prediction = 0L
            for (tap in 0 until order) {
                prediction += coefficients[tap].toLong() * samples[i - 1 - tap]
            }
            samples[i] = residual[i - order] + (prediction shr shift).toInt()
        }
        return samples
    }

    private fun decodeResidual(
        reader: BitReader,
        blockSize: Int,
        predictorOrder: Int,
    ): IntArray {
        val method = reader.readBits(2)
        val parameterBits =
            when (method) {
                0 -> 4
                1 -> 5
                else -> throw ImportException("FLAC reserved residual coding method $method")
            }
        val escape = (1 shl parameterBits) - 1
        val partitionOrder = reader.readBits(4)
        val partitions = 1 shl partitionOrder
        if (blockSize % partitions != 0) {
            throw ImportException("FLAC block size $blockSize not divisible by $partitions partitions")
        }
        val residual = IntArray(blockSize - predictorOrder)
        var index = 0
        for (partition in 0 until partitions) {
            val count =
                if (partitionOrder == 0) {
                    blockSize - predictorOrder
                } else if (partition == 0) {
                    blockSize / partitions - predictorOrder
                } else {
                    blockSize / partitions
                }
            val parameter = reader.readBits(parameterBits)
            if (parameter == escape) {
                val rawBits = reader.readBits(5)
                for (i in 0 until count) {
                    residual[index++] = if (rawBits == 0) 0 else reader.readSigned(rawBits)
                }
            } else {
                for (i in 0 until count) {
                    residual[index++] = decodeRice(reader, parameter)
                }
            }
        }
        return residual
    }

    private fun decodeRice(
        reader: BitReader,
        parameter: Int,
    ): Int {
        var quotient = 0
        while (reader.readBits(1) == 0) {
            quotient++
            if (quotient > 1_000_000) throw ImportException("FLAC Rice quotient implausibly large")
        }
        val remainder = if (parameter == 0) 0 else reader.readBits(parameter)
        val unsigned = (quotient shl parameter) or remainder
        return (unsigned ushr 1) xor -(unsigned and 1)
    }

    // ------------------------------------------------------------------
    // CRCs and bit reading
    // ------------------------------------------------------------------

    private fun crc8(
        bytes: ByteArray,
        start: Int,
        length: Int,
    ): Int {
        var crc = 0
        for (index in start until start + length) {
            crc = crc xor (bytes[index].toInt() and 0xFF)
            repeat(8) {
                crc = if (crc and 0x80 != 0) ((crc shl 1) xor 0x07) and 0xFF else (crc shl 1) and 0xFF
            }
        }
        return crc
    }

    private fun crc16(
        bytes: ByteArray,
        start: Int,
        length: Int,
    ): Int {
        var crc = 0
        for (index in start until start + length) {
            crc = crc xor ((bytes[index].toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if (crc and 0x8000 != 0) ((crc shl 1) xor 0x8005) and 0xFFFF else (crc shl 1) and 0xFFFF
            }
        }
        return crc
    }

    /** MSB-first bit reader over the frame area. */
    private class BitReader(
        val bytes: ByteArray,
        startByte: Int,
    ) {
        private var bitPosition: Int = startByte * 8

        fun bytePosition(): Int = bitPosition / 8

        fun remainingBytes(): Int = bytes.size - bytePosition()

        fun alignToByte() {
            bitPosition = (bitPosition + 7) / 8 * 8
        }

        fun readBits(count: Int): Int {
            var value = 0
            repeat(count) {
                val byteIndex = bitPosition / 8
                if (byteIndex >= bytes.size) throw ImportException("FLAC stream truncated in frame data")
                val bit = (bytes[byteIndex].toInt() ushr (7 - bitPosition % 8)) and 1
                value = (value shl 1) or bit
                bitPosition++
            }
            return value
        }

        fun readSigned(count: Int): Int {
            if (count == 0) return 0
            val value = readBits(count)
            val signBit = 1 shl (count - 1)
            return if (value and signBit != 0) value - (1 shl count) else value
        }
    }
}
