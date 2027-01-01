package com.audionekt.core.events.internal

import com.audionekt.core.places.api.Cursor
import com.audionekt.core.places.api.InvalidParameterException
import com.audionekt.core.places.api.LatLng
import com.audionekt.core.places.api.Page
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.sql.Types
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.UUID

/**
 * A user-created show as its host sees it: both location points for a private-location show.
 * Never return this to anyone but the host.
 */
data class HostedShow(
    /** Show id. */
    val id: UUID,
    /** Host's user id. */
    val hostUserId: UUID,
    /** Title. */
    val name: String,
    /** Free-text description. */
    val description: String?,
    /** Start, as a UTC instant. */
    val startsAt: OffsetDateTime,
    /** End, after the start; optional. */
    val endsAt: OffsetDateTime?,
    /** Local date of the start in [timezone]. */
    val localDate: LocalDate,
    /** IANA time zone of the metro the show is in. */
    val timezone: String,
    /** `scheduled` or `cancelled`. */
    val status: String,
    /** Optional genre. */
    val genre: String?,
    /** Performer names. */
    val performers: List<String>,
    /** Optional ticket or info link. */
    val ticketUrl: String?,
    /** The venue, for a show at a known venue; null for a private location. */
    val venue: VenueSummary?,
    /** The exact point the host gave, for a private location. Host only. */
    val locationExact: LatLng?,
    /** The jittered point everyone else gets, for a private location. */
    val locationPublic: LatLng?,
    /** `public` or `friends`. */
    val visibility: String,
    /** Who besides the host may see the exact point: `nobody`, `friends` or `everyone`. */
    val revealExactTo: String,
    /** Waiver version the host accepted for a private location. */
    val waiverVersion: String?,
    /** When the host accepted it. */
    val waiverAcceptedAt: OffsetDateTime?,
    /** When the show was created. */
    val createdAt: OffsetDateTime,
    /** When the show last changed. */
    val updatedAt: OffsetDateTime,
    /** True when posted by a verified manager of [venue] under the `venue-shows` flag. */
    val isVerifiedVenueShow: Boolean = false,
)

/** Everything a create or update writes, already validated. */
data class UserShowValues(
    val name: String,
    val description: String?,
    val startsAt: OffsetDateTime,
    val endsAt: OffsetDateTime?,
    val localDate: LocalDate,
    val timezone: String,
    val genre: String?,
    val performers: List<String>,
    val ticketUrl: String?,
    val venueId: UUID?,
    val locationExact: LatLng?,
    val visibility: String,
    val revealExactTo: String,
    /** Set when the host accepts the waiver in this request; otherwise the stored one is kept. */
    val waiverVersion: String?,
    /** True when posted by a verified manager of [venueId]. */
    val isVerifiedVenueShow: Boolean = false,
)

/** A fresh jitter: [distanceM] metres from the exact point on bearing [azimuth] (radians). */
data class Jitter(
    val distanceM: Double,
    val azimuth: Double,
)

