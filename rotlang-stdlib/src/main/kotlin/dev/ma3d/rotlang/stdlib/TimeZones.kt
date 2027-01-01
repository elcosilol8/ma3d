package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostFunctionDoc
import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue

/*
 * Time zones with daylight-saving rules, on top of [RotDateTime] civil math.
 *
 * The engine is rule-based, not a tzdata dump: each zone is a standard
 * offset plus an optional DST rule (start/end month, weekday occurrence,
 * local wall time). That covers the modern rules of the zones games
 * actually ship in, deterministically and without reading host tzdata —
 * the same instant converts identically on every platform and in replays.
 * Historical transitions before the modern rules (pre-2007 US, wartime
 * offsets, Argentina's 2007-2009 DST experiment) are intentionally not
 * modelled; the doc on each zone states the rule used.
 *
 * Local -> instant conversion is a typed result: a wall time inside the
 * spring-forward gap does not exist, and one inside the fall-back overlap
 * happens twice. [RotTimeZone.fromLocal] reports both instead of guessing,
 * with explicit policies to resolve them.
 */

/** One DST transition rule: [occurrence] 1..4 = nth weekday, -1 = last. */
public data class RotDstRule(
    public val month: Int,
    public val weekday: Int,
    public val occurrence: Int,
    /** Local wall hour of the transition; 24 means midnight ending the day. */
    public val hour: Int,
    public val minute: Int = 0,
) {
    init {
        require(month in 1..12) { "month out of range" }
        require(weekday in 0..6) { "weekday out of range (0=Monday)" }
        require(occurrence in -1..4 && occurrence != 0) { "occurrence must be 1..4 or -1" }
        require(hour in 0..24 && minute in 0..59) { "transition time out of range" }
    }

    /** Civil date of this transition in [year]. */
    public fun dateIn(year: Int): RotDateTime {
        val first = RotDateTime(year, month, 1)
        val firstWeekday = first.dayOfWeek()
        val day =
            if (occurrence > 0) {
                1 + Math.floorMod(weekday - firstWeekday, 7) + (occurrence - 1) * 7
            } else {
                val daysInMonth = RotDateTime.daysInMonth(year, month)
                val lastWeekday = RotDateTime(year, month, daysInMonth).dayOfWeek()
                daysInMonth - Math.floorMod(lastWeekday - weekday, 7)
            }
        return RotDateTime(year, month, day)
    }

    /** Wall-clock epoch seconds of the transition in [year] (no offset applied). */
    public fun wallEpochSeconds(year: Int): Long = dateIn(year).epochSeconds() + hour * 3600L + minute * 60L
}

/** How to resolve a local time that falls in a DST gap or overlap. */
public enum class RotLocalResolution {
    /** Report gap/overlap as a typed error. */
    STRICT,

    /** Gap: shift forward by the gap; overlap: take the earlier instant. */
    SHIFT_FORWARD,

    /** Gap: shift backward by the gap; overlap: take the later instant. */
    SHIFT_BACKWARD,
}

/** Result of converting a local wall time to an instant. */
public sealed interface RotLocalResult {
    public data class Ok(
        public val epochSeconds: Long,
        public val offsetMinutes: Int,
        public val isDst: Boolean,
    ) : RotLocalResult

    /** The wall time never occurs (spring-forward gap). */
    public data class Gap(
        public val gapMinutes: Int,
        public val transitionEpochSeconds: Long,
    ) : RotLocalResult

    /** The wall time occurs twice (fall-back overlap). */
    public data class Overlap(
        public val earlierEpochSeconds: Long,
        public val laterEpochSeconds: Long,
    ) : RotLocalResult
}

/** A local date/time resolved in a zone. */
public data class RotZonedDateTime(
    public val local: RotDateTime,
    public val zoneName: String,
    public val offsetMinutes: Int,
    public val isDst: Boolean,
    public val epochSeconds: Long,
) {
    /** ISO-8601 with offset, e.g. `2027-01-01T03:59:39-03:00`. */
    override fun toString(): String {
        val sign = if (offsetMinutes < 0) "-" else "+"
        val absolute = kotlin.math.abs(offsetMinutes)
        return "%s%s%02d:%02d".format(local.toString(), sign, absolute / 60, absolute % 60)
    }
}

