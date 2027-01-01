package dev.ma3d.content

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Deep audio import/cooking: Ogg container parsing (page CRC, packet
 * reassembly across pages, chained streams) with Vorbis identification /
 * comment / setup header decoding, IMA-ADPCM and G.711 codecs, and the DSP
 * the cooker applies before writing platform audio — windowed-sinc
 * resampling, channel mixing, DC removal, silence trimming, loudness
 * measurement, normalization, fades, loop crossfades and TPDF dithering to
 * 16-bit PCM.
 *
 * Full Vorbis *audio* decoding (floor/residue) is intentionally not claimed
 * here: the cooker validates and re-muxes Ogg/Vorbis and decodes WAV/ADPCM
 * sources to PCM; Vorbis payload packets are exposed verbatim for the
 * platform decoder path.
 */
public data class OggPage(
    public val version: Int,
    public val headerType: Int,
    public val granulePosition: Long,
    public val serialNumber: Int,
    public val sequenceNumber: Int,
    public val segmentSizes: List<Int>,
    public val payload: ByteArray,
) {
    public val isContinuation: Boolean get() = headerType and 0x01 != 0
    public val isBeginningOfStream: Boolean get() = headerType and 0x02 != 0
    public val isEndOfStream: Boolean get() = headerType and 0x04 != 0
}

public class OggStream(
    public val serialNumber: Int,
    public val packets: List<ByteArray>,
    public val pages: List<OggPage>,
    public val lastGranulePosition: Long,
)

public object OggContainer {
    private val CRC_TABLE: IntArray = buildCrcTable()

