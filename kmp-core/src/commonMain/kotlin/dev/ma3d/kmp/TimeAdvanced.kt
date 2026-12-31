package dev.ma3d.kmp

// Time services beyond the tick accumulator: frame pacing decisions, scaled
// clocks, keyframe timelines and civil-date conversion. All decision logic
// is pure (inputs are explicit nanosecond/tick values) so it is testable
// without sleeping and identical on every target.

/**
 * Frame pacer: given when the previous frame started and how long work took,
 * decides how long to sleep to hit a target frame rate. The caller performs
 * the actual sleep/yield; this class only computes, which keeps it common.
 */
public class FramePacer(
    public val targetFps: Int,
) {
    init {
        require(targetFps > 0) { "targetFps must be > 0" }
    }

    public val frameBudgetNanos: Long = 1_000_000_000L / targetFps

    private var lastFrameStartNanos: Long = -1L
    private var smoothedFrameNanos: Double = 0.0

    public var framesObserved: Long = 0L
        private set

    public var lateFrames: Long = 0L
        private set

    /**
     * Call at the start of a frame with the current monotonic time. Returns
     * nanoseconds to sleep before starting work (0 when already late).
     * The schedule is anchored to the previous frame start, so a single late
     * frame does not permanently shift the phase; after a long stall the
     * anchor resets instead of bursting catch-up frames.
     */
    public fun sleepNanosBeforeFrame(nowNanos: Long): Long {
        if (lastFrameStartNanos < 0L) {
            lastFrameStartNanos = nowNanos
            return 0L
        }
        val deadline = lastFrameStartNanos + frameBudgetNanos
        val sleep = deadline - nowNanos
        framesObserved++
        val frameDuration = nowNanos - lastFrameStartNanos
        smoothedFrameNanos =
            if (framesObserved == 1L) {
                frameDuration.toDouble()
            } else {
                smoothedFrameNanos + (frameDuration - smoothedFrameNanos) * 0.1
            }
        if (sleep <= 0L) {
            lateFrames++
            // Re-anchor: if we are more than a full frame behind, start a
            // fresh phase now instead of trying to catch up.
            lastFrameStartNanos = if (-sleep >= frameBudgetNanos) nowNanos else deadline
            return 0L
        }
        lastFrameStartNanos = deadline
        return sleep
    }

    /** Exponentially smoothed frame duration in nanoseconds (0 before frame 2). */
    public fun smoothedFrameNanos(): Double = smoothedFrameNanos

    public fun smoothedFps(): Double = if (smoothedFrameNanos <= 0.0) 0.0 else 1_000_000_000.0 / smoothedFrameNanos

    public fun reset() {
        lastFrameStartNanos = -1L
        smoothedFrameNanos = 0.0
        framesObserved = 0L
        lateFrames = 0L
    }
}

/**
 * A clock whose rate can be scaled (slow motion, fast-forward) or paused,
 * advanced explicitly by tick counts. Scale is a rational num/den so scaled
 * time stays exact integer arithmetic: no float drift over long sessions.
 */
public class ScaledTickClock(
    public val ticksPerSecond: Int,
) {
    init {
        require(ticksPerSecond > 0) { "ticksPerSecond must be > 0" }
    }

    public var scaleNumerator: Long = 1L
        private set

    public var scaleDenominator: Long = 1L
        private set

    public var paused: Boolean = false

    /** Scaled ticks elapsed (the gameplay-visible time). */
    public var elapsedTicks: Long = 0L
        private set

    /** Unscaled ticks fed in, for diagnostics. */
    public var rawTicks: Long = 0L
        private set

    private var remainder: Long = 0L

    public fun setScale(
        numerator: Long,
        denominator: Long,
    ) {
        require(numerator >= 0L) { "scale numerator must be >= 0" }
        require(denominator > 0L) { "scale denominator must be > 0" }
        scaleNumerator = numerator
        scaleDenominator = denominator
        remainder = 0L
    }

    /** Scale as a double for presentation (e.g. "0.25x"). */
    public fun scaleDouble(): Double = scaleNumerator.toDouble() / scaleDenominator

    /**
     * Advances by [rawDeltaTicks] unscaled ticks and returns how many scaled
     * ticks elapsed. Fractional scaled ticks carry over exactly.
     */
    public fun advance(rawDeltaTicks: Long): Long {
        require(rawDeltaTicks >= 0L) { "rawDeltaTicks must be >= 0" }
        rawTicks += rawDeltaTicks
        if (paused || scaleNumerator == 0L) return 0L
        val total = remainder + rawDeltaTicks * scaleNumerator
        val scaled = total / scaleDenominator
        remainder = total % scaleDenominator
        elapsedTicks += scaled
        return scaled
    }

    public fun elapsedSeconds(): Double = elapsedTicks.toDouble() / ticksPerSecond

    public fun reset() {
        elapsedTicks = 0L
        rawTicks = 0L
        remainder = 0L
    }
}

