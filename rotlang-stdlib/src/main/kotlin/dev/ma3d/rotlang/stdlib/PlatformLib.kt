package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostFunctionDoc
import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue
import java.security.MessageDigest
import java.util.Base64
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Time, randomness, in-memory IO and encoding for scripts. Everything is
 * deterministic and sandbox-safe: clocks are explicit values, randomness is
 * seeded, and the filesystem is an in-memory tree the host owns.
 */

/** A civil date/time with proleptic Gregorian calendar math (no time zones). */
public data class RotDateTime(
    public val year: Int,
    public val month: Int,
    public val day: Int,
    public val hour: Int = 0,
    public val minute: Int = 0,
    public val second: Int = 0,
) {
    init {
        require(month in 1..12) { "month out of range" }
        require(day in 1..daysInMonth(year, month)) { "day out of range" }
        require(hour in 0..23 && minute in 0..59 && second in 0..59) { "time out of range" }
    }

    /** Days since 1970-01-01 (Howard Hinnant's civil calendar algorithm). */
    public fun epochDays(): Long {
        val adjustedYear = if (month <= 2) year - 1 else year
        val era = Math.floorDiv(adjustedYear, 400)
        val yearOfEra = adjustedYear - era * 400
        val monthPrime = if (month > 2) month - 3 else month + 9
        val dayOfYear = (153 * monthPrime + 2) / 5 + day - 1
        val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
        return era * 146097L + dayOfEra - 719468L
    }

    public fun epochSeconds(): Long = epochDays() * 86400 + hour * 3600L + minute * 60L + second

    /** 0 = Monday .. 6 = Sunday. */
    public fun dayOfWeek(): Int = Math.floorMod(epochDays() + 3, 7).toInt()

    public fun dayOfYear(): Int = (epochDays() - RotDateTime(year, 1, 1).epochDays() + 1).toInt()

    public fun isLeapYear(): Boolean = isLeap(year)

    public fun plusDays(days: Long): RotDateTime = fromEpochSeconds(epochSeconds() + days * 86400)

    public fun plusSeconds(seconds: Long): RotDateTime = fromEpochSeconds(epochSeconds() + seconds)

    public fun plusMonths(months: Int): RotDateTime {
        val total = (year * 12 + (month - 1)) + months
        val newYear = Math.floorDiv(total, 12)
        val newMonth = Math.floorMod(total, 12) + 1
        val newDay = minOf(day, daysInMonth(newYear, newMonth))
        return RotDateTime(newYear, newMonth, newDay, hour, minute, second)
    }

    public fun daysUntil(other: RotDateTime): Long = other.epochDays() - epochDays()

    override fun toString(): String = "%04d-%02d-%02dT%02d:%02d:%02d".format(year, month, day, hour, minute, second)

    public fun toDateString(): String = "%04d-%02d-%02d".format(year, month, day)

    public fun format(pattern: String): String {
        var result = pattern
        result = result.replace("yyyy", "%04d".format(year))
        result = result.replace("MM", "%02d".format(month))
        result = result.replace("dd", "%02d".format(day))
        result = result.replace("HH", "%02d".format(hour))
        result = result.replace("mm", "%02d".format(minute))
        result = result.replace("ss", "%02d".format(second))
        return result
    }

    public companion object {
        public fun isLeap(year: Int): Boolean = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)

        public fun daysInMonth(
            year: Int,
            month: Int,
        ): Int =
            when (month) {
                1, 3, 5, 7, 8, 10, 12 -> 31
                4, 6, 9, 11 -> 30
                2 -> if (isLeap(year)) 29 else 28
                else -> throw IllegalArgumentException("month out of range")
            }

        public fun fromEpochSeconds(seconds: Long): RotDateTime {
            val days = Math.floorDiv(seconds, 86400)
            val secondsOfDay = Math.floorMod(seconds, 86400)
            val civil = civilFromDays(days)
            return RotDateTime(
                civil.first,
                civil.second,
                civil.third,
                (secondsOfDay / 3600).toInt(),
                (secondsOfDay % 3600 / 60).toInt(),
                (secondsOfDay % 60).toInt(),
            )
        }

        private fun civilFromDays(epochDays: Long): Triple<Int, Int, Int> {
            val shifted = epochDays + 719468
            val era = Math.floorDiv(shifted, 146097)
            val dayOfEra = shifted - era * 146097
            val yearOfEra =
                (
                    dayOfEra - dayOfEra / 1460 + dayOfEra / 36524 -
                        dayOfEra / 146096
                ) / 365
            val year = yearOfEra + era * 400
            val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
            val monthPrime = (5 * dayOfYear + 2) / 153
            val day = dayOfYear - (153 * monthPrime + 2) / 5 + 1
            val month = if (monthPrime < 10) monthPrime + 3 else monthPrime - 9
            val adjustedYear = if (month <= 2) year + 1 else year
            return Triple(adjustedYear.toInt(), month.toInt(), day.toInt())
        }

        /** Parses `yyyy-MM-dd` or `yyyy-MM-ddTHH:mm:ss`; null when invalid. */
        public fun parse(text: String): RotDateTime? {
            val match =
                Regex(
                    """(\d{4})-(\d{2})-(\d{2})(?:[T ](\d{2}):(\d{2})(?::(\d{2}))?)?""",
                ).matchEntire(text.trim()) ?: return null
            val groups = match.groupValues
            return try {
                RotDateTime(
                    groups[1].toInt(),
                    groups[2].toInt(),
                    groups[3].toInt(),
                    groups[4].toIntOrNull() ?: 0,
                    groups[5].toIntOrNull() ?: 0,
                    groups[6].toIntOrNull() ?: 0,
                )
            } catch (invalid: IllegalArgumentException) {
                null
            }
        }
    }
}