/** One DST transition instant. */
public data class RotZoneTransition(
    public val epochSeconds: Long,
    public val offsetBeforeMinutes: Int,
    public val offsetAfterMinutes: Int,
    public val isDstAfter: Boolean,
)

/**
 * A time zone: fixed standard offset plus optional DST. Southern-hemisphere
 * zones (DST over the new year) work by the same rules with start month
 * after end month.
 */
public class RotTimeZone(
    public val name: String,
    public val standardOffsetMinutes: Int,
    public val dstOffsetMinutes: Int = standardOffsetMinutes,
    public val dstStart: RotDstRule? = null,
    public val dstEnd: RotDstRule? = null,
) {
    init {
        require((dstStart == null) == (dstEnd == null)) {
            "dstStart and dstEnd must be set together"
        }
        require(standardOffsetMinutes in -14 * 60..14 * 60) { "offset out of range" }
        require(dstOffsetMinutes in -14 * 60..14 * 60) { "dst offset out of range" }
    }

    public val hasDst: Boolean
        get() = dstStart != null && dstOffsetMinutes != standardOffsetMinutes

    /**
     * Transition instants whose *local rule year* is [year], in epoch
     * order. For southern zones the end transition (autumn) precedes the
     * start transition (spring) within the calendar year.
     */
    public fun transitionsInYear(year: Int): List<RotZoneTransition> {
        if (!hasDst) return emptyList()
        val start = dstStart!!
        val end = dstEnd!!
        // Start wall time is read in standard time; end wall time in DST.
        val startEpoch = start.wallEpochSeconds(year) - standardOffsetMinutes * 60L
        val endEpoch = end.wallEpochSeconds(year) - dstOffsetMinutes * 60L
        return listOf(
            RotZoneTransition(
                startEpoch,
                standardOffsetMinutes,
                dstOffsetMinutes,
                isDstAfter = true,
            ),
            RotZoneTransition(
                endEpoch,
                dstOffsetMinutes,
                standardOffsetMinutes,
                isDstAfter = false,
            ),
        ).sortedBy { it.epochSeconds }
    }

    /** UTC offset in minutes in effect at [epochSeconds]. */
    public fun offsetMinutesAt(epochSeconds: Long): Int = if (isDstAt(epochSeconds)) dstOffsetMinutes else standardOffsetMinutes

    public fun isDstAt(epochSeconds: Long): Boolean {
        if (!hasDst) return false
        val utcYear = RotDateTime.fromEpochSeconds(epochSeconds).year
        // The governing transition is the latest one at or before the
        // instant; checking neighbouring years covers southern zones and
        // January instants governed by last year's start rule.
        var latest: RotZoneTransition? = null
        for (year in utcYear - 1..utcYear + 1) {
            for (transition in transitionsInYear(year)) {
                if (transition.epochSeconds <= epochSeconds &&
                    (latest == null || transition.epochSeconds > latest.epochSeconds)
                ) {
                    latest = transition
                }
            }
        }
        return latest?.isDstAfter ?: false
    }

    /** Converts an instant to local wall time in this zone. */
    public fun toLocal(epochSeconds: Long): RotZonedDateTime {
        val offset = offsetMinutesAt(epochSeconds)
        return RotZonedDateTime(
            local = RotDateTime.fromEpochSeconds(epochSeconds + offset * 60L),
            zoneName = name,
            offsetMinutes = offset,
            isDst = offset == dstOffsetMinutes && hasDst,
            epochSeconds = epochSeconds,
        )
    }

    /**
     * Converts a local wall time to an instant. Gap/overlap handling
     * follows [resolution]; the default [RotLocalResolution.STRICT]
     * reports them as typed results.
     */
    public fun fromLocal(
        local: RotDateTime,
        resolution: RotLocalResolution = RotLocalResolution.STRICT,
    ): RotLocalResult {
        val wall = local.epochSeconds()
        if (!hasDst) {
            return RotLocalResult.Ok(
                wall - standardOffsetMinutes * 60L,
                standardOffsetMinutes,
                isDst = false,
            )
        }
        val asStandard = wall - standardOffsetMinutes * 60L
        val asDst = wall - dstOffsetMinutes * 60L
        val standardValid = offsetMinutesAt(asStandard) == standardOffsetMinutes
        val dstValid = offsetMinutesAt(asDst) == dstOffsetMinutes
        return when {
            standardValid && dstValid -> {
                val earlier = minOf(asStandard, asDst)
                val later = maxOf(asStandard, asDst)
                when (resolution) {
                    RotLocalResolution.STRICT ->
                        RotLocalResult.Overlap(earlier, later)
                    RotLocalResolution.SHIFT_FORWARD ->
                        RotLocalResult.Ok(earlier, offsetMinutesAt(earlier), isDstAt(earlier))
                    RotLocalResolution.SHIFT_BACKWARD ->
                        RotLocalResult.Ok(later, offsetMinutesAt(later), isDstAt(later))
                }
            }
            standardValid ->
                RotLocalResult.Ok(asStandard, standardOffsetMinutes, isDst = false)
            dstValid ->
                RotLocalResult.Ok(asDst, dstOffsetMinutes, isDst = true)
            else -> {
                // Gap: the transition that skips this wall time.
                val gapMinutes = dstOffsetMinutes - standardOffsetMinutes
                val transition =
                    (local.year - 1..local.year + 1)
                        .flatMap { transitionsInYear(it) }
                        .firstOrNull { it.isDstAfter && it.epochSeconds in minOf(asStandard, asDst)..maxOf(asStandard, asDst) }
                when (resolution) {
                    RotLocalResolution.STRICT ->
                        RotLocalResult.Gap(
                            gapMinutes,
                            transition?.epochSeconds ?: asStandard,
                        )
                    RotLocalResolution.SHIFT_FORWARD -> {
                        val shifted = wall + gapMinutes * 60L
                        val epoch = shifted - dstOffsetMinutes * 60L
                        RotLocalResult.Ok(epoch, dstOffsetMinutes, isDst = true)
                    }
                    RotLocalResolution.SHIFT_BACKWARD -> {
                        val shifted = wall - gapMinutes * 60L
                        val epoch = shifted - standardOffsetMinutes * 60L
                        RotLocalResult.Ok(epoch, standardOffsetMinutes, isDst = false)
                    }
                }
            }
        }
    }

    /** Next transition strictly after [epochSeconds], or null for fixed zones. */
    public fun nextTransition(epochSeconds: Long): RotZoneTransition? {
        if (!hasDst) return null
        val year = RotDateTime.fromEpochSeconds(epochSeconds).year
        return (year - 1..year + 2)
            .flatMap { transitionsInYear(it) }
            .filter { it.epochSeconds > epochSeconds }
            .minByOrNull { it.epochSeconds }
    }

    override fun toString(): String = name

    public companion object {
        // Weekday constants (0 = Monday).
        private const val SUNDAY: Int = 6
        private const val SATURDAY: Int = 5

        private fun usZone(
            name: String,
            standard: Int,
        ): RotTimeZone =
            RotTimeZone(
                name,
                standard,
                standard + 60,
                dstStart = RotDstRule(month = 3, weekday = SUNDAY, occurrence = 2, hour = 2),
                dstEnd = RotDstRule(month = 11, weekday = SUNDAY, occurrence = 1, hour = 2),
            )

        private fun euZone(
            name: String,
            standard: Int,
            startHour: Int,
            endHour: Int,
        ): RotTimeZone =
            RotTimeZone(
                name,
                standard,
                standard + 60,
                dstStart = RotDstRule(month = 3, weekday = SUNDAY, occurrence = -1, hour = startHour),
                dstEnd = RotDstRule(month = 10, weekday = SUNDAY, occurrence = -1, hour = endHour),
            )

        /** Every zone in the built-in table, by IANA name. */
        public val ALL: Map<String, RotTimeZone> =
            listOf(
                RotTimeZone("UTC", 0),
                // Argentina: fixed -03 since 2009 (no DST).
                RotTimeZone("America/Buenos_Aires", -180),
                RotTimeZone("America/Sao_Paulo", -180),
                RotTimeZone("America/Mexico_City", -360),
                RotTimeZone(
                    "America/Santiago",
                    -240,
                    -180,
                    dstStart = RotDstRule(9, SATURDAY, 1, hour = 24),
                    dstEnd = RotDstRule(4, SATURDAY, 1, hour = 24),
                ),
                usZone("America/New_York", -300),
                usZone("America/Chicago", -360),
                usZone("America/Denver", -420),
                usZone("America/Los_Angeles", -480),
                usZone("America/Toronto", -300),
                euZone("Europe/London", 0, startHour = 1, endHour = 2),
                euZone("Europe/Madrid", 60, startHour = 2, endHour = 3),
                euZone("Europe/Berlin", 60, startHour = 2, endHour = 3),
                RotTimeZone("Africa/Johannesburg", 120),
                RotTimeZone("Asia/Dubai", 240),
                RotTimeZone("Asia/Kolkata", 330),
                RotTimeZone("Asia/Shanghai", 480),
                RotTimeZone("Asia/Tokyo", 540),
                RotTimeZone(
                    "Australia/Sydney",
                    600,
                    660,
                    dstStart = RotDstRule(10, SUNDAY, 1, hour = 2),
                    dstEnd = RotDstRule(4, SUNDAY, 1, hour = 3),
                ),
                RotTimeZone(
                    "Pacific/Auckland",
                    720,
                    780,
                    dstStart = RotDstRule(9, SUNDAY, -1, hour = 2),
                    dstEnd = RotDstRule(4, SUNDAY, 1, hour = 3),
                ),
            ).associateBy { it.name }

        public fun named(name: String): RotTimeZone? = ALL[name]

        public fun names(): List<String> = ALL.keys.sorted()
    }
}