    private fun buildCrcTable(): IntArray {
        val table = IntArray(256)
        for (i in 0 until 256) {
            var crc = i shl 24
            repeat(8) {
                crc = if (crc and Int.MIN_VALUE != 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1
            }
            table[i] = crc
        }
        return table
    }

    /** Ogg page CRC: polynomial 0x04C11DB7, init 0, no reflection, no xor-out. */
    public fun crc(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): Int {
        var crc = 0
        for (i in offset until offset + length) {
            crc = (crc shl 8) xor CRC_TABLE[((crc ushr 24) xor (bytes[i].toInt() and 0xFF)) and 0xFF]
        }
        return crc
    }

    public fun parsePages(
        bytes: ByteArray,
        verifyCrc: Boolean = true,
    ): List<OggPage> {
        val pages = mutableListOf<OggPage>()
        var offset = 0
        while (offset < bytes.size) {
            if (bytes.size - offset < 27) {
                throw ImportException("truncated Ogg page header at $offset")
            }
            if (bytes[offset] != 'O'.code.toByte() ||
                bytes[offset + 1] != 'g'.code.toByte() ||
                bytes[offset + 2] != 'g'.code.toByte() ||
                bytes[offset + 3] != 'S'.code.toByte()
            ) {
                throw ImportException("Ogg capture pattern missing at $offset")
            }
            val version = bytes[offset + 4].toInt() and 0xFF
            if (version != 0) throw ImportException("unsupported Ogg version $version")
            val headerType = bytes[offset + 5].toInt() and 0xFF
            val granule = readLongLE(bytes, offset + 6)
            val serial = readIntLE(bytes, offset + 14)
            val sequence = readIntLE(bytes, offset + 18)
            val storedCrc = readIntLE(bytes, offset + 22)
            val segmentCount = bytes[offset + 26].toInt() and 0xFF
            val headerSize = 27 + segmentCount
            if (offset + headerSize > bytes.size) throw ImportException("truncated Ogg segment table at $offset")
            val segmentSizes = List(segmentCount) { bytes[offset + 27 + it].toInt() and 0xFF }
            val payloadSize = segmentSizes.sum()
            if (offset + headerSize + payloadSize > bytes.size) {
                throw ImportException("Ogg page at $offset overruns file")
            }
            if (verifyCrc) {
                val pageBytes = bytes.copyOfRange(offset, offset + headerSize + payloadSize)
                pageBytes[22] = 0
                pageBytes[23] = 0
                pageBytes[24] = 0
                pageBytes[25] = 0
                if (crc(pageBytes) != storedCrc) {
                    throw ImportException("Ogg page CRC mismatch at $offset (sequence $sequence)")
                }
            }
            pages.add(
                OggPage(
                    version = version,
                    headerType = headerType,
                    granulePosition = granule,
                    serialNumber = serial,
                    sequenceNumber = sequence,
                    segmentSizes = segmentSizes,
                    payload = bytes.copyOfRange(offset + headerSize, offset + headerSize + payloadSize),
                ),
            )
            offset += headerSize + payloadSize
        }
        return pages
    }

    /** Groups pages into logical streams and reassembles packets. */
    public fun parseStreams(
        bytes: ByteArray,
        verifyCrc: Boolean = true,
    ): List<OggStream> {
        val pages = parsePages(bytes, verifyCrc)
        val bySerial = LinkedHashMap<Int, MutableList<OggPage>>()
        for (page in pages) {
            bySerial.getOrPut(page.serialNumber) { mutableListOf() }.add(page)
        }
        return bySerial.map { (serial, streamPages) ->
            val packets = mutableListOf<ByteArray>()
            var current = ArrayList<Byte>()
            var payloadOffset: Int
            for (page in streamPages) {
                if (!page.isContinuation && current.isNotEmpty()) {
                    // A fresh packet started while one was unfinished: the
                    // previous packet was lost with a dropped page.
                    current = ArrayList()
                }
                payloadOffset = 0
                for (segmentSize in page.segmentSizes) {
                    for (i in 0 until segmentSize) {
                        current.add(page.payload[payloadOffset + i])
                    }
                    payloadOffset += segmentSize
                    if (segmentSize < 255) {
                        packets.add(ByteArray(current.size) { current[it] })
                        current = ArrayList()
                    }
                }
            }
            val lastGranule = streamPages.lastOrNull { it.granulePosition >= 0 }?.granulePosition ?: -1L
            OggStream(serial, packets, streamPages, lastGranule)
        }
    }

    /** Writes [packets] as one logical stream, segmenting at 255 bytes. */
    public fun writeStream(
        serialNumber: Int,
        packets: List<ByteArray>,
        granulePositions: List<Long> = List(packets.size) { -1L },
        maxSegmentsPerPage: Int = 255,
    ): ByteArray {
        require(maxSegmentsPerPage in 1..255) { "maxSegmentsPerPage must be 1..255" }
        val out = ArrayList<Byte>()
        var sequence = 0

        // Flatten packets into (segment, endsPacket, granule) triples.
        data class Segment(
            val bytes: ByteArray,
            val endsPacket: Boolean,
            val granule: Long,
        )
        val segments = mutableListOf<Segment>()
        for ((index, packet) in packets.withIndex()) {
            var offset = 0
            val granule = granulePositions.getOrElse(index) { -1L }
            while (true) {
                val remaining = packet.size - offset
                if (remaining >= 255) {
                    segments.add(Segment(packet.copyOfRange(offset, offset + 255), false, -1L))
                    offset += 255
                } else {
                    segments.add(Segment(packet.copyOfRange(offset, offset + remaining), true, granule))
                    break
                }
            }
        }
        var index = 0
        var firstPage = true
        while (index < segments.size || firstPage) {
            val pageSegments = segments.subList(index, min(segments.size, index + maxSegmentsPerPage))
            val isLast = index + pageSegments.size >= segments.size
            val startsMidPacket = index > 0 && !segments[index - 1].endsPacket
            var headerType = 0
            if (startsMidPacket) headerType = headerType or 0x01
            if (firstPage) headerType = headerType or 0x02
            if (isLast) headerType = headerType or 0x04
            val granule = pageSegments.lastOrNull { it.endsPacket }?.granule ?: -1L
            val header = ByteArray(27 + pageSegments.size)
            header[0] = 'O'.code.toByte()
            header[1] = 'g'.code.toByte()
            header[2] = 'g'.code.toByte()
            header[3] = 'S'.code.toByte()
            header[4] = 0
            header[5] = headerType.toByte()
            writeLongLE(header, 6, granule)
            writeIntLE(header, 14, serialNumber)
            writeIntLE(header, 18, sequence++)
            header[26] = pageSegments.size.toByte()
            for ((segmentIndex, segment) in pageSegments.withIndex()) {
                header[27 + segmentIndex] = segment.bytes.size.toByte()
            }
            val payloadSize = pageSegments.sumOf { it.bytes.size }
            val page = ByteArray(header.size + payloadSize)
            header.copyInto(page)
            var payloadOffset = header.size
            for (segment in pageSegments) {
                segment.bytes.copyInto(page, payloadOffset)
                payloadOffset += segment.bytes.size
            }
            writeIntLE(page, 22, crc(page))
            for (byte in page) out.add(byte)
            index += pageSegments.size
            firstPage = false
            if (segments.isEmpty()) break
        }
        return ByteArray(out.size) { out[it] }
    }

    private fun readIntLE(
        bytes: ByteArray,
        offset: Int,
    ): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun readLongLE(
        bytes: ByteArray,
        offset: Int,
    ): Long {
        var value = 0L
        for (i in 7 downTo 0) {
            value = (value shl 8) or (bytes[offset + i].toLong() and 0xFF)
        }
        return value
    }

    private fun writeIntLE(
        bytes: ByteArray,
        offset: Int,
        value: Int,
    ) {
        for (i in 0 until 4) bytes[offset + i] = (value ushr (i * 8)).toByte()
    }

    private fun writeLongLE(
        bytes: ByteArray,
        offset: Int,
        value: Long,
    ) {
        for (i in 0 until 8) bytes[offset + i] = (value ushr (i * 8)).toByte()
    }
}

public data class VorbisIdentification(
    public val version: Int,
    public val channels: Int,
    public val sampleRate: Int,
    public val bitrateMaximum: Int,
    public val bitrateNominal: Int,
    public val bitrateMinimum: Int,
    public val blockSize0: Int,
    public val blockSize1: Int,
)

public class VorbisComments(
    public val vendor: String,
    public val comments: List<Pair<String, String>>,
) {
    public fun first(key: String): String? = comments.firstOrNull { it.first.equals(key, ignoreCase = true) }?.second

    public fun all(key: String): List<String> = comments.filter { it.first.equals(key, ignoreCase = true) }.map { it.second }
}

public data class VorbisSetupSummary(
    public val codebookCount: Int,
    public val floorCount: Int,
    public val residueCount: Int,
    public val mappingCount: Int,
    public val modeCount: Int,
)

public class VorbisFile(
    public val identification: VorbisIdentification,
    public val comments: VorbisComments?,
    public val setup: VorbisSetupSummary?,
    public val audioPackets: List<ByteArray>,
    public val durationSeconds: Double,
)

public object VorbisHeaders {
    public fun parse(bytes: ByteArray): VorbisFile {
        val streams = OggContainer.parseStreams(bytes)
        val stream =
            streams.firstOrNull { candidate ->
                candidate.packets.firstOrNull()?.let { isVorbisPacket(it, 1) } == true
            } ?: throw ImportException("no Vorbis stream found in Ogg container")
        val identification = parseIdentification(stream.packets[0])
        var comments: VorbisComments? = null
        var setup: VorbisSetupSummary? = null
        var audioStart = 1
        if (stream.packets.size > 1 && isVorbisPacket(stream.packets[1], 3)) {
            comments = parseComments(stream.packets[1])
            audioStart = 2
        }
        if (stream.packets.size > audioStart && isVorbisPacket(stream.packets[audioStart], 5)) {
            setup = summarizeSetup(stream.packets[audioStart])
            audioStart++
        }
        val duration =
            if (identification.sampleRate > 0 && stream.lastGranulePosition > 0) {
                stream.lastGranulePosition.toDouble() / identification.sampleRate
            } else {
                0.0
            }
        return VorbisFile(
            identification = identification,
            comments = comments,
            setup = setup,
            audioPackets = stream.packets.drop(audioStart),
            durationSeconds = duration,
        )
    }