/** A duration in seconds with human rendering and arithmetic. */
public data class RotDuration(
    public val seconds: Double,
) {
    public operator fun plus(other: RotDuration): RotDuration = RotDuration(seconds + other.seconds)

    public operator fun minus(other: RotDuration): RotDuration = RotDuration(seconds - other.seconds)

    public operator fun times(scale: Double): RotDuration = RotDuration(seconds * scale)

    public fun human(): String {
        val total = kotlin.math.abs(seconds)
        return when {
            total < 1 -> "${(seconds * 1000).toLong()}ms"
            total < 60 -> "%.1fs".format(seconds)
            total < 3600 -> "${(seconds / 60).toLong()}m ${(seconds % 60).toLong()}s"
            total < 86400 -> "${(seconds / 3600).toLong()}h ${((seconds % 3600) / 60).toLong()}m"
            else -> "${(seconds / 86400).toLong()}d ${((seconds % 86400) / 3600).toLong()}h"
        }
    }

    public companion object {
        public fun millis(value: Double): RotDuration = RotDuration(value / 1000)

        public fun seconds(value: Double): RotDuration = RotDuration(value)

        public fun minutes(value: Double): RotDuration = RotDuration(value * 60)

        public fun hours(value: Double): RotDuration = RotDuration(value * 3600)

        public fun days(value: Double): RotDuration = RotDuration(value * 86400)
    }
}

/**
 * PCG32 generator with distributions. Deterministic per seed; streams can be
 * forked for independent subsystems (particles, AI, loot...).
 */