/** Script-facing time-zone functions; instants are epoch-second Ints. */
internal fun registerTimeZoneLib(registry: HostRegistry): List<HostFunctionDoc> {
    val docs = mutableListOf<HostFunctionDoc>()

    fun register(
        name: String,
        params: List<HostParameter>,
        returnType: String,
        summary: String,
        signatureText: String,
        body: (List<RotValue>) -> RotValue,
    ) {
        registry.register(HostSignature(name, params, returnType)) { args -> body(args) }
        docs += HostFunctionDoc(name, "timezone", summary, signatureText)
    }

    val zone = HostParameter("zone", "String")
    val epoch = HostParameter("epochSeconds", "Int")
    register(
        "zoneNames",
        emptyList(),
        "List",
        "Built-in IANA zone names",
        "zoneNames() -> List",
    ) {
        RotValue.ListValue(RotTimeZone.names().map { RotValue.StringValue(it) })
    }
    register(
        "zoneOffsetMinutes",
        listOf(zone, epoch),
        "Int",
        "UTC offset in minutes at an instant",
        "zoneOffsetMinutes(zone: String, epochSeconds: Int) -> Int",
    ) { args ->
        RotValue.IntValue(
            zoneArg(args).offsetMinutesAt((args[1] as RotValue.IntValue).value).toLong(),
        )
    }
    register(
        "zoneIsDst",
        listOf(zone, epoch),
        "Bool",
        "Whether DST is in effect at an instant",
        "zoneIsDst(zone: String, epochSeconds: Int) -> Bool",
    ) { args ->
        RotValue.BoolValue(
            zoneArg(args).isDstAt((args[1] as RotValue.IntValue).value),
        )
    }
    register(
        "zoneLocal",
        listOf(zone, epoch),
        "Map",
        "Local wall time map {iso, year, month, day, hour, minute, second, offsetMinutes, isDst}",
        "zoneLocal(zone: String, epochSeconds: Int) -> Map",
    ) { args ->
        val zoned = zoneArg(args).toLocal((args[1] as RotValue.IntValue).value)
        RotValue.MapValue(
            linkedMapOf(
                "iso" to RotValue.StringValue(zoned.toString()),
                "year" to RotValue.IntValue(zoned.local.year.toLong()),
                "month" to RotValue.IntValue(zoned.local.month.toLong()),
                "day" to RotValue.IntValue(zoned.local.day.toLong()),
                "hour" to RotValue.IntValue(zoned.local.hour.toLong()),
                "minute" to RotValue.IntValue(zoned.local.minute.toLong()),
                "second" to RotValue.IntValue(zoned.local.second.toLong()),
                "offsetMinutes" to RotValue.IntValue(zoned.offsetMinutes.toLong()),
                "isDst" to RotValue.BoolValue(zoned.isDst),
            ),
        )
    }
    register(
        "zoneEpoch",
        listOf(zone, HostParameter("localIso", "String")),
        "Map",
        "Typed result {ok, epochSeconds, error} for a local ISO time; gap/overlap are errors",
        "zoneEpoch(zone: String, localIso: String) -> Map",
    ) { args -> zoneEpochResult(args) }
    register(
        "zoneNextTransition",
        listOf(zone, epoch),
        "Any",
        "Next DST transition epoch seconds, or null for fixed zones",
        "zoneNextTransition(zone: String, epochSeconds: Int) -> Any",
    ) { args ->
        val transition =
            zoneArg(args).nextTransition((args[1] as RotValue.IntValue).value)
        transition?.let { RotValue.IntValue(it.epochSeconds) } ?: RotValue.NullValue
    }
    return docs
}