@Repository
class UserShowsRepository(
    private val jdbc: JdbcClient,
) {
    private val columns =
        """
        s.id, s.host_user_id, s.name, s.description, s.starts_at, s.ends_at, s.local_date, s.timezone, s.status, s.genre,
        s.performers, s.ticket_url, s.visibility, s.reveal_exact_to, s.waiver_version, s.waiver_accepted_at,
        s.is_verified_venue_show, s.created_at, s.updated_at,
        v.id AS venue_id, v.name AS venue_name, ST_Y(v.location::geometry) AS venue_lat, ST_X(v.location::geometry) AS venue_lng,
        ST_Y(s.location_exact::geometry) AS exact_lat, ST_X(s.location_exact::geometry) AS exact_lng,
        ST_Y(s.location_public::geometry) AS public_lat, ST_X(s.location_public::geometry) AS public_lng
        """

    /** A user-created show, whoever hosts it; callers check the host. */
    fun find(id: UUID): HostedShow? =
        jdbc
            .sql("SELECT $columns FROM shows s LEFT JOIN venues v ON v.id = s.venue_id WHERE s.id = :id AND s.source = 'user'")
            .param("id", id)
            .query { rs, _ -> hosted(rs) }
            .optional()
            .orElse(null)

    /** Shows [hostUserId] hosts, cancelled ones included, latest start first. */
    fun hostedBy(
        hostUserId: UUID,
        cursor: String?,
        limit: Int,
        includeDiy: Boolean = true,
        includeVerifiedVenue: Boolean = false,
    ): Page<HostedShow> {
        val params = mutableMapOf<String, Any>("host" to hostUserId, "limit" to limit + 1)
        val kind =
            when {
                includeDiy && includeVerifiedVenue -> "TRUE"
                includeVerifiedVenue -> "s.is_verified_venue_show"
                includeDiy -> "NOT s.is_verified_venue_show"
                else -> "FALSE"
            }
        var after = ""
        Cursor.decode(cursor, "starts_at")?.let {
            after = "AND (s.starts_at, s.id) < (:cursor_starts_at, :cursor_id)"
            params["cursor_starts_at"] =
                try {
                    OffsetDateTime.parse(it.key)
                } catch (_: DateTimeParseException) {
                    throw InvalidParameterException("cursor", "invalid cursor")
                }
            params["cursor_id"] = it.id
        }
        val rows =
            jdbc
                .sql(
                    "SELECT $columns FROM shows s LEFT JOIN venues v ON v.id = s.venue_id " +
                        "WHERE s.source = 'user' AND s.host_user_id = :host AND $kind $after " +
                        "ORDER BY s.starts_at DESC, s.id DESC LIMIT :limit",
                ).params(params)
                .query { rs, _ -> hosted(rs) }
                .list()
        return Cursor.page(rows, limit) { Cursor("starts_at", it.startsAt.toString(), it.id) }
    }

    fun venueLocation(id: UUID): LatLng? =
        jdbc
            .sql("SELECT ST_Y(location::geometry) AS lat, ST_X(location::geometry) AS lng FROM venues WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> LatLng(rs.getDouble("lat"), rs.getDouble("lng")) }
            .optional()
            .orElse(null)

    fun insert(
        hostUserId: UUID,
        values: UserShowValues,
        jitter: Jitter,
    ): UUID =
        bind(
            jdbc.sql(
                """
                INSERT INTO shows (
                    source, host_user_id, venue_id, name, description, starts_at, ends_at, local_date, timezone, genre,
                    performers, ticket_url, visibility, reveal_exact_to, location_exact, location_public,
                    waiver_version, waiver_accepted_at, is_verified_venue_show
                )
                VALUES (
                    'user', :host, :venue_id, :name, :description, :starts_at, :ends_at, :local_date, :timezone, :genre,
                    :performers, :ticket_url, :visibility, :reveal_exact_to, $EXACT,
                    ST_Project($EXACT, :jitter_m, :azimuth),
                    :waiver_version, CASE WHEN CAST(:waiver_version AS text) IS NOT NULL THEN now() END,
                    :is_verified_venue_show
                )
                RETURNING id
                """,
            ),
            values,
            jitter,
        ).param("host", hostUserId)
            .query(UUID::class.java)
            .single()

    /**
     * Writes [values]. The public point is kept while the exact point stays within
     * [regenerateAfterM] of where it was and the public point stays within [minM]–[maxM] of the
     * new exact point, give or take [regenerateAfterM]; otherwise it's regenerated from [jitter].
     */
    fun update(
        id: UUID,
        values: UserShowValues,
        jitter: Jitter,
        minM: Double,
        maxM: Double,
        regenerateAfterM: Double,
    ) {
        bind(
            jdbc.sql(
                """
                UPDATE shows SET
                    venue_id = :venue_id, name = :name, description = :description, starts_at = :starts_at,
                    ends_at = :ends_at, local_date = :local_date, timezone = :timezone, genre = :genre,
                    performers = :performers, ticket_url = :ticket_url, visibility = :visibility,
                    reveal_exact_to = :reveal_exact_to,
                    location_public = CASE
                        WHEN $EXACT IS NULL THEN NULL
                        WHEN location_exact IS NOT NULL
                            AND ST_Distance(location_exact, $EXACT) <= :regen_m
                            AND ST_Distance(location_public, $EXACT) BETWEEN :min_m - :regen_m AND :max_m + :regen_m
                            THEN location_public
                        ELSE ST_Project($EXACT, :jitter_m, :azimuth)
                    END,
                    location_exact = $EXACT,
                    waiver_version = coalesce(CAST(:waiver_version AS text), waiver_version),
                    waiver_accepted_at = CASE WHEN CAST(:waiver_version AS text) IS NOT NULL THEN now() ELSE waiver_accepted_at END,
                    is_verified_venue_show = :is_verified_venue_show,
                    updated_at = now()
                WHERE id = :id
                """,
            ),
            values,
            jitter,
        ).param("id", id)
            .param("regen_m", regenerateAfterM)
            .param("min_m", minM)
            .param("max_m", maxM)
            .update()
    }

    fun cancel(id: UUID) {
        jdbc
            .sql("UPDATE shows SET status = 'cancelled', updated_at = now() WHERE id = :id AND status <> 'cancelled'")
            .param("id", id)
            .update()
    }

    private fun bind(
        spec: JdbcClient.StatementSpec,
        values: UserShowValues,
        jitter: Jitter,
    ): JdbcClient.StatementSpec =
        spec
            .param("venue_id", values.venueId, Types.OTHER)
            .param("name", values.name)
            .param("description", values.description, Types.VARCHAR)
            .param("starts_at", values.startsAt)
            .param("ends_at", values.endsAt, Types.TIMESTAMP_WITH_TIMEZONE)
            .param("local_date", values.localDate)
            .param("timezone", values.timezone)
            .param("genre", values.genre, Types.VARCHAR)
            .param("performers", values.performers.toTypedArray())
            .param("ticket_url", values.ticketUrl, Types.VARCHAR)
            .param("visibility", values.visibility)
            .param("reveal_exact_to", values.revealExactTo)
            .param("exact_wkt", values.locationExact?.let { "SRID=4326;POINT(${it.lng} ${it.lat})" }, Types.VARCHAR)
            .param("jitter_m", jitter.distanceM)
            .param("azimuth", jitter.azimuth)
            .param("waiver_version", values.waiverVersion, Types.VARCHAR)
            .param("is_verified_venue_show", values.isVerifiedVenueShow)

    private fun hosted(rs: ResultSet): HostedShow {
        @Suppress("UNCHECKED_CAST")
        val performers = (rs.getArray("performers").array as Array<String>).toList()
        val venueId = rs.getObject("venue_id", UUID::class.java)
        return HostedShow(
            id = rs.getObject("id", UUID::class.java),
            hostUserId = rs.getObject("host_user_id", UUID::class.java),
            name = rs.getString("name"),
            description = rs.getString("description"),
            startsAt = rs.getObject("starts_at", OffsetDateTime::class.java),
            endsAt = rs.getObject("ends_at", OffsetDateTime::class.java),
            localDate = rs.getObject("local_date", LocalDate::class.java),
            timezone = rs.getString("timezone"),
            status = rs.getString("status"),
            genre = rs.getString("genre"),
            performers = performers,
            ticketUrl = rs.getString("ticket_url"),
            venue =
                venueId?.let {
                    VenueSummary(it, rs.getString("venue_name"), LatLng(rs.getDouble("venue_lat"), rs.getDouble("venue_lng")))
                },
            locationExact = point(rs, "exact"),
            locationPublic = point(rs, "public"),
            visibility = rs.getString("visibility"),
            revealExactTo = rs.getString("reveal_exact_to"),
            waiverVersion = rs.getString("waiver_version"),
            waiverAcceptedAt = rs.getObject("waiver_accepted_at", OffsetDateTime::class.java),
            createdAt = rs.getObject("created_at", OffsetDateTime::class.java),
            updatedAt = rs.getObject("updated_at", OffsetDateTime::class.java),
            isVerifiedVenueShow = rs.getBoolean("is_verified_venue_show"),
        )
    }

    private fun point(
        rs: ResultSet,
        prefix: String,
    ): LatLng? {
        val lat = rs.getDouble("${prefix}_lat")
        if (rs.wasNull()) return null
        return LatLng(lat, rs.getDouble("${prefix}_lng"))
    }

    companion object {
        private const val EXACT = "ST_GeogFromText(CAST(:exact_wkt AS text))"
    }
}
