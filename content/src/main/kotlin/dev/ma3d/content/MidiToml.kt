package dev.ma3d.content

import dev.ma3d.assets.BinaryReader
import dev.ma3d.assets.BinaryWriter
import kotlin.math.pow

/** Standard MIDI File (SMF) parser: tracks, channel events, meta, tempo map. */
public data class MidiEvent(
    public val tick: Long,
    public val type: Int,
    public val channel: Int,
    public val data1: Int,
    public val data2: Int,
)

public data class MidiTempoChange(
    public val tick: Long,
    public val microsecondsPerQuarter: Int,
)

public class MidiFile(
    public val format: Int,
    public val ticksPerQuarter: Int,
    public val tracks: List<List<MidiEvent>>,
    public val tempoChanges: List<MidiTempoChange>,
    public val trackNames: List<String>,
) {
    /** Converts an absolute tick to seconds through the tempo map. */
    public fun tickToSeconds(tick: Long): Double {
        var seconds = 0.0
        var currentTick = 0L
        var currentTempo = 500000
        val sorted = tempoChanges.sortedBy { it.tick }
        for (change in sorted) {
            if (change.tick > tick) break
            seconds += (change.tick - currentTick).toDouble() *
                currentTempo / ticksPerQuarter / 1e6
            currentTick = change.tick
            currentTempo = change.microsecondsPerQuarter
        }
        seconds += (tick - currentTick).toDouble() * currentTempo / ticksPerQuarter / 1e6
        return seconds
    }

    public fun noteEvents(): List<MidiEvent> = tracks.flatten().filter { it.type == 0x90 || it.type == 0x80 }

    public fun durationTicks(): Long = tracks.maxOfOrNull { track -> track.maxOfOrNull { it.tick } ?: 0L } ?: 0L
}

public object MidiParser {
    public fun parse(bytes: ByteArray): MidiFile {
        val reader = BinaryReader(bytes)
        val magic = reader.readBytes(4).decodeToString()
        if (magic != "MThd") throw ImportException("not a MIDI file (magic $magic)")
        val headerLength = reader.readIntBE()
        if (headerLength < 6) throw ImportException("MIDI header too short")
        val format = reader.readShortBE()
        val trackCount = reader.readShortBE()
        val division = reader.readShortBE()
        if (division and 0x8000 != 0) {
            throw ImportException("SMPTE time division MIDI is not supported")
        }
        reader.skip(headerLength - 6)
        val tracks = mutableListOf<List<MidiEvent>>()
        val tempoChanges = mutableListOf<MidiTempoChange>()
        val trackNames = mutableListOf<String>()
        repeat(trackCount) {
            val trackMagic = reader.readBytes(4).decodeToString()
            if (trackMagic != "MTrk") throw ImportException("expected MTrk chunk, got $trackMagic")
            val trackLength = reader.readIntBE()
            val trackEnd = reader.offset + trackLength
            val events = mutableListOf<MidiEvent>()
            var tick = 0L
            var runningStatus = 0
            var trackName = ""
            while (reader.offset < trackEnd) {
                tick += readVariableLength(reader)
                var status = reader.peekByte()
                if (status and 0x80 != 0) {
                    reader.readByte()
                    if (status < 0xF0) runningStatus = status
                } else {
                    status = runningStatus
                    if (status == 0) throw ImportException("MIDI running status without prior status")
                }
                when {
                    status == 0xFF -> {
                        val metaType = reader.readByte()
                        val length = readVariableLength(reader).toInt()
                        val data = reader.readBytes(length)
                        when (metaType) {
                            0x51 -> {
                                if (length == 3) {
                                    val tempo =
                                        ((data[0].toInt() and 0xFF) shl 16) or
                                            ((data[1].toInt() and 0xFF) shl 8) or
                                            (data[2].toInt() and 0xFF)
                                    tempoChanges.add(MidiTempoChange(tick, tempo))
                                }
                            }
                            0x03 -> trackName = data.decodeToString()
                        }
                        if (metaType == 0x2F) break
                    }
                    status == 0xF0 || status == 0xF7 -> {
                        val length = readVariableLength(reader).toInt()
                        reader.skip(length)
                    }
                    else -> {
                        val type = status and 0xF0
                        val channel = status and 0x0F
                        val data1 = reader.readByte() and 0x7F
                        val data2 =
                            if (type == 0xC0 || type == 0xD0) {
                                0
                            } else {
                                reader.readByte() and 0x7F
                            }
                        val effectiveType = if (type == 0x90 && data2 == 0) 0x80 else type
                        events.add(MidiEvent(tick, effectiveType, channel, data1, data2))
                    }
                }
            }
            if (reader.offset < trackEnd) reader.skip(trackEnd - reader.offset)
            tracks.add(events)
            trackNames.add(trackName)
        }
        return MidiFile(format, division, tracks, tempoChanges, trackNames)
    }