/** Interpolation modes for [ScalarTimeline] keyframes. */
public enum class TimelineInterpolation {
    STEP,
    LINEAR,
    SMOOTH,
}

/**
 * Keyframed scalar track over tick time (camera moves, fades, difficulty
 * ramps). Keys are kept sorted; sampling is a binary search. Times are ticks
 * so playback is deterministic.
 */
public class ScalarTimeline(
    public val interpolation: TimelineInterpolation = TimelineInterpolation.LINEAR,
) {
    private val times: ArrayList<Long> = ArrayList()
    private val values: ArrayList<Float> = ArrayList()

    public val keyCount: Int get() = times.size

    public val isEmpty: Boolean get() = times.isEmpty()

    public fun addKey(
        tick: Long,
        value: Float,
    ): ScalarTimeline {
        val index = lowerBound(tick)
        if (index < times.size && times[index] == tick) {
            values[index] = value
        } else {
            times.add(index, tick)
            values.add(index, value)
        }
        return this
    }

    public fun removeKey(tick: Long): Boolean {
        val index = lowerBound(tick)
        if (index >= times.size || times[index] != tick) return false
        times.removeAt(index)
        values.removeAt(index)
        return true
    }

    public fun durationTicks(): Long = if (times.isEmpty()) 0L else times.last() - times.first()

    /** Value at [tick]; clamps to the end keys outside the keyed range. */
    public fun sample(tick: Long): Float {
        if (times.isEmpty()) return 0f
        if (tick <= times.first()) return values.first()
        if (tick >= times.last()) return values.last()
        val upper = lowerBound(tick)
        if (times[upper] == tick) return values[upper]
        val lower = upper - 1
        val span = (times[upper] - times[lower]).toFloat()
        var t = (tick - times[lower]).toFloat() / span
        t =
            when (interpolation) {
                TimelineInterpolation.STEP -> 0f
                TimelineInterpolation.LINEAR -> t
                TimelineInterpolation.SMOOTH -> t * t * (3f - 2f * t)
            }
        return values[lower] + (values[upper] - values[lower]) * t
    }

    /** Looping sample: wraps [tick] into [firstKey, lastKey). */
    public fun sampleLooping(tick: Long): Float {
        if (times.size < 2) return sample(tick)
        val start = times.first()
        val period = times.last() - start
        if (period <= 0L) return values.first()
        val wrapped = start + ((tick - start) % period + period) % period
        return sample(wrapped)
    }

    public fun clear() {
        times.clear()
        values.clear()
    }

    private fun lowerBound(tick: Long): Int {
        var lo = 0
        var hi = times.size
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (times[mid] < tick) lo = mid + 1 else hi = mid
        }
        return lo
    }
}

/**
 * Repeating interval timer in ticks with drift-free phase: firing times are
 * anchored to the start, so a late poll reports how many intervals were
 * missed instead of silently shifting the schedule.
 */
public class IntervalTimer(
    public val intervalTicks: Long,
    startTick: Long = 0L,
) {
    init {
        require(intervalTicks > 0L) { "intervalTicks must be > 0" }
    }

    private var nextFireTick: Long = startTick + intervalTicks

    public var fireCount: Long = 0L
        private set

    /**
     * Polls at [nowTick]; returns how many intervals elapsed since the last
     * poll (0 = not yet). The phase stays anchored regardless of poll timing.
     */
    public fun poll(nowTick: Long): Long {
        if (nowTick < nextFireTick) return 0L
        val missed = (nowTick - nextFireTick) / intervalTicks + 1
        nextFireTick += missed * intervalTicks
        fireCount += missed
        return missed
    }

    public fun ticksUntilNext(nowTick: Long): Long = maxOf(0L, nextFireTick - nowTick)

    public fun reset(startTick: Long) {
        nextFireTick = startTick + intervalTicks
        fireCount = 0L
    }
}

/** Civil date (proleptic Gregorian) for save-slot timestamps and calendars. */
public data class CivilDate(
    public val year: Int,
    public val month: Int,
    public val day: Int,
) {
    /** Day of week, 0 = Monday .. 6 = Sunday. */
    public fun dayOfWeek(): Int {
        // 1970-01-01 (epoch day 0) was a Thursday (= 3 with Monday = 0).
        val epochDay = CivilTime.daysFromCivil(year, month, day)
        return ((epochDay + 3) % 7 + 7).toInt() % 7
    }

    public fun plusDays(days: Long): CivilDate = CivilTime.civilFromDays(CivilTime.daysFromCivil(year, month, day) + days)

    public fun toIsoString(): String {
        val y = year.toString().padStart(4, '0')
        val m = month.toString().padStart(2, '0')
        val d = day.toString().padStart(2, '0')
        return "$y-$m-$d"
    }
}