    public fun isVorbisPacket(
        packet: ByteArray,
        type: Int,
    ): Boolean =
        packet.size >= 7 &&
            (packet[0].toInt() and 0xFF) == type &&
            packet.copyOfRange(1, 7).decodeToString() == "vorbis"

    public fun parseIdentification(packet: ByteArray): VorbisIdentification {
        if (!isVorbisPacket(packet, 1)) throw ImportException("not a Vorbis identification header")
        if (packet.size < 30) throw ImportException("Vorbis identification header truncated")

        fun u32(offset: Int): Int =
            (packet[offset].toInt() and 0xFF) or ((packet[offset + 1].toInt() and 0xFF) shl 8) or
                ((packet[offset + 2].toInt() and 0xFF) shl 16) or ((packet[offset + 3].toInt() and 0xFF) shl 24)
        val channels = packet[11].toInt() and 0xFF
        val sampleRate = u32(12)
        if (channels == 0) throw ImportException("Vorbis stream declares zero channels")
        if (sampleRate <= 0) throw ImportException("Vorbis stream declares invalid sample rate $sampleRate")
        val blockSizes = packet[28].toInt() and 0xFF
        val framing = packet[29].toInt() and 0x01
        if (framing == 0) throw ImportException("Vorbis identification framing bit not set")
        return VorbisIdentification(
            version = u32(7),
            channels = channels,
            sampleRate = sampleRate,
            bitrateMaximum = u32(16),
            bitrateNominal = u32(20),
            bitrateMinimum = u32(24),
            blockSize0 = 1 shl (blockSizes and 0x0F),
            blockSize1 = 1 shl (blockSizes ushr 4),
        )
    }

    public fun parseComments(packet: ByteArray): VorbisComments {
        if (!isVorbisPacket(packet, 3)) throw ImportException("not a Vorbis comment header")
        var offset = 7

        fun u32(): Int {
            if (offset + 4 > packet.size) throw ImportException("Vorbis comment header truncated")
            val value =
                (packet[offset].toInt() and 0xFF) or ((packet[offset + 1].toInt() and 0xFF) shl 8) or
                    ((packet[offset + 2].toInt() and 0xFF) shl 16) or ((packet[offset + 3].toInt() and 0xFF) shl 24)
            offset += 4
            return value
        }

        fun text(length: Int): String {
            if (length < 0 || offset + length > packet.size) throw ImportException("Vorbis comment overruns packet")
            val value = packet.copyOfRange(offset, offset + length).decodeToString()
            offset += length
            return value
        }
        val vendor = text(u32())
        val count = u32()
        if (count < 0 || count > 100_000) throw ImportException("implausible Vorbis comment count $count")
        val comments = mutableListOf<Pair<String, String>>()
        repeat(count) {
            val entry = text(u32())
            val separator = entry.indexOf('=')
            if (separator > 0) {
                comments.add(entry.substring(0, separator) to entry.substring(separator + 1))
            } else {
                comments.add(entry to "")
            }
        }
        return VorbisComments(vendor, comments)
    }

    /**
     * Walks the setup header's section counts. The bit-level codebook/floor/
     * residue bodies are validated for presence of their sync patterns where
     * the format defines them; full decode tables are the platform decoder's
     * job (see file header).
     */
    public fun summarizeSetup(packet: ByteArray): VorbisSetupSummary {
        if (!isVorbisPacket(packet, 5)) throw ImportException("not a Vorbis setup header")
        if (packet.size < 8) throw ImportException("Vorbis setup header truncated")
        val reader = BitReaderLE(packet, 7)
        val codebookCount = reader.readBits(8) + 1
        // Skip codebooks: each starts with the 0x564342 sync pattern.
        repeat(codebookCount) { index ->
            val sync = reader.readBits(24)
            if (sync != 0x564342) {
                throw ImportException("Vorbis codebook $index missing sync pattern")
            }
            skipCodebook(reader)
        }
        val timeCount = reader.readBits(6) + 1
        repeat(timeCount) {
            val value = reader.readBits(16)
            if (value != 0) throw ImportException("Vorbis time domain transform must be zero")
        }
        val floorCount = reader.readBits(6) + 1
        repeat(floorCount) { skipFloor(reader) }
        val residueCount = reader.readBits(6) + 1
        repeat(residueCount) { skipResidue(reader) }
        val mappingCount = reader.readBits(6) + 1
        repeat(mappingCount) { skipMapping(reader) }
        val modeCount = reader.readBits(6) + 1
        repeat(modeCount) {
            reader.readBits(1) // block flag
            reader.readBits(16) // window type, must be zero in practice
            reader.readBits(16) // transform type
            reader.readBits(8) // mapping number
        }
        val framing = reader.readBits(1)
        if (framing != 1) throw ImportException("Vorbis setup framing bit not set")
        return VorbisSetupSummary(codebookCount, floorCount, residueCount, mappingCount, modeCount)
    }

