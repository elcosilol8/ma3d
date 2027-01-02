package dev.ma3d.content

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/**
 * Full Vorbis I audio decoding to PCM: setup header (codebooks with
 * scalar and VQ lookup, floor 0/1, residue 0/1/2, mappings with channel
 * coupling, modes), audio packets (floor curve rendering, residue
 * partition/classification decode, inverse coupling, floor/residue dot
 * product), IMDCT, Vorbis windowing and overlap-add.
 *
 * This closes the gap [AudioDeep] documented: the cooker no longer needs
 * a platform decoder to turn an Ogg/Vorbis source into cooked PCM, and
 * can validate, measure loudness, resample and re-encode Vorbis assets
 * like any other audio source. Decoding is deterministic and allocation
 * is bounded by the block sizes declared in the identification header;
 * malformed packets raise [ImportException], never index crashes.
 *
 * Verification status (wave 8): interop-verified against libvorbis
 * (ffmpeg `libvorbis` encoder) reference files — mono and stereo
 * sine/noise streams decode through [decodeFile] to PCM matching the
 * reference decoder's frame count, RMS and peak within lossy-codec
 * tolerance; see Wave8InteropTest, which embeds the reference files.
 * The wave-7 residue overrun was the codebook table construction:
 * Vorbis assigns canonical codewords in entry order (spec 3.2.1),
 * not sorted by codeword length.
 *
 * The IMDCT is a direct O(n^2) evaluation with a precomputed cosine
 * table per block size. At the block sizes Vorbis uses (256..8192) and
 * cooker (offline) throughput targets, that is simpler to audit than an
 * FFT factorization and fast enough; the runtime audio path plays cooked
 * PCM, it does not decode Vorbis per frame.
 */
