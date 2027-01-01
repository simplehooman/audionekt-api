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

/** Venue reads (`has_upcoming_shows`) count listed shows, plus verified venue shows when `venue-shows` is on. */
private fun publicSource(includeVerifiedVenueShows: Boolean): String =
    if (includeVerifiedVenueShows) "(s.source <> 'user' OR s.is_verified_venue_show)" else "s.source <> 'user'"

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

/** Provenance and attribution metadata for an upstream data source backing a venue. */
data class VenueSource(
    /** Upstream source key (for example, `ticketmaster`, `osm`, or `overture`). */
    val source: String,
    /** Stable identifier assigned by the upstream source. */
    val sourceId: String,
    /** Data license identifier (for example, `ODbL-1.0`). */
    val license: String,
    /** Required attribution text for the source. */
    val attribution: String,
    /** Timestamp when this source record was last synced. */
    val lastSyncedAt: OffsetDateTime,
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
    /** Upstream data sources backing this venue, with license and attribution. */
    val sources: List<VenueSource> = emptyList(),
    /** Set by the venue's managers. */
    val description: String? = null,
    /** When a claim on it was first approved; null while nobody manages it. */
    val claimedAt: OffsetDateTime? = null,
    /** Whether the current signed-in viewer is a manager of this venue. */
    val isManagedByViewer: Boolean = false,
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
    /** The venue; null for a user-created show at a private location. */
    val venue: VenueSummary?,
    /**
     * Where the show is, as far as the viewer may know: the venue's point, or for a private
     * location the exact point (host, or allowed by `reveal_exact_to`) or the approximate public one.
     */
    val location: LatLng,
    /** `exact` or `approximate` (a private location's public point, 200 to 400 m off). */
    val locationPrecision: String,
    /** Host of a user-created show; null for listed (Ticketmaster) shows. */
    val hostUserId: UUID?,
    /** User-created shows only. */
    val description: String?,
    /** User-created shows only, when the host gave one. */
    val endsAt: OffsetDateTime?,
    /** Metres from `near` to [location]; only when `near` is given. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val distanceM: Double?,
    /** True when posted by a verified manager of [venue] under the `venue-shows` flag. */
    val isVerifiedVenueShow: Boolean = false,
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
        v.address_line1, v.address_line2, v.city, v.state, v.postal_code, v.country, v.url, v.image_url,
        v.description, v.claimed_at
        """

    private fun showColumns(viewer: ViewerSql) =
        """
        s.id, s.name, s.starts_at, s.local_date, s.timezone, s.time_tba, s.status, s.genre, s.sub_genre,
        s.performers, s.ticket_url, s.image_url, s.host_user_id, s.description, s.ends_at, s.is_verified_venue_show,
        v.id AS venue_id, v.name AS venue_name, ST_Y(v.location::geometry) AS venue_lat, ST_X(v.location::geometry) AS venue_lng,
        ST_Y(${viewer.point}::geometry) AS lat, ST_X(${viewer.point}::geometry) AS lng, ${viewer.exact} AS exact
        """

    private val showsFrom = "FROM shows s LEFT JOIN venues v ON v.id = s.venue_id"

    fun venues(
        area: Area?,
        hasUpcomingShows: Boolean?,
        cursor: String?,
        limit: Int,
        now: OffsetDateTime = OffsetDateTime.now(ZoneOffset.UTC),
        viewerId: UUID? = null,
        includeVerifiedVenueShows: Boolean = false,
    ): Page<Venue> {
        val params = mutableMapOf<String, Any>("limit" to limit + 1)
        val where = mutableListOf("TRUE")
        area?.let { where += it.condition("v.location", params) }
        hasUpcomingShows?.let {
            params["upcoming_now"] = now
            val upcoming =
                "EXISTS (SELECT 1 FROM shows s WHERE s.venue_id = v.id AND ${TimeWindow.notBefore("s", "upcoming_now")} " +
                    "AND s.status <> 'cancelled' AND ${publicSource(includeVerifiedVenueShows)})"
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
                    .enrich(viewerId)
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
                .enrich(viewerId)
        return Cursor.page(rows, limit) { Cursor("name", it.name, it.id) }
    }

    fun venuesByIds(
        ids: List<UUID>,
        viewerId: UUID? = null,
    ): List<Venue> =
        Ids.ordered(
            ids,
            jdbc
                .sql("SELECT $venueColumns FROM venues v WHERE v.id IN (:ids)")
                .param("ids", ids)
                .query { rs, _ -> venue(rs, null) }
                .list()
                .enrich(viewerId),
        ) { it.id }

    fun venue(
        id: UUID,
        viewerId: UUID? = null,
    ): Venue? {
        val found =
            jdbc
                .sql("SELECT $venueColumns FROM venues v WHERE v.id = :id")
                .param("id", id)
                .query { rs, _ -> venue(rs, null) }
                .optional()
                .orElse(null) ?: return null
        val managed = viewerId?.let { managedVenueIds(it, listOf(id)) }.orEmpty()
        return found.copy(sources = venueSources(listOf(id))[id].orEmpty(), isManagedByViewer = id in managed)
    }

    /** Sources of each venue in [ids], sorted by source and source id; one query. */
    private fun venueSources(ids: Collection<UUID>): Map<UUID, List<VenueSource>> {
        if (ids.isEmpty()) return emptyMap()
        return jdbc
            .sql(
                """
                SELECT venue_id, source, source_id, license, attribution, last_synced_at
                FROM venue_sources WHERE venue_id IN (:ids) ORDER BY venue_id, source, source_id
                """,
            ).param("ids", ids)
            .query { rs, _ ->
                rs.getObject("venue_id", UUID::class.java) to
                    VenueSource(
                        rs.getString("source"),
                        rs.getString("source_id"),
                        rs.getString("license"),
                        rs.getString("attribution"),
                        rs.getObject("last_synced_at", OffsetDateTime::class.java),
                    )
            }.list()
            .groupBy({ it.first }, { it.second })
    }

    /** Subset of [ids] managed by [userId]; one batched query. */
    private fun managedVenueIds(
        userId: UUID,
        ids: Collection<UUID>,
    ): Set<UUID> {
        if (ids.isEmpty()) return emptySet()
        return jdbc
            .sql("SELECT venue_id FROM venue_managers WHERE user_id = :user_id AND venue_id IN (:ids)")
            .param("user_id", userId)
            .param("ids", ids)
            .query { rs, _ -> rs.getObject("venue_id", UUID::class.java) }
            .set()
    }

    private fun List<Venue>.enrich(viewerId: UUID?): List<Venue> {
        if (isEmpty()) return this
        val ids = map { it.id }
        val byVenue = venueSources(ids)
        val managed = viewerId?.let { managedVenueIds(it, ids) }.orEmpty()
        return map { it.copy(sources = byVenue[it.id].orEmpty(), isManagedByViewer = it.id in managed) }
    }

    /**
     * Shows [viewer] may see. Area filters and distance use the point they may see, never a
     * private exact point they may not, or the filter itself would leak it.
     */
    fun shows(
        viewer: Viewer,
        filter: ShowFilter,
        area: Area?,
        cursor: String?,
        limit: Int,
    ): Page<Show> {
        val params = mutableMapOf<String, Any>("limit" to limit + 1, "statuses" to filter.statuses)
        val sql = viewer.sql(params)
        val showColumns = showColumns(sql)
        val where = mutableListOf("s.status IN (:statuses)", sql.visible)
        where += filter.window.conditions("s", params)
        if (filter.genres.isNotEmpty()) {
            where += "lower(s.genre) IN (:genres)"
            params["genres"] = filter.genres.map { it.lowercase() }
        }
        filter.venueIds?.let {
            where += "s.venue_id IN (:venue_ids)"
            params["venue_ids"] = it
        }
        area?.let { where += it.condition(sql.point, params) }
        val from = showsFrom

        if (area is Area.Near) {
            val distance = area.distance(sql.point, params)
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

    fun showsByIds(
        viewer: Viewer,
        ids: List<UUID>,
    ): List<Show> {
        val params = mutableMapOf<String, Any>("ids" to ids)
        val sql = viewer.sql(params)
        return Ids.ordered(
            ids,
            jdbc
                .sql("SELECT ${showColumns(sql)} $showsFrom WHERE s.id IN (:ids) AND ${sql.visible}")
                .params(params)
                .query { rs, _ -> show(rs, null) }
                .list(),
        ) { it.id }
    }

    fun show(
        viewer: Viewer,
        id: UUID,
    ): Show? {
        val params = mutableMapOf<String, Any>("id" to id)
        val sql = viewer.sql(params)
        return jdbc
            .sql("SELECT ${showColumns(sql)} $showsFrom WHERE s.id = :id AND ${sql.visible}")
            .params(params)
            .query { rs, _ -> show(rs, null) }
            .optional()
            .orElse(null)
    }

    fun visibleShowIds(
        viewer: Viewer,
        ids: Collection<UUID>,
    ): Set<UUID> {
        val params = mutableMapOf<String, Any>("ids" to ids)
        val sql = viewer.sql(params)
        return jdbc
            .sql("SELECT s.id $showsFrom WHERE s.id IN (:ids) AND ${sql.visible}")
            .params(params)
            .query { rs, _ -> rs.getObject("id", UUID::class.java) }
            .set()
    }

    fun existingVenueIds(ids: Collection<UUID>): Set<UUID> =
        jdbc
            .sql("SELECT id FROM venues WHERE id IN (:ids)")
            .param("ids", ids)
            .query { rs, _ -> rs.getObject("id", UUID::class.java) }
            .set()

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
        description = rs.getString("description"),
        claimedAt = rs.getObject("claimed_at", OffsetDateTime::class.java),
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
            rs.getObject("venue_id", UUID::class.java)?.let {
                VenueSummary(it, rs.getString("venue_name"), LatLng(rs.getDouble("venue_lat"), rs.getDouble("venue_lng")))
            },
            LatLng(rs.getDouble("lat"), rs.getDouble("lng")),
            if (rs.getBoolean("exact")) "exact" else "approximate",
            rs.getObject("host_user_id", UUID::class.java),
            rs.getString("description"),
            rs.getObject("ends_at", OffsetDateTime::class.java),
            distance,
            rs.getBoolean("is_verified_venue_show"),
        )
    }

    private fun invalidCursor(): Nothing = throw InvalidParameterException("cursor", "invalid cursor")
}