    private fun skipCodebook(reader: BitReaderLE) {
        val dimensions = reader.readBits(16)
        val entries = reader.readBits(24)
        val ordered = reader.readBits(1)
        if (ordered == 1) {
            var currentEntry = 0
            var currentLength = reader.readBits(5) + 1
            while (currentEntry < entries) {
                val number = reader.readBits(ilog(entries - currentEntry))
                currentEntry += number
                currentLength++
                if (currentLength > 32) throw ImportException("Vorbis codebook length overflow")
            }
        } else {
            val sparse = reader.readBits(1)
            repeat(entries) {
                val present = if (sparse == 1) reader.readBits(1) else 1
                if (present == 1) reader.readBits(5)
            }
        }
        val lookupType = reader.readBits(4)
        if (lookupType == 1 || lookupType == 2) {
            reader.readBits(32) // minimum value (float32 bits)
            reader.readBits(32) // delta value
            val valueBits = reader.readBits(4) + 1
            reader.readBits(1) // sequence flag
            val lookupValues =
                if (lookupType == 1) {
                    var values = 0
                    while (powInt(values + 1, dimensions) <= entries) values++
                    values
                } else {
                    entries * dimensions
                }
            repeat(lookupValues) { reader.readBits(valueBits) }
        } else if (lookupType != 0) {
            throw ImportException("unsupported Vorbis codebook lookup type $lookupType")
        }
    }

    private fun skipFloor(reader: BitReaderLE) {
        when (val floorType = reader.readBits(16)) {
            0 -> {
                reader.readBits(8) // order
                reader.readBits(16) // rate
                reader.readBits(16) // bark map size
                reader.readBits(6) // amplitude bits
                reader.readBits(8) // amplitude offset
                val numberOfBooks = reader.readBits(4) + 1
                repeat(numberOfBooks) { reader.readBits(8) }
            }
            1 -> {
                val partitions = reader.readBits(5)
                val partitionClasses = IntArray(partitions) { reader.readBits(4) }
                var maximumClass = 0
                for (partitionClass in partitionClasses) {
                    maximumClass = max(maximumClass, partitionClass)
                }
                val classDimensions = IntArray(maximumClass + 1)
                val classSubclasses = IntArray(maximumClass + 1)
                for (classIndex in 0..maximumClass) {
                    classDimensions[classIndex] = reader.readBits(3) + 1
                    classSubclasses[classIndex] = reader.readBits(2)
                    if (classSubclasses[classIndex] != 0) reader.readBits(8)
                    repeat(1 shl classSubclasses[classIndex]) { reader.readBits(8) }
                }
                reader.readBits(2) // multiplier - 1
                val rangeBits = reader.readBits(4)
                reader.readBits(rangeBits) // x0
                reader.readBits(rangeBits) // x1
                for (partitionClass in partitionClasses) {
                    repeat(classDimensions[partitionClass]) { reader.readBits(rangeBits) }
                }
            }
            else -> throw ImportException("unsupported Vorbis floor type $floorType")
        }
    }

    private fun skipResidue(reader: BitReaderLE) {
        val residueType = reader.readBits(16)
        if (residueType > 2) throw ImportException("unsupported Vorbis residue type $residueType")
        reader.readBits(24) // begin
        reader.readBits(24) // end
        reader.readBits(24) // partition size - 1
        val classifications = reader.readBits(6) + 1
        reader.readBits(8) // classbook
        val cascade = IntArray(classifications)
        for (i in 0 until classifications) {
            var bits = reader.readBits(3)
            if (reader.readBits(1) == 1) {
                bits = bits or (reader.readBits(5) shl 3)
            }
            cascade[i] = bits
        }
        for (i in 0 until classifications) {
            for (bit in 0 until 8) {
                if (cascade[i] and (1 shl bit) != 0) reader.readBits(8)
            }
        }
    }

    private fun skipMapping(reader: BitReaderLE) {
        val mappingType = reader.readBits(16)
        if (mappingType != 0) throw ImportException("unsupported Vorbis mapping type $mappingType")
        val submaps = if (reader.readBits(1) == 1) reader.readBits(4) + 1 else 1
        if (reader.readBits(1) == 1) {
            val couplingSteps = reader.readBits(8) + 1
            // Channel count is not known here; coupling indices use ilog of
            // the channel count, which the setup summary cannot recover, so
            // coupled mappings are reported rather than mis-skipped.
            throw ImportException("Vorbis coupled mapping ($couplingSteps steps) needs channel count to summarize")
        }
        reader.readBits(2) // reserved
        if (submaps > 1) {
            repeat(submaps) { reader.readBits(8) }
        }
        repeat(submaps) {
            reader.readBits(8) // time configuration
            reader.readBits(8) // floor number
            reader.readBits(8) // residue number
        }
    }

    private fun ilog(value: Int): Int {
        var result = 0
        var remaining = value
        while (remaining > 0) {
            result++
            remaining = remaining ushr 1
        }
        return result
    }

    private fun powInt(
        base: Int,
        exponent: Int,
    ): Long {
        var result = 1L
        repeat(exponent) {
            result *= base
            if (result > Int.MAX_VALUE) return result
        }
        return result
    }
}

/** Little-endian bit reader, Vorbis packet order. */
public class BitReaderLE(
    private val bytes: ByteArray,
    startByte: Int = 0,
) {
    private var bitPosition: Int = startByte * 8

    public val bitsRemaining: Int get() = bytes.size * 8 - bitPosition

    public fun readBits(count: Int): Int {
        require(count in 0..32) { "readBits count must be 0..32" }
        if (count == 0) return 0
        if (bitPosition + count > bytes.size * 8) {
            throw ImportException("bit reader overran packet (${bytes.size} bytes)")
        }
        var value = 0
        for (i in 0 until count) {
            val byte = bytes[bitPosition / 8].toInt() and 0xFF
            val bit = (byte ushr (bitPosition % 8)) and 1
            value = value or (bit shl i)
            bitPosition++
        }
        return value
    }

    public fun readBit(): Int = readBits(1)

    public fun alignToByte() {
        bitPosition = (bitPosition + 7) / 8 * 8
    }
}

/** IMA-ADPCM (WAV format 0x11 blocks and raw nibble streams). */
public object ImaAdpcm {
    private val STEP_TABLE: IntArray =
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
    private val INDEX_TABLE: IntArray = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)