public class RotRandom(
    seed: Long,
    stream: Long = 54,
) {
    private var state: Long = 0
    private val increment: Long = (stream shl 1) or 1
    private var spareGaussian: Double? = null

    init {
        nextInt32()
        state += seed
        nextInt32()
    }

    public fun nextInt32(): Int {
        val oldState = state
        state = oldState * 6364136223846793005L + increment
        val xorshifted = (((oldState ushr 18) xor oldState) ushr 27).toInt()
        val rotation = (oldState ushr 59).toInt()
        return Integer.rotateRight(xorshifted, rotation)
    }

    public fun nextLong(): Long = (nextInt32().toLong() shl 32) or (nextInt32().toLong() and 0xFFFFFFFFL)

    /** Uniform double in [0, 1). */
    public fun nextDouble(): Double = (nextLong() ushr 11).toDouble() / (1L shl 53).toDouble()

    public fun nextFloat(): Float = nextDouble().toFloat()

    public fun nextBoolean(): Boolean = nextInt32() < 0

    /** Uniform int in [0, bound). */
    public fun nextInt(bound: Int): Int {
        require(bound > 0) { "bound must be positive" }
        return (nextDouble() * bound).toInt().coerceIn(0, bound - 1)
    }

    public fun nextIntIn(range: IntRange): Int = range.first + nextInt(range.last - range.first + 1)

    public fun nextDoubleIn(
        low: Double,
        high: Double,
    ): Double = low + nextDouble() * (high - low)

    /** Normal distribution via Box-Muller. */
    public fun gaussian(
        mean: Double = 0.0,
        stddev: Double = 1.0,
    ): Double {
        spareGaussian?.let {
            spareGaussian = null
            return mean + it * stddev
        }
        var u: Double
        var v: Double
        var radius: Double
        do {
            u = nextDouble() * 2 - 1
            v = nextDouble() * 2 - 1
            radius = u * u + v * v
        } while (radius >= 1.0 || radius == 0.0)
        val scale = sqrt(-2.0 * ln(radius) / radius)
        spareGaussian = v * scale
        return mean + u * scale * stddev
    }

    public fun exponential(rate: Double): Double {
        require(rate > 0) { "rate must be positive" }
        return -ln(1.0 - nextDouble()) / rate
    }

    public fun <T> choice(values: List<T>): T {
        require(values.isNotEmpty()) { "choice from an empty list" }
        return values[nextInt(values.size)]
    }

    public fun <T> weightedChoice(
        values: List<T>,
        weights: List<Double>,
    ): T {
        require(values.size == weights.size && values.isNotEmpty()) {
            "weightedChoice needs paired values and weights"
        }
        val total = weights.sum()
        require(total > 0) { "weights must sum to a positive value" }
        var roll = nextDouble() * total
        for (index in values.indices) {
            roll -= weights[index]
            if (roll <= 0) return values[index]
        }
        return values.last()
    }

    public fun <T> shuffled(values: List<T>): List<T> {
        val result = values.toMutableList()
        for (index in result.size - 1 downTo 1) {
            val swap = nextInt(index + 1)
            val temp = result[index]
            result[index] = result[swap]
            result[swap] = temp
        }
        return result
    }

    public fun <T> sample(
        values: List<T>,
        count: Int,
    ): List<T> = shuffled(values).take(count.coerceIn(0, values.size))

    /** Random point in a disc of [radius]. */
    public fun inDisc(radius: Double): Vec2 {
        val angle = nextDouble() * RotMath.TAU
        val distance = radius * sqrt(nextDouble())
        return Vec2(cos(angle) * distance, sin(angle) * distance)
    }

    public fun fork(stream: Long): RotRandom = RotRandom(nextLong(), stream)
}

/** In-memory filesystem: a path -> text tree with directory listing. */
public class RotFileSystem {
    private val files: MutableMap<String, String> = mutableMapOf()

    private fun normalise(path: String): String {
        val parts = mutableListOf<String>()
        for (part in path.replace('\\', '/').split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts += part
            }
        }
        return parts.joinToString("/")
    }

    public fun write(
        path: String,
        content: String,
    ) {
        files[normalise(path)] = content
    }

    public fun append(
        path: String,
        content: String,
    ) {
        val key = normalise(path)
        files[key] = (files[key] ?: "") + content
    }

    public fun read(path: String): String? = files[normalise(path)]

    public fun exists(path: String): Boolean = normalise(path) in files

    public fun delete(path: String): Boolean = files.remove(normalise(path)) != null

    public fun list(directory: String = ""): List<String> {
        val prefix = normalise(directory).let { if (it.isEmpty()) "" else "$it/" }
        return files.keys
            .filter { it.startsWith(prefix) }
            .map { it.removePrefix(prefix).substringBefore('/') }
            .distinct()
            .sorted()
    }

    public fun walk(): List<String> = files.keys.sorted()

    public val size: Int
        get() = files.size

    public fun copy(
        from: String,
        to: String,
    ): Boolean {
        val content = read(from) ?: return false
        write(to, content)
        return true
    }

    public fun move(
        from: String,
        to: String,
    ): Boolean {
        val content = read(from) ?: return false
        delete(from)
        write(to, content)
        return true
    }
}