    private fun readVariableLength(reader: BinaryReader): Long {
        var value = 0L
        repeat(4) {
            val byte = reader.readByte()
            value = (value shl 7) or (byte and 0x7F).toLong()
            if (byte and 0x80 == 0) return value
        }
        throw ImportException("MIDI variable-length quantity too long")
    }

    /** Writes a format-0 MIDI file from note events. */
    public fun write(
        events: List<MidiEvent>,
        ticksPerQuarter: Int = 480,
        tempoMicroseconds: Int = 500000,
    ): ByteArray {
        val trackWriter = BinaryWriter()

        fun writeVariableLength(value: Long) {
            var remaining = value
            val stack = mutableListOf<Int>()
            stack.add((remaining and 0x7F).toInt())
            remaining = remaining shr 7
            while (remaining > 0) {
                stack.add(((remaining and 0x7F) or 0x80).toInt())
                remaining = remaining shr 7
            }
            for (byte in stack.asReversed()) trackWriter.writeByte(byte)
        }
        writeVariableLength(0)
        trackWriter.writeByte(0xFF)
        trackWriter.writeByte(0x51)
        trackWriter.writeByte(3)
        trackWriter.writeByte(tempoMicroseconds shr 16)
        trackWriter.writeByte(tempoMicroseconds shr 8)
        trackWriter.writeByte(tempoMicroseconds)
        var previousTick = 0L
        for (event in events.sortedBy { it.tick }) {
            writeVariableLength(event.tick - previousTick)
            previousTick = event.tick
            trackWriter.writeByte(event.type or event.channel)
            trackWriter.writeByte(event.data1)
            if (event.type != 0xC0 && event.type != 0xD0) {
                trackWriter.writeByte(event.data2)
            }
        }
        writeVariableLength(0)
        trackWriter.writeByte(0xFF)
        trackWriter.writeByte(0x2F)
        trackWriter.writeByte(0)
        val trackBytes = trackWriter.toByteArray()
        val writer = BinaryWriter()
        writer.writeBytes("MThd".encodeToByteArray())
        writer.writeIntBE(6)
        writer.writeShortBE(0)
        writer.writeShortBE(1)
        writer.writeShortBE(ticksPerQuarter)
        writer.writeBytes("MTrk".encodeToByteArray())
        writer.writeIntBE(trackBytes.size)
        writer.writeBytes(trackBytes)
        return writer.toByteArray()
    }

    public fun noteName(midiNote: Int): String {
        val names = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
        return names[midiNote % 12] + (midiNote / 12 - 1)
    }

    public fun noteFrequency(midiNote: Int): Double = 440.0 * 2.0.pow((midiNote - 69) / 12.0)
}

/**
 * TOML subset parser covering the constructs Ma3d config files use:
 * key/value pairs, tables, arrays of tables, strings (basic/literal,
 * multiline), integers (dec/hex/oct/bin, underscores), floats, booleans,
 * arrays and inline tables. Values map onto the JSON value model.
 */