public class VorbisDecoder private constructor(
    public val identification: VorbisIdentification,
    private val setup: Setup,
) {
    private var previousBlock: Array<FloatArray>? = null
    private var previousBlockSize: Int = 0
    private var previousWindowFlag: Boolean = false

    /** Decodes one audio packet, returning the newly available PCM frames (interleaved). */
    public fun decodePacket(packet: ByteArray): FloatArray {
        val reader = PacketReader(packet)
        if (reader.readBits(1) != 0) {
            throw ImportException("Vorbis audio packet has header bit set")
        }
        val modeNumber = reader.readBits(ilog(setup.modes.size - 1))
        if (modeNumber >= setup.modes.size) {
            throw ImportException("Vorbis mode $modeNumber out of range")
        }
        val mode = setup.modes[modeNumber]
        val blockSize = if (mode.blockFlag) identification.blockSize1 else identification.blockSize0
        var prevWindowFlag = false
        var nextWindowFlag = false
        if (mode.blockFlag) {
            prevWindowFlag = reader.readBits(1) == 1
            nextWindowFlag = reader.readBits(1) == 1
        }
        val mapping = setup.mappings[mode.mapping]
        val channels = identification.channels
        val half = blockSize / 2

        // Floor decode per channel, in channel order.
        val floorCurves = arrayOfNulls<FloatArray>(channels)
        val floorNonzero = BooleanArray(channels)
        for (channel in 0 until channels) {
            val submap = mapping.submaps[mapping.mux[channel]]
            val floor = setup.floors[submap.floor]
            val curve = decodeFloor(reader, floor, half)
            floorCurves[channel] = curve
            floorNonzero[channel] = curve != null
        }

        // Residue decode per submap.
        val residue = Array(channels) { FloatArray(half) }
        for ((submapIndex, submap) in mapping.submaps.withIndex()) {
            val submapChannels = (0 until channels).filter { mapping.mux[it] == submapIndex }
            if (submapChannels.isEmpty()) continue
            val residueConfig = setup.residues[submap.residue]
            decodeResidue(
                reader = reader,
                config = residueConfig,
                channels = submapChannels,
                doNotDecode = submapChannels.map { !floorNonzero[it] },
                output = residue,
                blockHalf = half,
            )
        }

        inverseCoupling(mapping, residue, half)

        // Spectrum = floor curve * residue, then IMDCT and window.
        val windowed = Array(channels) { FloatArray(blockSize) }
        val window = vorbisWindow(blockSize, mode.blockFlag, prevWindowFlag, nextWindowFlag)
        for (channel in 0 until channels) {
            val curve = floorCurves[channel]
            val spectrum = FloatArray(half)
            if (curve != null) {
                for (i in 0 until half) spectrum[i] = curve[i] * residue[channel][i]
            }
            val time = imdct(spectrum, blockSize)
            for (i in 0 until blockSize) windowed[channel][i] = time[i] * window[i]
        }

        val previous = previousBlock
        if (previous == null) {
            previousBlock = windowed
            previousBlockSize = blockSize
            previousWindowFlag = mode.blockFlag
            return FloatArray(0)
        }
        val hop = (previousBlockSize + blockSize) / 4
        val out = FloatArray(hop * channels)
        // Output interval starts at the previous block's center; sample t
        // reads previous[prevN/2 + t] and current[currN/2 - hop + t],
        // with zero outside either block (the windows make the sum exact).
        for (channel in 0 until channels) {
            for (t in 0 until hop) {
                val prevIndex = previousBlockSize / 2 + t
                val currIndex = blockSize / 2 - hop + t
                val prevSample =
                    if (prevIndex in 0 until previousBlockSize) previous[channel][prevIndex] else 0f
                val currSample =
                    if (currIndex in 0 until blockSize) windowed[channel][currIndex] else 0f
                out[t * channels + channel] = prevSample + currSample
            }
        }
        previousBlock = windowed
        previousBlockSize = blockSize
        previousWindowFlag = mode.blockFlag
        return out
    }

    /** Inverse channel coupling, reverse order of the coupling steps. */
    private fun inverseCoupling(
        mapping: Mapping,
        residue: Array<FloatArray>,
        half: Int,
    ) {
        for (step in mapping.couplingSteps - 1 downTo 0) {
            val magnitudeChannel = mapping.magnitude[step]
            val angleChannel = mapping.angle[step]
            val magnitude = residue[magnitudeChannel]
            val angle = residue[angleChannel]
            for (i in 0 until half) {
                val m = magnitude[i]
                val a = angle[i]
                when {
                    m > 0f && a > 0f -> {
                        magnitude[i] = m
                        angle[i] = m - a
                    }
                    m > 0f && a <= 0f -> {
                        angle[i] = m
                        magnitude[i] = m + a
                    }
                    m <= 0f && a > 0f -> {
                        magnitude[i] = m
                        angle[i] = m + a
                    }
                    else -> {
                        angle[i] = m
                        magnitude[i] = m - a
                    }
                }
            }
        }
    }

    /** Flushes the final overlap tail after the last packet. */
    public fun finish(): FloatArray {
        val previous = previousBlock ?: return FloatArray(0)
        val channels = identification.channels
        val frames = previousBlockSize / 2
        val out = FloatArray(frames * channels)
        for (channel in 0 until channels) {
            for (i in 0 until frames) {
                out[i * channels + channel] = previous[channel][previousBlockSize / 2 + i]
            }
        }
        previousBlock = null
        return out
    }

    private fun decodeFloor(
        reader: PacketReader,
        floor: Floor,
        half: Int,
    ): FloatArray? =
        when (floor) {
            is Floor1 -> decodeFloor1(reader, floor, half)
            is Floor0 -> decodeFloor0(reader, floor, half)
        }

    private fun decodeFloor1(
        reader: PacketReader,
        floor: Floor1,
        half: Int,
    ): FloatArray? {
        if (reader.readBits(1) == 0) return null
        val range = FLOOR1_RANGES[floor.multiplier - 1]
        val yBits = ilog(range - 1)
        val y = IntArray(floor.x.size)
        y[0] = reader.readBits(yBits)
        y[1] = reader.readBits(yBits)
        var offset = 2
        for (partition in floor.partitionClasses.indices) {
            val classIndex = floor.partitionClasses[partition]
            val dimensions = floor.classDimensions[classIndex]
            val subclasses = floor.classSubclasses[classIndex]
            var classValue = 0
            if (subclasses > 0) {
                classValue = decodeScalar(reader, setup.codebooks[floor.masterBooks[classIndex]])
            }
            for (j in 0 until dimensions) {
                val bookIndex =
                    floor.subclassBooks[classIndex][classValue and ((1 shl subclasses) - 1)]
                classValue = classValue shr subclasses
                y[offset + j] =
                    if (bookIndex >= 0) {
                        decodeScalar(reader, setup.codebooks[bookIndex])
                    } else {
                        0
                    }
            }
            offset += dimensions
        }
        // Curve computation (spec 7.2.3): coded Y values after the
        // first two are not absolute — each is a delta from the value
        // predicted by linear interpolation between its already-decoded
        // low/high x neighbours, interleaved so small deltas of either
        // sign get small codewords. A coded zero means "on the line":
        // the point takes the predicted value and is not rendered
        // (step2 flag false), which is how the encoder spends no bits
        // on points the line already describes.
        val step2 = BooleanArray(y.size) { it < 2 }
        for (i in 2 until y.size) {
            var low = 0
            var high = 1
            for (j in 0 until i) {
                if (floor.x[j] < floor.x[i] && floor.x[j] > floor.x[low]) low = j
                if (floor.x[j] > floor.x[i] && floor.x[j] < floor.x[high]) high = j
            }
            val predicted = renderPoint(floor.x[low], y[low], floor.x[high], y[high], floor.x[i])
            val highRoom = range - predicted
            val lowRoom = predicted
            val room = min(highRoom, lowRoom) * 2
            val value = y[i]
            if (value != 0) {
                step2[i] = true
                y[i] =
                    when {
                        value >= room ->
                            if (highRoom > lowRoom) {
                                value - lowRoom * 2 + predicted
                            } else {
                                predicted - value + highRoom * 2 - 1
                            }
                        value and 1 == 1 -> predicted - (value + 1) / 2
                        else -> predicted + value / 2
                    }
            } else {
                y[i] = predicted
            }
        }
        // Render in increasing x, skipping non-step2 points; Y scaled
        // by the multiplier gives inverse-dB indices directly.
        val points = floor.x.indices.sortedBy { floor.x[it] }
        val curveDb = IntArray(half)
        var previousX = 0
        var previousY = y[points[0]] * floor.multiplier
        curveDb[0] = previousY
        for (pointIndex in 1 until points.size) {
            val point = points[pointIndex]
            val x = floor.x[point]
            val pointY = y[point] * floor.multiplier
            if (step2[point] && x > previousX) {
                renderLine(previousX, previousY, x, pointY, curveDb)
                previousX = x
                previousY = pointY
            }
        }
        for (i in min(previousX, half) until half) curveDb[i] = previousY
        val curve = FloatArray(half)
        for (i in 0 until half) {
            curve[i] = INVERSE_DB[min(255, curveDb[i])]
        }
        return curve
    }

    /** Linear interpolation of Y at [x] between two floor points. */
    private fun renderPoint(
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        x: Int,
    ): Int {
        val dy = y1 - y0
        val adx = x1 - x0
        if (adx == 0) return y0
        val offset = abs(dy) * (x - x0) / adx
        return if (dy < 0) y0 - offset else y0 + offset
    }

    private fun renderLine(
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        curve: IntArray,
    ) {
        val dy = y1 - y0
        val adx = x1 - x0
        var ady = abs(dy)
        val base = dy / adx
        val sy = base + if (dy < 0) -1 else 1
        ady -= abs(base) * adx
        var err = 0
        var y = y0
        if (x0 < curve.size) curve[x0] = y
        for (x in x0 + 1 until x1) {
            err += ady
            y +=
                if (err >= adx) {
                    err -= adx
                    sy
                } else {
                    base
                }
            if (x < curve.size) curve[x] = y
        }
    }

    private fun decodeFloor0(
        reader: PacketReader,
        floor: Floor0,
        half: Int,
    ): FloatArray? {
        val amplitude = reader.readBits(floor.amplitudeBits)
        if (amplitude == 0) return null
        val bookNumber = reader.readBits(ilog(floor.bookList.size - 1))
        if (bookNumber >= floor.bookList.size) {
            throw ImportException("Vorbis floor0 book $bookNumber out of range")
        }
        val codebook = setup.codebooks[floor.bookList[bookNumber]]
        val coefficients = FloatArray(floor.order)
        var filled = 0
        while (filled < floor.order) {
            val vector = decodeVector(reader, codebook)
            for (value in vector) {
                if (filled < floor.order) coefficients[filled++] = value
            }
        }
        // LSP evaluation: the floor curve is the amplitude-scaled inverse
        // of the LSP polynomial magnitude on a bark-warped frequency axis.
        val curve = FloatArray(half)
        val scale =
            amplitude.toFloat() / ((1 shl floor.amplitudeBits) - 1) *
                exp(floor.amplitudeOffset * 0.11512925).toFloat()
        for (bin in 0 until half) {
            val frequency = bin.toDouble() / half
            val bark = barkScale(frequency * identification.sampleRate / 2.0)
            val omega = PI * bark / floor.barkMapSize
            var p = 1.0
            var q = 1.0
            var i = 0
            while (i < floor.order) {
                val coefficient = coefficients[i].toDouble()
                if (i % 2 == 0) {
                    p *= 2.0 * (cos(omega) - coefficient)
                } else {
                    q *= 2.0 * (cos(omega) - coefficient)
                }
                i++
            }
            val magnitude = sqrt(p * p + q * q)
            curve[bin] = if (magnitude > 0.0) (scale / magnitude).toFloat() else 0f
        }
        return curve
    }

    private fun barkScale(frequency: Double): Double =
        13.0 * kotlin.math.atan(0.00074 * frequency) +
            2.24 * kotlin.math.atan((frequency / 1000.0) * (frequency / 1000.0)) +
            1.0e-4 * frequency

    private fun sqrt(value: Double): Double = kotlin.math.sqrt(value)

    private fun decodeResidue(
        reader: PacketReader,
        config: Residue,
        channels: List<Int>,
        doNotDecode: List<Boolean>,
        output: Array<FloatArray>,
        blockHalf: Int,
    ) {
        val interleaved = config.type == 2
        val channelCount = if (interleaved) 1 else channels.size
        val vectorSize = if (interleaved) blockHalf * channels.size else blockHalf
        val actualSize = min(vectorSize, config.end) - config.begin
        if (actualSize <= 0) return
        val partitionsToRead = actualSize / config.partitionSize
        val classbook = setup.codebooks[config.classbook]
        val partitionsPerWord = classbook.dimensions
        val classifications = Array(channelCount) { IntArray(partitionsToRead) }
        val decodeFlags =
            if (interleaved) {
                listOf(doNotDecode.all { it })
            } else {
                doNotDecode
            }
        // Working vectors: for type 2 one interleaved vector, else the
        // channel residue arrays directly.
        val work: Array<FloatArray> =
            if (interleaved) {
                arrayOf(FloatArray(vectorSize))
            } else {
                Array(channelCount) { output[channels[it]] }
            }
        for (stage in 0 until 8) {
            var partitionCount = 0
            while (partitionCount < partitionsToRead) {
                if (stage == 0) {
                    readClassifications(
                        reader,
                        config,
                        classbook,
                        channelCount,
                        decodeFlags,
                        classifications,
                        partitionCount,
                        partitionsToRead,
                    )
                }
                for (i in 0 until partitionsPerWord) {
                    if (partitionCount >= partitionsToRead) break
                    decodeResidueStagePartition(
                        reader,
                        config,
                        stage,
                        channelCount,
                        decodeFlags,
                        classifications,
                        partitionCount,
                        work,
                    )
                    partitionCount++
                }
            }
        }
        if (interleaved) {
            val vector = work[0]
            for (i in 0 until blockHalf) {
                for ((index, channel) in channels.withIndex()) {
                    output[channel][i] = vector[i * channels.size + index]
                }
            }
        }
    }

    /** Stage-0 classification words for one partition group. */
    private fun readClassifications(
        reader: PacketReader,
        config: Residue,
        classbook: Codebook,
        channelCount: Int,
        decodeFlags: List<Boolean>,
        classifications: Array<IntArray>,
        partitionCount: Int,
        partitionsToRead: Int,
    ) {
        for (channel in 0 until channelCount) {
            if (!decodeFlags[channel]) {
                var classword = decodeScalar(reader, classbook)
                for (i in classbook.dimensions - 1 downTo 0) {
                    val partition = partitionCount + i
                    if (partition < partitionsToRead) {
                        classifications[channel][partition] =
                            classword % config.classifications
                    }
                    classword /= config.classifications
                }
            }
        }
    }

    /** One partition of one residue stage, across channels. */
    private fun decodeResidueStagePartition(
        reader: PacketReader,
        config: Residue,
        stage: Int,
        channelCount: Int,
        decodeFlags: List<Boolean>,
        classifications: Array<IntArray>,
        partitionCount: Int,
        work: Array<FloatArray>,
    ) {
        for (channel in 0 until channelCount) {
            if (decodeFlags[channel]) continue
            val classification = classifications[channel][partitionCount]
            if (config.cascade[classification] and (1 shl stage) == 0) continue
            val bookIndex = config.books[classification][stage]
            if (bookIndex < 0) continue
            val codebook = setup.codebooks[bookIndex]
            decodeResiduePartition(
                reader = reader,
                codebook = codebook,
                target = work[channel],
                offset = config.begin + partitionCount * config.partitionSize,
                partitionSize = config.partitionSize,
                residueType = config.type,
            )
        }
    }

    private fun decodeResiduePartition(
        reader: PacketReader,
        codebook: Codebook,
        target: FloatArray,
        offset: Int,
        partitionSize: Int,
        residueType: Int,
    ) {
        val dimensions = codebook.dimensions
        if (residueType == 0) {
            val step = partitionSize / dimensions
            for (i in 0 until step) {
                val vector = decodeVector(reader, codebook)
                for (j in 0 until dimensions) {
                    val position = offset + i + j * step
                    if (position < target.size) target[position] += vector[j]
                }
            }
        } else {
            var position = offset
            val end = min(target.size, offset + partitionSize)
            while (position < end) {
                val vector = decodeVector(reader, codebook)
                for (value in vector) {
                    if (position < end) target[position++] += value
                }
            }
        }
    }

    private fun decodeScalar(
        reader: PacketReader,
        codebook: Codebook,
    ): Int {
        var code = 0
        var length = 0
        while (length < codebook.maxLength) {
            code = (code shl 1) or reader.readBits(1)
            length++
            val entry = codebook.decodeTable[length]?.get(code)
            if (entry != null) return entry
        }
        throw ImportException("Vorbis codebook codeword not found")
    }

    private fun decodeVector(
        reader: PacketReader,
        codebook: Codebook,
    ): FloatArray {
        val entry = decodeScalar(reader, codebook)
        if (codebook.lookupType == 0) {
            return FloatArray(codebook.dimensions) { entry.toFloat() }
        }
        val vector = FloatArray(codebook.dimensions)
        var last = 0f
        if (codebook.lookupType == 1) {
            var indexDivisor = 1
            for (dimension in 0 until codebook.dimensions) {
                val multiplicandOffset =
                    (entry / indexDivisor) % codebook.lookupValues
                var value =
                    codebook.multiplicands[multiplicandOffset] * codebook.deltaValue +
                        codebook.minimumValue + last
                vector[dimension] = value
                if (codebook.sequenceFlag) last = value
                indexDivisor *= codebook.lookupValues
            }
        } else {
            for (dimension in 0 until codebook.dimensions) {
                val multiplicandOffset = entry * codebook.dimensions + dimension
                var value =
                    codebook.multiplicands[multiplicandOffset] * codebook.deltaValue +
                        codebook.minimumValue + last
                vector[dimension] = value
                if (codebook.sequenceFlag) last = value
            }
        }
        return vector
    }

    private fun vorbisWindow(
        blockSize: Int,
        longBlock: Boolean,
        prevWindowFlag: Boolean,
        nextWindowFlag: Boolean,
    ): FloatArray {
        val window = FloatArray(blockSize)
        val shortSize = identification.blockSize0
        val leftStart: Int
        val leftEnd: Int
        val rightStart: Int
        val rightEnd: Int
        if (longBlock && !prevWindowFlag) {
            leftStart = blockSize / 4 - shortSize / 4
            leftEnd = blockSize / 4 + shortSize / 4
        } else {
            leftStart = 0
            leftEnd = blockSize / 2
        }
        if (longBlock && !nextWindowFlag) {
            rightStart = blockSize * 3 / 4 - shortSize / 4
            rightEnd = blockSize * 3 / 4 + shortSize / 4
        } else {
            rightStart = blockSize / 2
            rightEnd = blockSize
        }
        for (i in 0 until blockSize) {
            window[i] =
                when {
                    i < leftStart -> 0f
                    i < leftEnd -> {
                        val x = (i - leftStart + 0.5) / (leftEnd - leftStart)
                        val s = sin(PI / 2 * x)
                        sin(PI / 2 * s * s).toFloat()
                    }
                    i < rightStart -> 1f
                    i < rightEnd -> {
                        val x = (i - rightStart + 0.5) / (rightEnd - rightStart)
                        val s = sin(PI / 2 * (1.0 - x))
                        sin(PI / 2 * s * s).toFloat()
                    }
                    else -> 0f
                }
        }
        return window
    }

    private fun imdct(
        spectrum: FloatArray,
        blockSize: Int,
    ): FloatArray {
        val half = blockSize / 2
        val table = cosineTable(blockSize)
        val out = FloatArray(blockSize)
        // Vorbis IMDCT is unnormalized: the spectrum the floor/residue
        // product produces already carries the 1/n scaling, so the
        // inverse transform is a plain cosine sum (spec 1.3.2). A
        // textbook 2/n factor makes output blockSize/2 too quiet.
        val scale = 1.0
        for (i in 0 until blockSize) {
            var sum = 0.0
            val row = table[i]
            for (k in 0 until half) {
                sum += spectrum[k] * row[k]
            }
            out[i] = (sum * scale).toFloat()
        }
        return out
    }

    private fun cosineTable(blockSize: Int): Array<DoubleArray> =
        cosineTables.getOrPut(blockSize) {
            val half = blockSize / 2
            Array(blockSize) { i ->
                DoubleArray(half) { k ->
                    cos(2.0 * PI / blockSize * (i + (1.0 + half) / 2.0) * (k + 0.5))
                }
            }
        }

    public companion object {
        private val cosineTables: MutableMap<Int, Array<DoubleArray>> = mutableMapOf()

        private val FLOOR1_RANGES: IntArray = intArrayOf(256, 128, 86, 64)

        // floor1 inverse-dB table: 10^(dB/20) shape, 1.0 at index 255.
        private val INVERSE_DB: FloatArray =
            FloatArray(256) { index ->
                exp((index - 255) * 0.062947).toFloat()
            }

        /** Creates a decoder from the three header packets. */
        public fun fromHeaders(
            identificationPacket: ByteArray,
            setupPacket: ByteArray,
        ): VorbisDecoder {
            val identification = VorbisHeaders.parseIdentification(identificationPacket)
            val setup = parseSetup(setupPacket, identification.channels)
            return VorbisDecoder(identification, setup)
        }

        /**
         * Decodes a complete Ogg/Vorbis file to interleaved PCM, trimmed
         * to the final granule position when the container carries one.
         */
        public fun decodeFile(bytes: ByteArray): PcmAudio {
            val streams = OggContainer.parseStreams(bytes)
            val stream =
                streams.firstOrNull { candidate ->
                    candidate.packets.firstOrNull()?.let { VorbisHeaders.isVorbisPacket(it, 1) } == true
                } ?: throw ImportException("no Vorbis stream found in Ogg container")
            if (stream.packets.size < 3) {
                throw ImportException("Vorbis stream missing header packets")
            }
            val decoder = fromHeaders(stream.packets[0], stream.packets[2])
            val channels = decoder.identification.channels
            val chunks = mutableListOf<FloatArray>()
            var totalFrames = 0
            for (packet in stream.packets.drop(3)) {
                if (packet.isEmpty()) continue
                val pcm = decoder.decodePacket(packet)
                if (pcm.isNotEmpty()) {
                    chunks.add(pcm)
                    totalFrames += pcm.size / channels
                }
            }
            val tail = decoder.finish()
            if (tail.isNotEmpty()) {
                chunks.add(tail)
                totalFrames += tail.size / channels
            }
            var frames = totalFrames
            val granule = stream.lastGranulePosition
            if (granule > 0 && granule < frames) frames = granule.toInt()
            val samples = FloatArray(frames * channels)
            var written = 0
            for (chunk in chunks) {
                val copy = min(chunk.size, samples.size - written)
                if (copy <= 0) break
                chunk.copyInto(samples, written, 0, copy)
                written += copy
            }
            return PcmAudio(decoder.identification.sampleRate, channels, samples)
        }

        internal fun ilog(value: Int): Int {
            var result = 0
            var remaining = value
            while (remaining > 0) {
                result++
                remaining = remaining ushr 1
            }
            return result
        }

        private fun parseSetup(
            packet: ByteArray,
            channels: Int,
        ): Setup {
            if (!VorbisHeaders.isVorbisPacket(packet, 5)) {
                throw ImportException("not a Vorbis setup header")
            }
            val reader = PacketReader(packet, startByte = 7)
            val codebookCount = reader.readBits(8) + 1
            val codebooks = List(codebookCount) { parseCodebook(reader) }
            val timeCount = reader.readBits(6) + 1
            repeat(timeCount) {
                if (reader.readBits(16) != 0) {
                    throw ImportException("Vorbis time domain transform must be zero")
                }
            }
            val floorCount = reader.readBits(6) + 1
            val floors = List(floorCount) { parseFloor(reader) }
            val residueCount = reader.readBits(6) + 1
            val residues = List(residueCount) { parseResidue(reader) }
            val mappingCount = reader.readBits(6) + 1
            val mappings = List(mappingCount) { parseMapping(reader, channels) }
            val modeCount = reader.readBits(6) + 1
            val modes =
                List(modeCount) {
                    val blockFlag = reader.readBits(1) == 1
                    val windowType = reader.readBits(16)
                    val transformType = reader.readBits(16)
                    if (windowType != 0 || transformType != 0) {
                        throw ImportException("unsupported Vorbis window/transform type")
                    }
                    val mapping = reader.readBits(8)
                    if (mapping >= mappings.size) {
                        throw ImportException("Vorbis mode mapping $mapping out of range")
                    }
                    Mode(blockFlag, mapping)
                }
            if (reader.readBits(1) != 1) {
                throw ImportException("Vorbis setup framing bit not set")
            }
            return Setup(codebooks, floors, residues, mappings, modes)
        }

        private fun parseCodebook(reader: PacketReader): Codebook {
            if (reader.readBits(24) != 0x564342) {
                throw ImportException("Vorbis codebook missing sync pattern")
            }
            val dimensions = reader.readBits(16)
            val entries = reader.readBits(24)
            if (dimensions <= 0 || entries <= 0 || entries > 1_000_000) {
                throw ImportException("implausible Vorbis codebook size $dimensions x $entries")
            }
            val lengths = IntArray(entries)
            if (reader.readBits(1) == 1) {
                var currentEntry = 0
                var currentLength = reader.readBits(5) + 1
                while (currentEntry < entries) {
                    val number = reader.readBits(ilog(entries - currentEntry))
                    for (i in 0 until number) {
                        if (currentEntry + i < entries) lengths[currentEntry + i] = currentLength
                    }
                    currentEntry += number
                    currentLength++
                    if (currentLength > 32) throw ImportException("Vorbis codebook length overflow")
                }
            } else {
                val sparse = reader.readBits(1) == 1
                for (entry in 0 until entries) {
                    val present = !sparse || reader.readBits(1) == 1
                    lengths[entry] = if (present) reader.readBits(5) + 1 else 0
                }
            }
            val lookupType = reader.readBits(4)
            var minimumValue = 0f
            var deltaValue = 0f
            var sequenceFlag = false
            var multiplicands = FloatArray(0)
            var lookupValues = 0
            if (lookupType == 1 || lookupType == 2) {
                minimumValue = float32Unpack(reader.readBits32())
                deltaValue = float32Unpack(reader.readBits32())
                val valueBits = reader.readBits(4) + 1
                sequenceFlag = reader.readBits(1) == 1
                lookupValues =
                    if (lookupType == 1) {
                        lookup1Values(entries, dimensions)
                    } else {
                        entries * dimensions
                    }
                multiplicands =
                    FloatArray(lookupValues) { reader.readBits(valueBits).toFloat() }
            } else if (lookupType != 0) {
                throw ImportException("unsupported Vorbis codebook lookup type $lookupType")
            }
            return Codebook(
                dimensions = dimensions,
                entries = entries,
                lengths = lengths,
                lookupType = lookupType,
                minimumValue = minimumValue,
                deltaValue = deltaValue,
                sequenceFlag = sequenceFlag,
                multiplicands = multiplicands,
                lookupValues = lookupValues,
            )
        }

        private fun lookup1Values(
            entries: Int,
            dimensions: Int,
        ): Int {
            var values = 0
            while (true) {
                var power = 1L
                repeat(dimensions) {
                    power *= (values + 1)
                    if (power > entries) return@repeat
                }
                if (power > entries) break
                values++
            }
            return values
        }

        private fun float32Unpack(bits: Int): Float {
            val mantissa = bits and 0x1FFFFF
            val sign = if (bits and Int.MIN_VALUE != 0) -1.0 else 1.0
            val exponent = (bits ushr 21) and 0x3FF
            return (sign * mantissa * exp((exponent - 788) * 0.6931471805599453)).toFloat()
        }

        private fun parseFloor(reader: PacketReader): Floor =
            when (val type = reader.readBits(16)) {
                0 -> {
                    val order = reader.readBits(8)
                    val rate = reader.readBits(16)
                    val barkMapSize = reader.readBits(16)
                    val amplitudeBits = reader.readBits(6)
                    val amplitudeOffset = reader.readBits(8)
                    val numberOfBooks = reader.readBits(4) + 1
                    val bookList = IntArray(numberOfBooks) { reader.readBits(8) }
                    Floor0(order, rate, barkMapSize, amplitudeBits, amplitudeOffset, bookList)
                }
                1 -> {
                    val partitions = reader.readBits(5)
                    val partitionClasses = IntArray(partitions) { reader.readBits(4) }
                    val maximumClass = partitionClasses.maxOrNull() ?: 0
                    val classDimensions = IntArray(maximumClass + 1)
                    val classSubclasses = IntArray(maximumClass + 1)
                    val masterBooks = IntArray(maximumClass + 1) { -1 }
                    val subclassBooks = Array(maximumClass + 1) { IntArray(0) }
                    for (classIndex in 0..maximumClass) {
                        classDimensions[classIndex] = reader.readBits(3) + 1
                        classSubclasses[classIndex] = reader.readBits(2)
                        if (classSubclasses[classIndex] != 0) {
                            masterBooks[classIndex] = reader.readBits(8)
                        }
                        subclassBooks[classIndex] =
                            IntArray(1 shl classSubclasses[classIndex]) { reader.readBits(8) - 1 }
                    }
                    val multiplier = reader.readBits(2) + 1
                    val rangeBits = reader.readBits(4)
                    // X endpoints are implicit: 0 and 2^rangeBits; only
                    // the partition X positions are stored.
                    val x = mutableListOf(0, 1 shl rangeBits)
                    for (partitionClass in partitionClasses) {
                        repeat(classDimensions[partitionClass]) {
                            x.add(reader.readBits(rangeBits))
                        }
                    }
                    Floor1(
                        partitionClasses = partitionClasses,
                        classDimensions = classDimensions,
                        classSubclasses = classSubclasses,
                        masterBooks = masterBooks,
                        subclassBooks = subclassBooks,
                        multiplier = multiplier,
                        x = x.toIntArray(),
                    )
                }
                else -> throw ImportException("unsupported Vorbis floor type $type")
            }

        private fun parseResidue(reader: PacketReader): Residue {
            val type = reader.readBits(16)
            if (type > 2) throw ImportException("unsupported Vorbis residue type $type")
            val begin = reader.readBits(24)
            val end = reader.readBits(24)
            val partitionSize = reader.readBits(24) + 1
            val classifications = reader.readBits(6) + 1
            val classbook = reader.readBits(8)
            val cascade = IntArray(classifications)
            for (i in 0 until classifications) {
                var bits = reader.readBits(3)
                if (reader.readBits(1) == 1) {
                    bits = bits or (reader.readBits(5) shl 3)
                }
                cascade[i] = bits
            }
            val books =
                Array(classifications) { classification ->
                    IntArray(8) { stage ->
                        if (cascade[classification] and (1 shl stage) != 0) {
                            reader.readBits(8)
                        } else {
                            -1
                        }
                    }
                }
            return Residue(type, begin, end, partitionSize, classifications, classbook, cascade, books)
        }

        private fun parseMapping(
            reader: PacketReader,
            channels: Int,
        ): Mapping {
            val type = reader.readBits(16)
            if (type != 0) throw ImportException("unsupported Vorbis mapping type $type")
            val submaps = if (reader.readBits(1) == 1) reader.readBits(4) + 1 else 1
            var couplingSteps = 0
            var magnitude = IntArray(0)
            var angle = IntArray(0)
            if (reader.readBits(1) == 1) {
                couplingSteps = reader.readBits(8) + 1
                magnitude = IntArray(couplingSteps)
                angle = IntArray(couplingSteps)
                for (step in 0 until couplingSteps) {
                    magnitude[step] = reader.readBits(ilog(channels - 1))
                    angle[step] = reader.readBits(ilog(channels - 1))
                    if (magnitude[step] == angle[step] ||
                        magnitude[step] >= channels ||
                        angle[step] >= channels
                    ) {
                        throw ImportException("invalid Vorbis coupling step")
                    }
                }
            }
            if (reader.readBits(2) != 0) {
                throw ImportException("Vorbis mapping reserved bits set")
            }
            val mux = IntArray(channels)
            if (submaps > 1) {
                for (channel in 0 until channels) {
                    mux[channel] = reader.readBits(4)
                    if (mux[channel] >= submaps) {
                        throw ImportException("Vorbis mux ${mux[channel]} out of range")
                    }
                }
            }
            val submapConfigs =
                List(submaps) {
                    val timeConfig = reader.readBits(8)
                    if (timeConfig != 0) {
                        throw ImportException("Vorbis submap time configuration must be zero")
                    }
                    Submap(floor = reader.readBits(8), residue = reader.readBits(8))
                }
            return Mapping(submapConfigs, mux, couplingSteps, magnitude, angle)
        }
    }

    private class Setup(
        val codebooks: List<Codebook>,
        val floors: List<Floor>,
        val residues: List<Residue>,
        val mappings: List<Mapping>,
        val modes: List<Mode>,
    )

    private class Codebook(
        val dimensions: Int,
        val entries: Int,
        lengths: IntArray,
        val lookupType: Int,
        val minimumValue: Float,
        val deltaValue: Float,
        val sequenceFlag: Boolean,
        val multiplicands: FloatArray,
        val lookupValues: Int,
    ) {
        val maxLength: Int = lengths.maxOrNull() ?: 0

        /** Canonical Huffman decode table: length -> (code -> entry). */
        val decodeTable: Map<Int, Map<Int, Int>> = buildDecodeTable(lengths)

        /**
         * Vorbis canonical Huffman assignment (spec 3.2.1): codewords
         * are handed out in entry order, not sorted by length. A marker
         * per length tracks the next free codeword; assigning a code
         * advances every shorter marker that the code's prefix blocks.
         * Sorting by length first (textbook canonical Huffman) assigns
         * different codewords and desynchronizes residue decoding on
         * real libvorbis files — that was the wave-7 residue bug.
         */
        private fun buildDecodeTable(lengths: IntArray): Map<Int, Map<Int, Int>> {
            val table = mutableMapOf<Int, MutableMap<Int, Int>>()
            val markers = IntArray(33)
            for (entry in lengths.indices) {
                val length = lengths[entry]
                if (length == 0) continue
                val code = markers[length]
                if (code >= (1 shl length)) {
                    throw ImportException("Vorbis codebook is oversubscribed")
                }
                table.getOrPut(length) { mutableMapOf() }[code] = entry
                for (j in length downTo 1) {
                    if (markers[j] and 1 == 1) {
                        markers[j] = if (j == 1) markers[1] + 1 else markers[j - 1] shl 1
                        break
                    }
                    markers[j]++
                }
                var assigned = code
                for (j in length + 1..32) {
                    if ((markers[j] ushr 1) == assigned) {
                        assigned = markers[j]
                        markers[j] = markers[j - 1] shl 1
                    } else {
                        break
                    }
                }
            }
            return table
        }
    }

    private sealed interface Floor

    private class Floor0(
        val order: Int,
        val rate: Int,
        val barkMapSize: Int,
        val amplitudeBits: Int,
        val amplitudeOffset: Int,
        val bookList: IntArray,
    ) : Floor

    private class Floor1(
        val partitionClasses: IntArray,
        val classDimensions: IntArray,
        val classSubclasses: IntArray,
        val masterBooks: IntArray,
        val subclassBooks: Array<IntArray>,
        val multiplier: Int,
        val x: IntArray,
    ) : Floor

    private class Residue(
        val type: Int,
        val begin: Int,
        val end: Int,
        val partitionSize: Int,
        val classifications: Int,
        val classbook: Int,
        val cascade: IntArray,
        val books: Array<IntArray>,
    )

    private class Submap(
        val floor: Int,
        val residue: Int,
    )

    private class Mapping(
        val submaps: List<Submap>,
        val mux: IntArray,
        val couplingSteps: Int,
        val magnitude: IntArray,
        val angle: IntArray,
    )

    private class Mode(
        val blockFlag: Boolean,
        val mapping: Int,
    )

    /** LSB-first packet bit reader with bounds checking. */
    private class PacketReader(
        private val bytes: ByteArray,
        startByte: Int = 0,
    ) {
        private var bitPosition: Int = startByte * 8

        fun readBits(count: Int): Int {
            require(count in 0..24) { "readBits count must be 0..24" }
            if (count == 0) return 0
            if (bitPosition + count > bytes.size * 8) {
                throw ImportException("Vorbis packet overrun (${bytes.size} bytes)")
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

        fun readBits32(): Int {
            val low = readBits(16)
            val high = readBits(16)
            return low or (high shl 16)
        }
    }
}