private fun zoneArg(args: List<RotValue>): RotTimeZone {
    val name = (args[0] as RotValue.StringValue).value
    return RotTimeZone.named(name)
        ?: throw IllegalArgumentException("unknown time zone '$name' (see zoneNames())")
}

/** Typed {ok, epochSeconds, error} result for a local ISO time. */
private fun zoneEpochResult(args: List<RotValue>): RotValue {
    val local =
        RotDateTime.parse((args[1] as RotValue.StringValue).value)
            ?: throw IllegalArgumentException("invalid local ISO date/time")
    return when (val result = zoneArg(args).fromLocal(local)) {
        is RotLocalResult.Ok ->
            RotValue.MapValue(
                linkedMapOf(
                    "ok" to RotValue.BoolValue(true),
                    "epochSeconds" to RotValue.IntValue(result.epochSeconds),
                    "offsetMinutes" to RotValue.IntValue(result.offsetMinutes.toLong()),
                    "isDst" to RotValue.BoolValue(result.isDst),
                    "error" to RotValue.NullValue,
                ),
            )
        is RotLocalResult.Gap ->
            RotValue.MapValue(
                linkedMapOf(
                    "ok" to RotValue.BoolValue(false),
                    "epochSeconds" to RotValue.NullValue,
                    "error" to
                        RotValue.MapValue(
                            linkedMapOf(
                                "kind" to RotValue.StringValue("Gap"),
                                "gapMinutes" to RotValue.IntValue(result.gapMinutes.toLong()),
                            ),
                        ),
                ),
            )
        is RotLocalResult.Overlap ->
            RotValue.MapValue(
                linkedMapOf(
                    "ok" to RotValue.BoolValue(false),
                    "epochSeconds" to RotValue.NullValue,
                    "error" to
                        RotValue.MapValue(
                            linkedMapOf(
                                "kind" to RotValue.StringValue("Overlap"),
                                "earlier" to RotValue.IntValue(result.earlierEpochSeconds),
                                "later" to RotValue.IntValue(result.laterEpochSeconds),
                            ),
                        ),
                ),
            )
    }
}
