package com.audionekt.core.events.internal

import com.audionekt.core.places.api.Area
import com.audionekt.core.places.api.Cursor
import com.audionekt.core.places.api.Ids
import com.audionekt.core.places.api.InvalidParameterException
import com.audionekt.core.places.api.LatLng
import com.audionekt.core.places.api.Page
import com.fasterxml.jackson.annotation.JsonInclude
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.UUID

val STATUSES = setOf("scheduled", "postponed", "rescheduled", "cancelled")

/** Structured postal address for a venue. */
data class VenueAddress(
    /** Primary street address line. */
    val line1: String?,
    /** Optional secondary address line (suite, unit, floor). */
    val line2: String?,
    /** City or locality name. */
    val city: String?,
    /** State, province, or region code. */
    val state: String?,
    /** Postal or ZIP code. */
    val postalCode: String?,
    /** ISO country code or name. */
    val country: String?,
)

/** Full venue record returned by `/venues` endpoints. */
data class Venue(
    /** Unique venue identifier. */
    val id: UUID,
    /** Venue display name. */
    val name: String,
    /** Geographic coordinates of the venue. */
    val location: LatLng,
    /** Structured street address of the venue. */
    val address: VenueAddress,
    /** Optional website URL for the venue. */
    val url: String?,
    /** Optional promotional image URL for the venue. */
    val imageUrl: String?,
    /** Metres from `near`; only when `near` is given. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val distanceM: Double?,
)

/** Compact venue summary embedded inside a [Show]. */
data class VenueSummary(
    /** Unique venue identifier. */
    val id: UUID,
    /** Venue display name. */
    val name: String,
    /** Geographic coordinates of the venue. */
    val location: LatLng,
)

/** Show record returned by `/shows` and `/venues/{id}/shows` endpoints. */
data class Show(
    /** Unique show identifier. */
    val id: UUID,
    /** Show or event title. */
    val name: String,
    /** Scheduled start timestamp in UTC. */
    val startsAt: OffsetDateTime,
    /** Start date in the show's local timezone. */
    val localDate: LocalDate,
    /** IANA timezone identifier for the show's location. */
    val timezone: String,
    /** Whether the start time is not yet announced (`true` means date-only). */
    val timeTba: Boolean,
    /** Current show status (`scheduled`, `postponed`, `rescheduled`, or `cancelled`). */
    val status: String,
    /** Optional primary musical genre. */
    val genre: String?,
    /** Optional musical sub-genre. */
    val subGenre: String?,
    /** Ordered list of billed performers. */
    val performers: List<String>,
    /** Optional ticketing page URL. */
    val ticketUrl: String?,
    /** Optional promotional image URL. */
    val imageUrl: String?,
    /** Venue where the show takes place. */
    val venue: VenueSummary,
    /** Metres from `near` to the venue; only when `near` is given. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val distanceM: Double?,
)

/** Filters for show lists. */
data class ShowFilter(
    /** Inclusive start/end time window for matching shows. */
    val window: TimeWindow,
    /** Allowed show statuses. */
    val statuses: Set<String>,
    /** Optional case-insensitive genre filters. */
    val genres: Set<String>,
    /** Optional set of venue identifiers to restrict results to. */
    val venueIds: Set<UUID>? = null,
)

/** JDBC repository for querying venues and shows from Postgres/PostGIS. */
@Repository
class EventsRepository(
    /** Spring JDBC client used to execute SQL queries. */
    private val jdbc: JdbcClient,
) {
    private val venueColumns =
        """
        v.id, v.name, ST_Y(v.location::geometry) AS lat, ST_X(v.location::geometry) AS lng,
        v.address_line1, v.address_line2, v.city, v.state, v.postal_code, v.country, v.url, v.image_url
        """

    private val showColumns =
        """
        s.id, s.name, s.starts_at, s.local_date, s.timezone, s.time_tba, s.status, s.genre, s.sub_genre,
        s.performers, s.ticket_url, s.image_url,
        v.id AS venue_id, v.name AS venue_name, ST_Y(v.location::geometry) AS lat, ST_X(v.location::geometry) AS lng
        """

    fun venues(
        area: Area?,
        hasUpcomingShows: Boolean?,
        cursor: String?,
        limit: Int,
        now: OffsetDateTime = OffsetDateTime.now(ZoneOffset.UTC),
    ): Page<Venue> {
        val params = mutableMapOf<String, Any>("limit" to limit + 1)
        val where = mutableListOf("TRUE")
        area?.let { where += it.condition("v.location", params) }
        hasUpcomingShows?.let {
            params["upcoming_now"] = now
            val upcoming =
                "EXISTS (SELECT 1 FROM shows s WHERE s.venue_id = v.id AND ${TimeWindow.notBefore("s", "upcoming_now")} " +
                    "AND s.status <> 'cancelled')"
            where += if (it) upcoming else "NOT $upcoming"
        }
        if (area is Area.Near) {
            val distance = area.distance("v.location", params)
            Cursor.decode(cursor, "distance")?.let {
                where += "($distance, v.id) > (:cursor_distance, :cursor_id)"
                params["cursor_distance"] = it.key.toDoubleOrNull() ?: invalidCursor()
                params["cursor_id"] = it.id
            }
            val rows =
                jdbc
                    .sql(
                        "SELECT $venueColumns, $distance AS distance_m FROM venues v WHERE ${where.joinToString(" AND ")} " +
                            "ORDER BY distance_m, v.id LIMIT :limit",
                    ).params(params)
                    .query { rs, _ -> venue(rs, rs.getDouble("distance_m")) }
                    .list()
            return Cursor.page(rows, limit) { Cursor("distance", it.distanceM.toString(), it.id) }
        }
        Cursor.decode(cursor, "name")?.let {
            where += "(v.name, v.id) > (:cursor_name, :cursor_id)"
            params["cursor_name"] = it.key
            params["cursor_id"] = it.id
        }
        val rows =
            jdbc
                .sql("SELECT $venueColumns FROM venues v WHERE ${where.joinToString(" AND ")} ORDER BY v.name, v.id LIMIT :limit")
                .params(params)
                .query { rs, _ -> venue(rs, null) }
                .list()
        return Cursor.page(rows, limit) { Cursor("name", it.name, it.id) }
    }

    fun venuesByIds(ids: List<UUID>): List<Venue> =
        Ids.ordered(
            ids,
            jdbc
                .sql("SELECT $venueColumns FROM venues v WHERE v.id IN (:ids)")
                .param("ids", ids)
                .query { rs, _ -> venue(rs, null) }
                .list(),
        ) { it.id }

    fun venue(id: UUID): Venue? =
        jdbc
            .sql("SELECT $venueColumns FROM venues v WHERE v.id = :id")
            .param("id", id)
            .query { rs, _ -> venue(rs, null) }
            .optional()
            .orElse(null)

    fun shows(
        filter: ShowFilter,
        area: Area?,
        cursor: String?,
        limit: Int,
    ): Page<Show> {
        val params = mutableMapOf<String, Any>("limit" to limit + 1, "statuses" to filter.statuses)
        val where = mutableListOf("s.status IN (:statuses)")
        where += filter.window.conditions("s", params)
        if (filter.genres.isNotEmpty()) {
            where += "lower(s.genre) IN (:genres)"
            params["genres"] = filter.genres.map { it.lowercase() }
        }
        filter.venueIds?.let {
            where += "s.venue_id IN (:venue_ids)"
            params["venue_ids"] = it
        }
        area?.let { where += it.condition("v.location", params) }
        val from = "FROM shows s JOIN venues v ON v.id = s.venue_id"

        if (area is Area.Near) {
            val distance = area.distance("v.location", params)
            Cursor.decode(cursor, "distance")?.let {
                where += "($distance, s.id) > (:cursor_distance, :cursor_id)"
                params["cursor_distance"] = it.key.toDoubleOrNull() ?: invalidCursor()
                params["cursor_id"] = it.id
            }
            val rows =
                jdbc
                    .sql(
                        "SELECT $showColumns, $distance AS distance_m $from WHERE ${where.joinToString(" AND ")} " +
                            "ORDER BY distance_m, s.id LIMIT :limit",
                    ).params(params)
                    .query { rs, _ -> show(rs, rs.getDouble("distance_m")) }
                    .list()
            return Cursor.page(rows, limit) { Cursor("distance", it.distanceM.toString(), it.id) }
        }
        Cursor.decode(cursor, "starts_at")?.let {
            where += "(s.starts_at, s.id) > (:cursor_starts_at, :cursor_id)"
            params["cursor_starts_at"] =
                try {
                    OffsetDateTime.parse(it.key)
                } catch (_: DateTimeParseException) {
                    invalidCursor()
                }
            params["cursor_id"] = it.id
        }
        val rows =
            jdbc
                .sql("SELECT $showColumns $from WHERE ${where.joinToString(" AND ")} ORDER BY s.starts_at, s.id LIMIT :limit")
                .params(params)
                .query { rs, _ -> show(rs, null) }
                .list()
        return Cursor.page(rows, limit) { Cursor("starts_at", it.startsAt.toString(), it.id) }
    }

    fun showsByIds(ids: List<UUID>): List<Show> =
        Ids.ordered(
            ids,
            jdbc
                .sql("SELECT $showColumns FROM shows s JOIN venues v ON v.id = s.venue_id WHERE s.id IN (:ids)")
                .param("ids", ids)
                .query { rs, _ -> show(rs, null) }
                .list(),
        ) { it.id }

    fun show(id: UUID): Show? =
        jdbc
            .sql("SELECT $showColumns FROM shows s JOIN venues v ON v.id = s.venue_id WHERE s.id = :id")
            .param("id", id)
            .query { rs, _ -> show(rs, null) }
            .optional()
            .orElse(null)

    private fun venue(
        rs: ResultSet,
        distance: Double?,
    ) = Venue(
        rs.getObject("id", UUID::class.java),
        rs.getString("name"),
        LatLng(rs.getDouble("lat"), rs.getDouble("lng")),
        VenueAddress(
            rs.getString("address_line1"),
            rs.getString("address_line2"),
            rs.getString("city"),
            rs.getString("state"),
            rs.getString("postal_code"),
            rs.getString("country"),
        ),
        rs.getString("url"),
        rs.getString("image_url"),
        distance,
    )

    private fun show(
        rs: ResultSet,
        distance: Double?,
    ): Show {
        @Suppress("UNCHECKED_CAST")
        val performers = (rs.getArray("performers").array as Array<String>).toList()
        return Show(
            rs.getObject("id", UUID::class.java),
            rs.getString("name"),
            rs.getObject("starts_at", OffsetDateTime::class.java),
            rs.getObject("local_date", LocalDate::class.java),
            rs.getString("timezone"),
            rs.getBoolean("time_tba"),
            rs.getString("status"),
            rs.getString("genre"),
            rs.getString("sub_genre"),
            performers,
            rs.getString("ticket_url"),
            rs.getString("image_url"),
            VenueSummary(
                rs.getObject("venue_id", UUID::class.java),
                rs.getString("venue_name"),
                LatLng(rs.getDouble("lat"), rs.getDouble("lng")),
            ),
            distance,
        )
    }

    private fun invalidCursor(): Nothing = throw InvalidParameterException("cursor", "invalid cursor")
}