/** Path manipulation helpers (POSIX-style, sandbox-safe). */
public object RotPath {
    public fun join(vararg parts: String): String =
        parts
            .filter { it.isNotEmpty() }
            .joinToString("/") { it.trim('/') }
            .replace(Regex("/+"), "/")

    public fun dirname(path: String): String = path.trimEnd('/').substringBeforeLast('/', "")

    public fun basename(path: String): String = path.trimEnd('/').substringAfterLast('/')

    public fun extension(path: String): String {
        val base = basename(path)
        val dot = base.lastIndexOf('.')
        return if (dot <= 0) "" else base.substring(dot + 1)
    }

    public fun stem(path: String): String {
        val base = basename(path)
        val dot = base.lastIndexOf('.')
        return if (dot <= 0) base else base.substring(0, dot)
    }

    public fun withExtension(
        path: String,
        extension: String,
    ): String {
        val directory = dirname(path)
        val renamed = stem(path) + if (extension.isEmpty()) "" else ".$extension"
        return if (directory.isEmpty()) renamed else "$directory/$renamed"
    }
}

/** Encoding helpers: base64, hex, URL, hashes, CRC32, CSV. */
public object RotEncoding {
    public fun base64Encode(text: String): String = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    public fun base64Decode(text: String): String? =
        try {
            String(Base64.getDecoder().decode(text), Charsets.UTF_8)
        } catch (invalid: IllegalArgumentException) {
            null
        }