    public class State(
        public var predictor: Int = 0,
        public var stepIndex: Int = 0,
    )

    public fun decodeNibble(
        state: State,
        nibble: Int,
    ): Int {
        val step = STEP_TABLE[state.stepIndex.coerceIn(0, 88)]
        var difference = step shr 3
        if (nibble and 4 != 0) difference += step
        if (nibble and 2 != 0) difference += step shr 1
        if (nibble and 1 != 0) difference += step shr 2
        state.predictor =
            if (nibble and 8 != 0) {
                max(-32768, state.predictor - difference)
            } else {
                min(32767, state.predictor + difference)
            }
        state.stepIndex = (state.stepIndex + INDEX_TABLE[nibble and 7]).coerceIn(0, 88)
        return state.predictor
    }

    public fun encodeSample(
        state: State,
        sample: Int,
    ): Int {
        val step = STEP_TABLE[state.stepIndex.coerceIn(0, 88)]
        var difference = sample - state.predictor
        var nibble = 0
        if (difference < 0) {
            nibble = 8
            difference = -difference
        }
        var reconstructed = step shr 3
        if (difference >= step) {
            nibble = nibble or 4
            difference -= step
            reconstructed += step
        }
        if (difference >= step shr 1) {
            nibble = nibble or 2
            difference -= step shr 1
            reconstructed += step shr 1
        }
        if (difference >= step shr 2) {
            nibble = nibble or 1
            reconstructed += step shr 2
        }
        state.predictor =
            if (nibble and 8 != 0) {
                max(-32768, state.predictor - reconstructed)
            } else {
                min(32767, state.predictor + reconstructed)
            }
        state.stepIndex = (state.stepIndex + INDEX_TABLE[nibble and 7]).coerceIn(0, 88)
        return nibble
    }

    /** Encodes mono 16-bit samples to packed nibbles, low nibble first. */
    public fun encode(samples: ShortArray): ByteArray {
        val state = State()
        val out = ByteArray((samples.size + 1) / 2)
        for ((index, sample) in samples.withIndex()) {
            val nibble = encodeSample(state, sample.toInt())
            if (index % 2 == 0) {
                out[index / 2] = nibble.toByte()
            } else {
                out[index / 2] = (out[index / 2].toInt() or (nibble shl 4)).toByte()
            }
        }
        return out
    }

    public fun decode(
        bytes: ByteArray,
        sampleCount: Int = bytes.size * 2,
    ): ShortArray {
        val state = State()
        val out = ShortArray(sampleCount)
        for (index in 0 until sampleCount) {
            val byte = bytes[index / 2].toInt() and 0xFF
            val nibble = if (index % 2 == 0) byte and 0x0F else byte ushr 4
            out[index] = decodeNibble(state, nibble).toShort()
        }
        return out
    }

    /**
     * Decodes one WAV IMA-ADPCM block: per-channel 4-byte header
     * (predictor i16, step index u8, reserved u8), then nibble groups of
     * 8 samples per channel interleaved.
     */
    public fun decodeWavBlock(
        block: ByteArray,
        channels: Int,
    ): Array<ShortArray> {
        require(channels in 1..8) { "channels must be 1..8" }
        val headerBytes = channels * 4
        if (block.size < headerBytes) throw ImportException("IMA-ADPCM block smaller than its header")
        val states =
            Array(channels) { channel ->
                val offset = channel * 4
                val predictor = (block[offset].toInt() and 0xFF) or (block[offset + 1].toInt() shl 8)
                State(
                    predictor = if (predictor >= 0x8000) predictor - 0x10000 else predictor,
                    stepIndex = (block[offset + 2].toInt() and 0xFF).coerceIn(0, 88),
                )
            }
        val nibbleBytes = block.size - headerBytes
        val samplesPerChannel = 1 + nibbleBytes * 2 / channels
        val out = Array(channels) { ShortArray(samplesPerChannel) }
        for (channel in 0 until channels) {
            out[channel][0] = states[channel].predictor.toShort()
        }
        var sampleIndex = 1
        var offset = headerBytes
        while (offset < block.size) {
            for (channel in 0 until channels) {
                // Each channel contributes 4 bytes (8 nibbles) per group.
                for (groupByte in 0 until 4) {
                    if (offset >= block.size) break
                    val byte = block[offset].toInt() and 0xFF
                    offset++
                    for (half in 0 until 2) {
                        val nibble = if (half == 0) byte and 0x0F else byte ushr 4
                        val position = sampleIndex + groupByte * 2 + half
                        if (position < samplesPerChannel) {
                            out[channel][position] = decodeNibble(states[channel], nibble).toShort()
                        }
                    }
                }
            }
            sampleIndex += 8
        }
        return out
    }
}

/** G.711 mu-law and A-law companding. */
public object G711 {
    public fun muLawDecode(code: Int): Int {
        val inverted = code.inv() and 0xFF
        val sign = inverted and 0x80
        val exponent = (inverted ushr 4) and 0x07
        val mantissa = inverted and 0x0F
        var sample = ((mantissa shl 3) + 0x84) shl exponent
        sample -= 0x84
        return if (sign != 0) -sample else sample
    }

    public fun muLawEncode(sample: Int): Int {
        val bias = 0x84
        var value = sample
        var sign = 0
        if (value < 0) {
            sign = 0x80
            value = -value
        }
        value = min(value + bias, 32767)
        var exponent = 7
        var mask = 0x4000
        while (exponent > 0 && value and mask == 0) {
            exponent--
            mask = mask ushr 1
        }
        val mantissa = (value ushr (exponent + 3)) and 0x0F
        return (sign or (exponent shl 4) or mantissa).inv() and 0xFF
    }