public object TomlParser {
    public fun parse(text: String): JsonValue.JsonObject {
        val root = LinkedHashMap<String, JsonValue>()
        var currentTable: MutableMap<String, JsonValue> = root
        val lines = logicalLines(text)
        for ((lineNumber, rawLine) in lines) {
            val line = stripComment(rawLine).trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("[[") && line.endsWith("]]") -> {
                    val path = parseKeyPath(line.substring(2, line.length - 2).trim())
                    val parent = navigate(root, path.dropLast(1), lineNumber)
                    val key = path[path.size - 1]
                    val existing = parent[key]
                    val array =
                        when (existing) {
                            null -> {
                                val created = mutableListOf<JsonValue>()
                                parent[key] = JsonValue.JsonArray(created)
                                created
                            }
                            is JsonValue.JsonArray -> {
                                @Suppress("UNCHECKED_CAST")
                                existing.elements as MutableList<JsonValue>
                            }
                            else -> throw ImportException(
                                "line $lineNumber: $key is not an array of tables",
                            )
                        }
                    val table = LinkedHashMap<String, JsonValue>()
                    array.add(JsonValue.JsonObject(table))
                    currentTable = table
                }
                line.startsWith("[") && line.endsWith("]") -> {
                    val path = parseKeyPath(line.substring(1, line.length - 1).trim())
                    currentTable = navigate(root, path, lineNumber)
                }
                else -> {
                    val separator =
                        findKeyValueSeparator(line)
                            ?: throw ImportException("line $lineNumber: expected key = value")
                    val keyPath = parseKeyPath(line.substring(0, separator).trim())
                    val valueText = line.substring(separator + 1).trim()
                    val target = navigate(currentTable, keyPath.dropLast(1), lineNumber)
                    val key = keyPath[keyPath.size - 1]
                    if (key in target) {
                        throw ImportException("line $lineNumber: duplicate key $key")
                    }
                    target[key] = parseValue(valueText, lineNumber)
                }
            }
        }
        return JsonValue.JsonObject(root)
    }

    private fun logicalLines(text: String): List<Pair<Int, String>> {
        val result = mutableListOf<Pair<Int, String>>()
        val physical = text.lines()
        var i = 0
        while (i < physical.size) {
            val startLine = i + 1
            var line = physical[i]
            while (bracketDepth(line) > 0 && i + 1 < physical.size) {
                i++
                line += "\n" + physical[i]
            }
            result.add(startLine to line)
            i++
        }
        return result
    }

    private fun bracketDepth(line: String): Int {
        var depth = 0
        var inString = false
        var quote = ' '
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                inString -> {
                    if (c == quote && (quote == '\'' || i == 0 || line[i - 1] != '\\')) {
                        inString = false
                    }
                }
                c == '"' || c == '\'' -> {
                    inString = true
                    quote = c
                }
                c == '[' || c == '{' -> depth++
                c == ']' || c == '}' -> depth--
                c == '#' -> return depth
            }
            i++
        }
        return depth
    }

    private fun stripComment(line: String): String {
        var inString = false
        var quote = ' '
        for (i in line.indices) {
            val c = line[i]
            when {
                inString -> {
                    if (c == quote && (quote == '\'' || i == 0 || line[i - 1] != '\\')) {
                        inString = false
                    }
                }
                c == '"' || c == '\'' -> {
                    inString = true
                    quote = c
                }
                c == '#' -> return line.substring(0, i)
            }
        }
        return line
    }

    private fun findKeyValueSeparator(line: String): Int? {
        var inString = false
        var quote = ' '
        for (i in line.indices) {
            val c = line[i]
            when {
                inString -> if (c == quote) inString = false
                c == '"' || c == '\'' -> {
                    inString = true
                    quote = c
                }
                c == '=' -> return i
            }
        }
        return null
    }

    private fun parseKeyPath(text: String): List<String> {
        val result = mutableListOf<String>()
        var i = 0
        while (i < text.length) {
            while (i < text.length && text[i].isWhitespace()) i++
            if (i >= text.length) break
            if (text[i] == '"' || text[i] == '\'') {
                val quote = text[i]
                val end = text.indexOf(quote, i + 1)
                if (end < 0) throw ImportException("unterminated quoted TOML key")
                result.add(text.substring(i + 1, end))
                i = end + 1
            } else {
                val start = i
                while (i < text.length && text[i] != '.') i++
                result.add(text.substring(start, i).trim())
            }
            while (i < text.length && text[i].isWhitespace()) i++
            if (i < text.length && text[i] == '.') i++
        }
        if (result.isEmpty()) throw ImportException("empty TOML key")
        return result
    }

    @Suppress("UNCHECKED_CAST")
    private fun navigate(
        root: MutableMap<String, JsonValue>,
        path: List<String>,
        lineNumber: Int,
    ): MutableMap<String, JsonValue> {
        var current = root
        for (key in path) {
            val existing = current[key]
            current =
                when (existing) {
                    null -> {
                        val created = LinkedHashMap<String, JsonValue>()
                        current[key] = JsonValue.JsonObject(created)
                        created
                    }
                    is JsonValue.JsonObject -> existing.members as MutableMap<String, JsonValue>
                    is JsonValue.JsonArray -> {
                        val last =
                            existing.elements.lastOrNull() as? JsonValue.JsonObject
                                ?: throw ImportException("line $lineNumber: cannot navigate into $key")
                        last.members as MutableMap<String, JsonValue>
                    }
                    else -> throw ImportException("line $lineNumber: $key is not a table")
                }
        }
        return current
    }

    private fun parseValue(
        text: String,
        lineNumber: Int,
    ): JsonValue {
        val trimmed = text.trim()
        return when {
            trimmed.startsWith("\"\"\"") && trimmed.endsWith("\"\"\"") && trimmed.length >= 6 ->
                JsonValue.JsonString(unescapeBasic(trimmed.substring(3, trimmed.length - 3)))
            trimmed.startsWith("'''") && trimmed.endsWith("'''") && trimmed.length >= 6 ->
                JsonValue.JsonString(trimmed.substring(3, trimmed.length - 3))
            trimmed.startsWith("\"") && trimmed.endsWith("\"") && trimmed.length >= 2 ->
                JsonValue.JsonString(unescapeBasic(trimmed.substring(1, trimmed.length - 1)))
            trimmed.startsWith("'") && trimmed.endsWith("'") && trimmed.length >= 2 ->
                JsonValue.JsonString(trimmed.substring(1, trimmed.length - 1))
            trimmed == "true" -> JsonValue.JsonBoolean(true)
            trimmed == "false" -> JsonValue.JsonBoolean(false)
            trimmed.startsWith("[") && trimmed.endsWith("]") -> {
                val inner = trimmed.substring(1, trimmed.length - 1).trim()
                if (inner.isEmpty()) {
                    JsonValue.JsonArray(emptyList())
                } else {
                    JsonValue.JsonArray(
                        splitTopLevel(inner).map { parseValue(it, lineNumber) },
                    )
                }
            }
            trimmed.startsWith("{") && trimmed.endsWith("}") -> {
                val inner = trimmed.substring(1, trimmed.length - 1).trim()
                val members = LinkedHashMap<String, JsonValue>()
                if (inner.isNotEmpty()) {
                    for (part in splitTopLevel(inner)) {
                        val separator =
                            findKeyValueSeparator(part)
                                ?: throw ImportException("line $lineNumber: bad inline table entry")
                        val key =
                            parseKeyPath(part.substring(0, separator).trim())
                                .joinToString(".")
                        members[key] = parseValue(part.substring(separator + 1), lineNumber)
                    }
                }
                JsonValue.JsonObject(members)
            }
            else -> parseNumber(trimmed, lineNumber)
        }
    }

    private fun splitTopLevel(text: String): List<String> {
        val result = mutableListOf<String>()
        var depth = 0
        var inString = false
        var quote = ' '
        var start = 0
        for (i in text.indices) {
            val c = text[i]
            when {
                inString -> {
                    if (c == quote && (quote == '\'' || i == 0 || text[i - 1] != '\\')) {
                        inString = false
                    }
                }
                c == '"' || c == '\'' -> {
                    inString = true
                    quote = c
                }
                c == '[' || c == '{' -> depth++
                c == ']' || c == '}' -> depth--
                c == ',' && depth == 0 -> {
                    result.add(text.substring(start, i).trim())
                    start = i + 1
                }
            }
        }
        val last = text.substring(start).trim()
        if (last.isNotEmpty()) result.add(last)
        return result
    }

    private fun parseNumber(
        text: String,
        lineNumber: Int,
    ): JsonValue {
        val cleaned = text.replace("_", "")
        val longValue =
            when {
                cleaned.startsWith("0x") -> cleaned.substring(2).toLongOrNull(16)
                cleaned.startsWith("0o") -> cleaned.substring(2).toLongOrNull(8)
                cleaned.startsWith("0b") -> cleaned.substring(2).toLongOrNull(2)
                else -> cleaned.toLongOrNull()
            }
        if (longValue != null) return JsonValue.JsonNumber.of(longValue)
        val doubleValue =
            when (cleaned) {
                "inf", "+inf" -> Double.POSITIVE_INFINITY
                "-inf" -> Double.NEGATIVE_INFINITY
                "nan", "+nan", "-nan" -> Double.NaN
                else -> cleaned.toDoubleOrNull()
            }
        if (doubleValue != null && doubleValue.isFinite()) {
            return JsonValue.JsonNumber.of(doubleValue)
        }
        throw ImportException("line $lineNumber: unsupported TOML value: $text")
    }

    private fun unescapeBasic(text: String): String {
        val builder = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length) {
                when (val escaped = text[i + 1]) {
                    'n' -> builder.append('\n')
                    't' -> builder.append('\t')
                    'r' -> builder.append('\r')
                    '"' -> builder.append('"')
                    '\\' -> builder.append('\\')
                    'u' -> {
                        val hex = text.substring(i + 2, minOf(i + 6, text.length))
                        builder.append(hex.toInt(16).toChar())
                        i += 4
                    }
                    else -> builder.append(escaped)
                }
                i += 2
            } else {
                builder.append(c)
                i++
            }
        }
        return builder.toString()
    }
}