    public fun hexEncode(text: String): String = text.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }

    public fun hexDecode(hex: String): String? {
        if (hex.length % 2 != 0) return null
        val bytes = ByteArray(hex.length / 2)
        for (index in bytes.indices) {
            val value =
                hex.substring(index * 2, index * 2 + 2).toIntOrNull(16)
                    ?: return null
            bytes[index] = value.toByte()
        }
        return String(bytes, Charsets.UTF_8)
    }

    public fun urlEncode(text: String): String {
        val out = StringBuilder()
        for (byte in text.toByteArray(Charsets.UTF_8)) {
            val ch = byte.toInt().toChar()
            if (ch.isLetterOrDigit() || ch in "-_.~") {
                out.append(ch)
            } else {
                out.append("%%%02X".format(byte))
            }
        }
        return out.toString()
    }

    public fun urlDecode(text: String): String? {
        val bytes = mutableListOf<Byte>()
        var i = 0
        while (i < text.length) {
            when {
                text[i] == '%' -> {
                    if (i + 2 >= text.length) return null
                    val value = text.substring(i + 1, i + 3).toIntOrNull(16) ?: return null
                    bytes += value.toByte()
                    i += 3
                }
                text[i] == '+' -> {
                    bytes += ' '.code.toByte()
                    i++
                }
                else -> {
                    bytes += text[i].code.toByte()
                    i++
                }
            }
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    public fun sha256(text: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    public fun md5(text: String): String =
        MessageDigest
            .getInstance("MD5")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** CRC-32 (IEEE) of the UTF-8 bytes. */
    public fun crc32(text: String): Long {
        var crc = 0xFFFFFFFFL
        for (byte in text.toByteArray(Charsets.UTF_8)) {
            crc = crc xor (byte.toLong() and 0xFF)
            repeat(8) {
                crc = if (crc and 1L != 0L) (crc ushr 1) xor 0xEDB88320L else crc ushr 1
            }
        }
        return crc xor 0xFFFFFFFFL
    }

    /** FNV-1a 64-bit hash. */
    public fun fnv1a(text: String): Long {
        var hash = -3750763034362895579L
        for (byte in text.toByteArray(Charsets.UTF_8)) {
            hash = hash xor (byte.toLong() and 0xFF)
            hash *= 1099511628211L
        }
        return hash
    }

    /** Deterministic UUID-shaped id from a seed (not random; for tests/fixtures). */
    public fun deterministicUuid(seed: Long): String {
        val random = RotRandom(seed)
        val bytes = ByteArray(16) { random.nextInt(256).toByte() }
        bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x40).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()
        val hex = bytes.joinToString("") { "%02x".format(it) }
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
            "${hex.substring(16, 20)}-${hex.substring(20)}"
    }
}

/** CSV reader/writer with quoted fields. */
public object RotCsv {
    public fun parse(text: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0

        fun endField() {
            row += field.toString()
            field.clear()
        }

        fun endRow() {
            endField()
            rows += row
            row = mutableListOf()
        }
        while (i < text.length) {
            val ch = text[i]
            when {
                inQuotes ->
                    when {
                        ch == '"' && i + 1 < text.length && text[i + 1] == '"' -> {
                            field.append('"')
                            i++
                        }
                        ch == '"' -> inQuotes = false
                        else -> field.append(ch)
                    }
                ch == '"' && field.isEmpty() -> inQuotes = true
                ch == ',' -> endField()
                ch == '\n' -> endRow()
                ch == '\r' -> Unit
                else -> field.append(ch)
            }
            i++
        }
        if (field.isNotEmpty() || row.isNotEmpty()) endRow()
        return rows
    }

    public fun render(rows: List<List<String>>): String =
        rows.joinToString("\n") { row ->
            row.joinToString(",") { field ->
                if (field.any { it == ',' || it == '"' || it == '\n' }) {
                    "\"" + field.replace("\"", "\"\"") + "\""
                } else {
                    field
                }
            }
        } + if (rows.isEmpty()) "" else "\n"

    /** Parses CSV with a header row into maps. */
    public fun parseWithHeader(text: String): List<Map<String, String>> {
        val rows = parse(text)
        if (rows.isEmpty()) return emptyList()
        val header = rows.first()
        return rows.drop(1).map { row ->
            header.indices.associate { index -> header[index] to (row.getOrNull(index) ?: "") }
        }
    }
}

internal fun registerPlatformLib(
    registry: HostRegistry,
    fileSystem: RotFileSystem,
): List<HostFunctionDoc> {
    val docs = mutableListOf<HostFunctionDoc>()

    fun register(
        name: String,
        params: List<HostParameter>,
        returnType: String,
        category: String,
        summary: String,
        signatureText: String,
        body: (List<RotValue>) -> RotValue,
    ) {
        registry.register(HostSignature(name, params, returnType)) { args -> body(args) }
        docs += HostFunctionDoc(name, category, summary, signatureText)
    }

    fun text(
        args: List<RotValue>,
        index: Int,
    ): String = (args[index] as RotValue.StringValue).value
    register(
        "base64Encode",
        listOf(HostParameter("text", "String")),
        "String",
        "encoding",
        "Base64 encode",
        "base64Encode(text: String) -> String",
    ) { RotValue.StringValue(RotEncoding.base64Encode(text(it, 0))) }
    register(
        "base64Decode",
        listOf(HostParameter("text", "String")),
        "String",
        "encoding",
        "Base64 decode (throws on invalid input)",
        "base64Decode(text: String) -> String",
    ) {
        RotValue.StringValue(
            RotEncoding.base64Decode(text(it, 0))
                ?: throw IllegalArgumentException("Invalid base64 input"),
        )
    }
    register(
        "sha256",
        listOf(HostParameter("text", "String")),
        "String",
        "encoding",
        "SHA-256 hex digest",
        "sha256(text: String) -> String",
    ) { RotValue.StringValue(RotEncoding.sha256(text(it, 0))) }
    register(
        "crc32",
        listOf(HostParameter("text", "String")),
        "Int",
        "encoding",
        "CRC-32 checksum",
        "crc32(text: String) -> Int",
    ) { RotValue.IntValue(RotEncoding.crc32(text(it, 0))) }
    register(
        "urlEncode",
        listOf(HostParameter("text", "String")),
        "String",
        "encoding",
        "Percent-encode",
        "urlEncode(text: String) -> String",
    ) { RotValue.StringValue(RotEncoding.urlEncode(text(it, 0))) }
    register(
        "urlDecode",
        listOf(HostParameter("text", "String")),
        "String",
        "encoding",
        "Percent-decode",
        "urlDecode(text: String) -> String",
    ) {
        RotValue.StringValue(
            RotEncoding.urlDecode(text(it, 0))
                ?: throw IllegalArgumentException("Invalid percent-encoding"),
        )
    }
    register(
        "csvParse",
        listOf(HostParameter("text", "String")),
        "List",
        "data",
        "Parse CSV into rows",
        "csvParse(text: String) -> List",
    ) {
        RotValue.ListValue(
            RotCsv.parse(text(it, 0)).map { row ->
                RotValue.ListValue(row.map { cell -> RotValue.StringValue(cell) })
            },
        )
    }
    register(
        "dateParse",
        listOf(HostParameter("text", "String")),
        "Map",
        "time",
        "Parse an ISO date into {year, month, day, ...}",
        "dateParse(text: String) -> Map",
    ) {
        val date =
            RotDateTime.parse(text(it, 0))
                ?: throw IllegalArgumentException("Invalid date '${text(it, 0)}'")
        RotValue.MapValue(
            linkedMapOf(
                "year" to RotValue.IntValue(date.year.toLong()),
                "month" to RotValue.IntValue(date.month.toLong()),
                "day" to RotValue.IntValue(date.day.toLong()),
                "hour" to RotValue.IntValue(date.hour.toLong()),
                "minute" to RotValue.IntValue(date.minute.toLong()),
                "second" to RotValue.IntValue(date.second.toLong()),
                "dayOfWeek" to RotValue.IntValue(date.dayOfWeek().toLong()),
                "epochSeconds" to RotValue.IntValue(date.epochSeconds()),
            ),
        )
    }
    register(
        "dateFormat",
        listOf(HostParameter("epochSeconds", "Int"), HostParameter("pattern", "String")),
        "String",
        "time",
        "Format epoch seconds with yyyy-MM-dd HH:mm:ss pattern",
        "dateFormat(epochSeconds: Int, pattern: String) -> String",
    ) {
        val date = RotDateTime.fromEpochSeconds((it[0] as RotValue.IntValue).value)
        RotValue.StringValue(date.format(text(it, 1)))
    }
    register(
        "fileRead",
        listOf(HostParameter("path", "String")),
        "String",
        "io",
        "Read from the in-memory filesystem",
        "fileRead(path: String) -> String",
    ) {
        RotValue.StringValue(
            fileSystem.read(text(it, 0))
                ?: throw IllegalArgumentException("File not found: ${text(it, 0)}"),
        )
    }
    register(
        "fileWrite",
        listOf(HostParameter("path", "String"), HostParameter("content", "String")),
        "Unit",
        "io",
        "Write to the in-memory filesystem",
        "fileWrite(path: String, content: String) -> Unit",
    ) {
        fileSystem.write(text(it, 0), text(it, 1))
        RotValue.UnitValue
    }
    register(
        "fileExists",
        listOf(HostParameter("path", "String")),
        "Bool",
        "io",
        "In-memory file existence",
        "fileExists(path: String) -> Bool",
    ) { RotValue.BoolValue(fileSystem.exists(text(it, 0))) }
    register(
        "fileList",
        listOf(HostParameter("directory", "String")),
        "List",
        "io",
        "List an in-memory directory",
        "fileList(directory: String) -> List",
    ) {
        RotValue.ListValue(fileSystem.list(text(it, 0)).map { name -> RotValue.StringValue(name) })
    }
    return docs
}