/**
 * Days <-> civil date conversion (Howard Hinnant's algorithms), exact for
 * all years, no platform calendar needed. Epoch day 0 = 1970-01-01.
 */
public object CivilTime {
    public fun isLeapYear(year: Int): Boolean = (year % 4 == 0 && year % 100 != 0) || year % 400 == 0

    public fun daysInMonth(
        year: Int,
        month: Int,
    ): Int {
        require(month in 1..12) { "month must be in 1..12" }
        return when (month) {
            1, 3, 5, 7, 8, 10, 12 -> 31
            4, 6, 9, 11 -> 30
            else -> if (isLeapYear(year)) 29 else 28
        }
    }

    public fun daysFromCivil(
        year: Int,
        month: Int,
        day: Int,
    ): Long {
        require(month in 1..12) { "month must be in 1..12" }
        require(day in 1..daysInMonth(year, month)) { "day out of range for $year-$month" }
        val y = if (month <= 2) year - 1 else year
        val era = floorDiv(y, 400)
        val yearOfEra = y - era * 400
        val monthPrime = (month + 9) % 12
        val dayOfYear = (153 * monthPrime + 2) / 5 + day - 1
        val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
        return era * 146097L + dayOfEra - 719468L
    }

    public fun civilFromDays(epochDay: Long): CivilDate {
        val z = epochDay + 719468L
        val era = floorDiv(z, 146097L)
        val dayOfEra = (z - era * 146097L).toInt()
        val yearOfEra =
            (dayOfEra - dayOfEra / 1460 + dayOfEra / 36524 - dayOfEra / 146096) / 365
        val year = yearOfEra + era * 400
        val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
        val monthPrime = (5 * dayOfYear + 2) / 153
        val day = dayOfYear - (153 * monthPrime + 2) / 5 + 1
        val month = if (monthPrime < 10) monthPrime + 3 else monthPrime - 9
        val fullYear = if (month <= 2) year + 1 else year
        return CivilDate(fullYear.toInt(), month, day)
    }

    /** Splits epoch seconds (UTC) into date + time-of-day components. */
    public fun fromEpochSeconds(epochSeconds: Long): Pair<CivilDate, IntArray> {
        val days = floorDiv(epochSeconds, 86400L)
        val secondsOfDay = (epochSeconds - days * 86400L).toInt()
        val time =
            intArrayOf(
                secondsOfDay / 3600,
                secondsOfDay % 3600 / 60,
                secondsOfDay % 60,
            )
        return civilFromDays(days) to time
    }

    public fun toEpochSeconds(
        date: CivilDate,
        hour: Int,
        minute: Int,
        second: Int,
    ): Long {
        require(hour in 0..23 && minute in 0..59 && second in 0..60) { "time of day out of range" }
        return daysFromCivil(date.year, date.month, date.day) * 86400L +
            hour * 3600L + minute * 60L + second
    }

    private fun floorDiv(
        a: Int,
        b: Int,
    ): Int {
        val q = a / b
        return if (a % b != 0 && (a < 0) != (b < 0)) q - 1 else q
    }

    private fun floorDiv(
        a: Long,
        b: Long,
    ): Long {
        val q = a / b
        return if (a % b != 0L && (a < 0) != (b < 0)) q - 1 else q
    }
}

/** Formats a duration for HUD/debug display: "1:23.4", "45.0s", "12ms". */
public object DurationFormat {
    public fun formatMillis(millis: Long): String {
        val sign = if (millis < 0) "-" else ""
        val absMillis = if (millis < 0) -millis else millis
        return when {
            absMillis < 1000L -> "$sign${absMillis}ms"
            absMillis < 60_000L -> {
                val seconds = absMillis / 1000
                val tenths = absMillis % 1000 / 100
                "$sign$seconds.${tenths}s"
            }
            absMillis < 3_600_000L -> {
                val minutes = absMillis / 60_000
                val seconds = absMillis % 60_000 / 1000
                val tenths = absMillis % 1000 / 100
                "$sign$minutes:${seconds.toString().padStart(2, '0')}.$tenths"
            }
            else -> {
                val hours = absMillis / 3_600_000
                val minutes = absMillis % 3_600_000 / 60_000
                val seconds = absMillis % 60_000 / 1000
                "$sign$hours:${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')}"
            }
        }
    }

    public fun formatTicks(
        ticks: Long,
        ticksPerSecond: Int,
    ): String {
        require(ticksPerSecond > 0) { "ticksPerSecond must be > 0" }
        return formatMillis(ticks * 1000L / ticksPerSecond)
    }
}