    public fun aLawDecode(code: Int): Int {
        val value = code xor 0x55
        val sign = value and 0x80
        val exponent = (value ushr 4) and 0x07
        val mantissa = value and 0x0F
        var sample =
            when (exponent) {
                0 -> (mantissa shl 4) + 8
                1 -> (mantissa shl 4) + 0x108
                else -> ((mantissa shl 4) + 0x108) shl (exponent - 1)
            }
        if (sign == 0) sample = -sample
        return sample
    }

    public fun aLawEncode(sample: Int): Int {
        var value = sample
        var sign = 0x80
        if (value < 0) {
            sign = 0
            value = -value - 8
        }
        value = min(value, 32767)
        var exponent = 7
        var mask = 0x4000
        while (exponent > 1 && value and mask == 0) {
            exponent--
            mask = mask ushr 1
        }
        val mantissa =
            if (exponent == 0) {
                (value ushr 4) and 0x0F
            } else {
                (value ushr (exponent + 3)) and 0x0F
            }
        return (sign or (exponent shl 4) or mantissa) xor 0x55
    }

    public fun decodeMuLaw(bytes: ByteArray): ShortArray = ShortArray(bytes.size) { muLawDecode(bytes[it].toInt() and 0xFF).toShort() }

    public fun encodeMuLaw(samples: ShortArray): ByteArray = ByteArray(samples.size) { muLawEncode(samples[it].toInt()).toByte() }

    public fun decodeALaw(bytes: ByteArray): ShortArray = ShortArray(bytes.size) { aLawDecode(bytes[it].toInt() and 0xFF).toShort() }

    public fun encodeALaw(samples: ShortArray): ByteArray = ByteArray(samples.size) { aLawEncode(samples[it].toInt()).toByte() }
}

