package com.audionekt.core.events.internal

import com.audionekt.core.places.api.InvalidParameterException
import java.time.Duration
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeParseException

/**
 * One end of a `from`/`to` window: an instant (`2027-01-15T02:00:00Z`, any offset) or a
 * date (`2027-01-15`). A date is the show's local date, so `to=2027-01-15` includes a show
 * at 23:30 that night in Chicago even though it starts on the 16th in UTC.
 */
sealed interface Bound {
    /** Exact timestamp bound in UTC. */
    data class At(
        /** UTC instant marking this bound. */
        val instant: OffsetDateTime,
    ) : Bound

    /** Calendar date bound interpreted in each show's local timezone. */
    data class OnDate(
        /** Local calendar date marking this bound. */
        val date: LocalDate,
    ) : Bound

    companion object {
        fun parse(
            value: String?,
            parameter: String,
        ): Bound? {
            if (value == null) return null
            return try {
                if (value.length ==
                    10
                ) {
                    OnDate(LocalDate.parse(value))
                } else {
                    At(OffsetDateTime.parse(value).withOffsetSameInstant(ZoneOffset.UTC))
                }
            } catch (_: DateTimeParseException) {
                throw InvalidParameterException(parameter, "$parameter must be an ISO-8601 date-time with offset or a date")
            }
        }
    }
}

/**
 * An inclusive `from`/`to` window. Defaults: now to 90 days from now. With an instant `from`,
 * TBA shows match through the end of their local date (see [notBefore]).
 */
data class TimeWindow(
    /** Inclusive lower bound of the show window. */
    val from: Bound,
    /** Inclusive upper bound of the show window. */
    val to: Bound,
) {
    /** SQL conditions on a shows alias [s]; parameters go into [params]. */
    fun conditions(
        s: String,
        params: MutableMap<String, Any>,
    ): List<String> =
        listOf(
            when (from) {
                is Bound.At -> notBefore(s, "from_at").also { params["from_at"] = from.instant }
                is Bound.OnDate -> "$s.local_date >= :from_date".also { params["from_date"] = from.date }
            },
            when (to) {
                is Bound.At -> "$s.starts_at <= :to_at".also { params["to_at"] = to.instant }
                is Bound.OnDate -> "$s.local_date <= :to_date".also { params["to_date"] = to.date }
            },
        )

    companion object {
        val DEFAULT_SPAN: Duration = Duration.ofDays(90)

        /**
         * Shows of alias [s] starting at or after the instant in parameter [param]. A TBA show is
         * stored at local midnight, so it counts until the end of its local date instead.
         */
        fun notBefore(
            s: String,
            param: String,
        ): String =
            "($s.starts_at >= :$param OR ($s.time_tba AND " +
                "$s.local_date >= (CAST(:$param AS timestamptz) AT TIME ZONE $s.timezone)::date))"

        fun parse(
            from: String?,
            to: String?,
            now: OffsetDateTime = OffsetDateTime.now(ZoneOffset.UTC),
        ): TimeWindow {
            val window =
                TimeWindow(
                    Bound.parse(from, "from") ?: Bound.At(now),
                    Bound.parse(to, "to") ?: Bound.At(now.plus(DEFAULT_SPAN)),
                )
            val (f, t) = window
            val reversed =
                (f is Bound.At && t is Bound.At && f.instant.isAfter(t.instant)) ||
                    (f is Bound.OnDate && t is Bound.OnDate && f.date.isAfter(t.date))
            if (reversed) throw InvalidParameterException("from", "from must not be after to")
            return window
        }
    }
}