/** Interleaved float PCM plus the cooker's DSP operations. */
public class PcmAudio(
    public val sampleRate: Int,
    public val channels: Int,
    public val samples: FloatArray,
) {
    init {
        require(sampleRate > 0) { "sampleRate must be positive" }
        require(channels in 1..32) { "channels must be 1..32" }
        require(samples.size % channels == 0) { "samples must interleave whole frames" }
    }

    public val frameCount: Int get() = samples.size / channels
    public val durationSeconds: Double get() = frameCount.toDouble() / sampleRate

    public fun channel(index: Int): FloatArray {
        require(index in 0 until channels) { "channel $index out of range" }
        return FloatArray(frameCount) { samples[it * channels + index] }
    }

    public fun peak(): Float {
        var peak = 0f
        for (sample in samples) peak = max(peak, abs(sample))
        return peak
    }

    public fun rms(): Float {
        if (samples.isEmpty()) return 0f
        var sum = 0.0
        for (sample in samples) sum += sample.toDouble() * sample
        return sqrt(sum / samples.size).toFloat()
    }

    /** RMS level in dBFS; silence reports [Double.NEGATIVE_INFINITY]. */
    public fun rmsDbfs(): Double {
        val rms = rms()
        return if (rms <= 0f) Double.NEGATIVE_INFINITY else 20.0 * log10(rms.toDouble())
    }

    public fun peakDbfs(): Double {
        val peak = peak()
        return if (peak <= 0f) Double.NEGATIVE_INFINITY else 20.0 * log10(peak.toDouble())
    }

    /** Mean per channel (DC offset), for removal before encoding. */
    public fun dcOffset(): FloatArray {
        val sums = DoubleArray(channels)
        for (frame in 0 until frameCount) {
            for (channel in 0 until channels) {
                sums[channel] += samples[frame * channels + channel]
            }
        }
        return FloatArray(channels) { if (frameCount == 0) 0f else (sums[it] / frameCount).toFloat() }
    }

    public fun removeDc(): PcmAudio {
        val offset = dcOffset()
        return PcmAudio(
            sampleRate,
            channels,
            FloatArray(samples.size) { samples[it] - offset[it % channels] },
        )
    }

    public fun gain(factor: Float): PcmAudio = PcmAudio(sampleRate, channels, FloatArray(samples.size) { samples[it] * factor })

    public fun gainDb(decibels: Double): PcmAudio = gain(10.0.pow(decibels / 20.0).toFloat())

    /** Scales so the peak lands on [targetPeak] (linear, 0..1). */
    public fun normalizePeak(targetPeak: Float = 0.999f): PcmAudio {
        val peak = peak()
        if (peak <= 0f) return PcmAudio(sampleRate, channels, samples.copyOf())
        return gain(targetPeak / peak)
    }

    /** Scales so RMS lands on [targetDbfs], never clipping past 0 dBFS. */
    public fun normalizeRms(targetDbfs: Double): PcmAudio {
        val current = rmsDbfs()
        if (current == Double.NEGATIVE_INFINITY) return PcmAudio(sampleRate, channels, samples.copyOf())
        val wanted = 10.0.pow((targetDbfs - current) / 20.0).toFloat()
        val peak = peak()
        val limited = if (peak * wanted > 1f) 1f / peak else wanted
        return gain(limited)
    }

    public fun downmixToMono(): PcmAudio {
        if (channels == 1) return PcmAudio(sampleRate, 1, samples.copyOf())
        val out = FloatArray(frameCount)
        for (frame in 0 until frameCount) {
            var sum = 0f
            for (channel in 0 until channels) sum += samples[frame * channels + channel]
            out[frame] = sum / channels
        }
        return PcmAudio(sampleRate, 1, out)
    }

    /** Stereo from mono (duplicate) or from the first two channels. */
    public fun toStereo(): PcmAudio =
        when (channels) {
            1 -> PcmAudio(sampleRate, 2, FloatArray(frameCount * 2) { samples[it / 2] })
            2 -> PcmAudio(sampleRate, 2, samples.copyOf())
            else ->
                PcmAudio(
                    sampleRate,
                    2,
                    FloatArray(frameCount * 2) { samples[it / 2 * channels + it % 2] },
                )
        }

    /** Applies a per-channel gain matrix: out[c] = sum(in[k] * matrix[c][k]). */
    public fun mix(matrix: Array<FloatArray>): PcmAudio {
        require(matrix.isNotEmpty() && matrix.all { it.size == channels }) {
            "mix matrix rows must match input channels"
        }
        val outChannels = matrix.size
        val out = FloatArray(frameCount * outChannels)
        for (frame in 0 until frameCount) {
            for (outChannel in 0 until outChannels) {
                var sum = 0f
                for (inChannel in 0 until channels) {
                    sum += samples[frame * channels + inChannel] * matrix[outChannel][inChannel]
                }
                out[frame * outChannels + outChannel] = sum
            }
        }
        return PcmAudio(sampleRate, outChannels, out)
    }

    public fun trimSilence(
        threshold: Float = 0.001f,
        keepFrames: Int = 0,
    ): PcmAudio {
        var first = 0
        var last = frameCount - 1

        fun framePeak(frame: Int): Float {
            var peak = 0f
            for (channel in 0 until channels) {
                peak = max(peak, abs(samples[frame * channels + channel]))
            }
            return peak
        }
        while (first < frameCount && framePeak(first) <= threshold) first++
        while (last >= first && framePeak(last) <= threshold) last--
        if (first > last) return PcmAudio(sampleRate, channels, FloatArray(0))
        val from = max(0, first - keepFrames)
        val to = min(frameCount - 1, last + keepFrames)
        return sliceFrames(from, to + 1)
    }

    public fun sliceFrames(
        fromFrame: Int,
        toFrameExclusive: Int,
    ): PcmAudio {
        val from = fromFrame.coerceIn(0, frameCount)
        val to = toFrameExclusive.coerceIn(from, frameCount)
        return PcmAudio(
            sampleRate,
            channels,
            samples.copyOfRange(from * channels, to * channels),
        )
    }

    public fun fadeIn(frames: Int): PcmAudio = applyFade(frames, fadeIn = true)

    public fun fadeOut(frames: Int): PcmAudio = applyFade(frames, fadeIn = false)

    private fun applyFade(
        frames: Int,
        fadeIn: Boolean,
    ): PcmAudio {
        val length = min(frames, frameCount)
        if (length <= 0) return PcmAudio(sampleRate, channels, samples.copyOf())
        val out = samples.copyOf()
        for (i in 0 until length) {
            // Raised-cosine (Hann) ramp avoids clicks at the seam.
            val t = if (length == 1) 1f else i.toFloat() / (length - 1)
            val ramp = (0.5 - 0.5 * cos(PI * t)).toFloat()
            val factor = if (fadeIn) ramp else 1f - ramp
            val frame = if (fadeIn) i else frameCount - length + i
            for (channel in 0 until channels) {
                out[frame * channels + channel] *= factor
            }
        }
        return PcmAudio(sampleRate, channels, out)
    }

    /**
     * Crossfades the tail into the head so the clip loops seamlessly; the
     * result is [frames] shorter than the input.
     */
    public fun makeLoopable(frames: Int): PcmAudio {
        val length = min(frames, frameCount / 2)
        if (length <= 0) return PcmAudio(sampleRate, channels, samples.copyOf())
        val outFrames = frameCount - length
        val out = FloatArray(outFrames * channels)
        for (frame in 0 until outFrames) {
            for (channel in 0 until channels) {
                out[frame * channels + channel] = samples[frame * channels + channel]
            }
        }
        for (i in 0 until length) {
            val t = (i + 1).toFloat() / (length + 1)
            val headWeight = (0.5 - 0.5 * cos(PI * t)).toFloat()
            val tailFrame = frameCount - length + i
            for (channel in 0 until channels) {
                val head = samples[i * channels + channel]
                val tail = samples[tailFrame * channels + channel]
                out[i * channels + channel] = tail * (1f - headWeight) + head * headWeight
            }
        }
        return PcmAudio(sampleRate, channels, out)
    }

    /** Windowed-sinc resampling with anti-aliasing when downsampling. */
    public fun resample(
        targetRate: Int,
        halfKernelWidth: Int = 16,
    ): PcmAudio {
        require(targetRate > 0) { "targetRate must be positive" }
        if (targetRate == sampleRate) return PcmAudio(sampleRate, channels, samples.copyOf())
        val ratio = targetRate.toDouble() / sampleRate
        val outFrames = max(1, (frameCount * ratio).roundToInt())
        val cutoff = min(1.0, ratio)
        val out = FloatArray(outFrames * channels)
        for (outFrame in 0 until outFrames) {
            val center = outFrame / ratio
            val start = max(0, (center - halfKernelWidth / cutoff).toInt())
            val end = min(frameCount - 1, (center + halfKernelWidth / cutoff).toInt() + 1)
            for (channel in 0 until channels) {
                var sum = 0.0
                var weightSum = 0.0
                for (inFrame in start..end) {
                    val distance = (inFrame - center) * cutoff
                    if (abs(distance) >= halfKernelWidth) continue
                    val window = 0.5 + 0.5 * cos(PI * distance / halfKernelWidth)
                    val sinc = if (abs(distance) < 1e-9) 1.0 else sin(PI * distance) / (PI * distance)
                    val weight = sinc * window * cutoff
                    sum += samples[inFrame * channels + channel] * weight
                    weightSum += weight
                }
                out[outFrame * channels + channel] =
                    if (weightSum != 0.0) (sum / weightSum).toFloat() else 0f
            }
        }
        return PcmAudio(targetRate, channels, out)
    }

    /**
     * Quantizes to 16-bit with TPDF dither (deterministic LCG, seeded), the
     * standard way to keep quiet tails from turning into distortion.
     */
    public fun toInt16Dithered(seed: Long = 0x4D413344L): ShortArray {
        var state = seed

        fun randomUnit(): Double {
            state = state * 6364136223846793005L + 1442695040888963407L
            return ((state ushr 11) and 0x1FFFFFFFFFFFFFL).toDouble() / 9007199254740992.0
        }
        return ShortArray(samples.size) { index ->
            val dither = (randomUnit() - randomUnit()) / 32768.0
            val value = (samples[index].toDouble() + dither) * 32767.0
            value.roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }

    public fun toInt16(): ShortArray = ShortArray(samples.size) { (samples[it] * 32767f).roundToInt().coerceIn(-32768, 32767).toShort() }

    /** Zero-crossing rate per channel, a cheap pitch/noise indicator. */
    public fun zeroCrossingRate(channel: Int = 0): Double {
        if (frameCount < 2) return 0.0
        var crossings = 0
        var previous = samples[channel]
        for (frame in 1 until frameCount) {
            val current = samples[frame * channels + channel]
            if ((previous < 0f && current >= 0f) || (previous >= 0f && current < 0f)) crossings++
            previous = current
        }
        return crossings.toDouble() / (frameCount - 1)
    }

    public companion object {
        public fun fromInt16(
            sampleRate: Int,
            channels: Int,
            samples: ShortArray,
        ): PcmAudio = PcmAudio(sampleRate, channels, FloatArray(samples.size) { samples[it] / 32768f })

        public fun silence(
            sampleRate: Int,
            channels: Int,
            frames: Int,
        ): PcmAudio = PcmAudio(sampleRate, channels, FloatArray(frames * channels))

        public fun sine(
            sampleRate: Int,
            channels: Int,
            frames: Int,
            frequencyHz: Double,
            amplitude: Float = 0.5f,
        ): PcmAudio =
            PcmAudio(
                sampleRate,
                channels,
                FloatArray(frames * channels) { index ->
                    val frame = index / channels
                    (amplitude * sin(2.0 * PI * frequencyHz * frame / sampleRate)).toFloat()
                },
            )
    }
}

/** Radix-2 FFT magnitude spectrum for analysis/cooking decisions. */
public object AudioSpectrum {
    public fun magnitudeSpectrum(samples: FloatArray): FloatArray {
        var size = 1
        while (size < samples.size) size = size shl 1
        val real = DoubleArray(size)
        val imaginary = DoubleArray(size)
        for (i in samples.indices) {
            // Hann window reduces spectral leakage for peak picking.
            val window = if (samples.size > 1) 0.5 - 0.5 * cos(2.0 * PI * i / (samples.size - 1)) else 1.0
            real[i] = samples[i] * window
        }
        fft(real, imaginary)
        return FloatArray(size / 2) { sqrt(real[it] * real[it] + imaginary[it] * imaginary[it]).toFloat() }
    }

    public fun dominantFrequency(
        samples: FloatArray,
        sampleRate: Int,
    ): Double {
        val spectrum = magnitudeSpectrum(samples)
        if (spectrum.isEmpty()) return 0.0
        var best = 0
        for (i in 1 until spectrum.size) {
            if (spectrum[i] > spectrum[best]) best = i
        }
        var fftSize = 1
        while (fftSize < samples.size) fftSize = fftSize shl 1
        return best.toDouble() * sampleRate / fftSize
    }

    public fun spectralCentroid(
        samples: FloatArray,
        sampleRate: Int,
    ): Double {
        val spectrum = magnitudeSpectrum(samples)
        var fftSize = 1
        while (fftSize < samples.size) fftSize = fftSize shl 1
        var weighted = 0.0
        var total = 0.0
        for (i in spectrum.indices) {
            val frequency = i.toDouble() * sampleRate / fftSize
            weighted += frequency * spectrum[i]
            total += spectrum[i]
        }
        return if (total > 0.0) weighted / total else 0.0
    }

    private fun fft(
        real: DoubleArray,
        imaginary: DoubleArray,
    ) {
        val size = real.size
        var j = 0
        for (i in 1 until size) {
            var bit = size shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                val tempReal = real[i]
                real[i] = real[j]
                real[j] = tempReal
                val tempImaginary = imaginary[i]
                imaginary[i] = imaginary[j]
                imaginary[j] = tempImaginary
            }
        }
        var length = 2
        while (length <= size) {
            val angle = -2.0 * PI / length
            val wReal = cos(angle)
            val wImaginary = sin(angle)
            for (i in 0 until size step length) {
                var currentReal = 1.0
                var currentImaginary = 0.0
                for (k in 0 until length / 2) {
                    val evenIndex = i + k
                    val oddIndex = i + k + length / 2
                    val oddReal = real[oddIndex] * currentReal - imaginary[oddIndex] * currentImaginary
                    val oddImaginary = real[oddIndex] * currentImaginary + imaginary[oddIndex] * currentReal
                    real[oddIndex] = real[evenIndex] - oddReal
                    imaginary[oddIndex] = imaginary[evenIndex] - oddImaginary
                    real[evenIndex] += oddReal
                    imaginary[evenIndex] += oddImaginary
                    val nextReal = currentReal * wReal - currentImaginary * wImaginary
                    currentImaginary = currentReal * wImaginary + currentImaginary * wReal
                    currentReal = nextReal
                }
            }
            length = length shl 1
        }
    }
}
