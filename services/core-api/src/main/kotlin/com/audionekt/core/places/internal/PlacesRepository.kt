package com.audionekt.core.places.internal

import com.audionekt.core.places.api.Area
import com.audionekt.core.places.api.Cursor
import com.audionekt.core.places.api.Ids
import com.audionekt.core.places.api.LatLng
import com.audionekt.core.places.api.MetroRef
import com.audionekt.core.places.api.Neighborhood
import com.audionekt.core.places.api.Page
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonRawValue
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.util.UUID

val CATEGORIES = setOf("recording_studio", "rehearsal_space", "record_store", "instrument_store")

/** Structured postal address for a place. */
data class Address(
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

/** Summary place record returned by `/places` list and batch endpoints. */
data class PlaceSummary(
    /** Unique place identifier. */
    val id: UUID,
    /** Place display name. */
    val name: String,
    /** Place category (`recording_studio`, `rehearsal_space`, `record_store`, or `instrument_store`). */
    val category: String,
    /** Geographic coordinates of the place. */
    val location: LatLng,
    /** Structured street address of the place. */
    val address: Address,
    /** Optional website URL. */
    val website: String?,
    /** Optional phone number. */
    val phone: String?,
    /** Metres from `near`; only when `near` is given. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val distanceM: Double?,
    /** The open data sources the place came from, with license and attribution. */
    val sources: List<PlaceSource> = emptyList(),
    /** Set by the place's managers. */
    val description: String? = null,
    /** When a claim on it was first approved; null while nobody manages it. */
    val claimedAt: OffsetDateTime? = null,
)

/** Provenance and attribution metadata for an upstream data source backing a place. */
data class PlaceSource(
    /** Upstream source key (for example, `osm` or `overture`). */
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

/** Full place record returned by `GET /places/{id}`. */
data class PlaceDetail(
    /** Unique place identifier. */
    val id: UUID,
    /** Place display name. */
    val name: String,
    /** Place category (`recording_studio`, `rehearsal_space`, `record_store`, or `instrument_store`). */
    val category: String,
    /** Geographic coordinates of the place. */
    val location: LatLng,
    /** Structured street address of the place. */
    val address: Address,
    /** Optional website URL. */
    val website: String?,
    /** Optional phone number. */
    val phone: String?,
    /** Slug of the metro containing this place. */
    val metro: String,
    /** Open data sources backing this place, with license and attribution. */
    val sources: List<PlaceSource>,
    /** Set by the place's managers. */
    val description: String? = null,
    /** When a claim on it was first approved; null while nobody manages it. */
    val claimedAt: OffsetDateTime? = null,
)

/** Metro area returned by `GET /metros/nearest`, including distance from the query point. */
data class Metro(
    /** URL-safe metro identifier (for example, `chicago`). */
    val slug: String,
    /** Metro display name. */
    val name: String,
    /** IANA timezone identifier for the metro. */
    val timezone: String,
    /** Representative center coordinates of the metro. */
    val center: LatLng,
    /** Distance in metres from the requested point to the metro center. */
    val distanceM: Double,
)

/** Metro area detail returned by `GET /metros/{slug}` and `GET /metros?ids=`. */
data class MetroDetail(
    /** Metro id, as in a profile's `home_metro_id`. */
    val id: UUID,
    /** URL-safe metro identifier (for example, `chicago`). */
    val slug: String,
    /** Metro display name. */
    val name: String,
    /** IANA timezone identifier for the metro. */
    val timezone: String,
    /** Representative center coordinates of the metro. */
    val center: LatLng,
)

/** Neighborhood item returned by `GET /metros/{slug}/neighborhoods`. */
data class NeighborhoodSummary(
    /** URL-safe neighborhood slug. */
    val slug: String,
    /** Display name of the neighborhood. */
    val name: String,
    /** Simplified GeoJSON MultiPolygon; only with `geometry=true`. */
    @get:JsonRawValue @get:JsonInclude(JsonInclude.Include.NON_NULL) val geometry: String?,
)

/** JDBC repository for querying places, metros, and neighborhoods from Postgres/PostGIS. */
@Repository
class PlacesRepository(
    /** Spring JDBC client used to execute SQL queries. */
    private val jdbc: JdbcClient,
) {
    private val columns =
        """
        p.id, p.name, p.category, ST_Y(p.location::geometry) AS lat, ST_X(p.location::geometry) AS lng,
        p.address_line1, p.address_line2, p.city, p.state, p.postal_code, p.country, p.website, p.phone,
        p.description, p.claimed_at
        """

    fun byIds(ids: List<UUID>): List<PlaceSummary> =
        Ids.ordered(
            ids,
            jdbc
                .sql("SELECT $columns FROM places p WHERE p.id IN (:ids)")
                .param("ids", ids)
                .query { rs, _ -> summary(rs, null) }
                .list()
                .withSources(),
        ) { it.id }

    fun list(
        categories: Set<String>,
        area: Area?,
        cursor: String?,
        limit: Int,
    ): Page<PlaceSummary> {
        val params = mutableMapOf<String, Any>("limit" to limit + 1)
        val where = mutableListOf("TRUE")
        if (categories.isNotEmpty()) {
            where += "p.category IN (:categories)"
            params["categories"] = categories
        }
        area?.let { where += it.condition("p.location", params) }

        if (area is Area.Near) {
            val distance = area.distance("p.location", params)
            Cursor.decode(cursor, "distance")?.let {
                where += "($distance, p.id) > (:cursor_distance, :cursor_id)"
                params["cursor_distance"] = it.key.toDoubleOrNull() ?: invalidCursor()
                params["cursor_id"] = it.id
            }
            val rows =
                jdbc
                    .sql(
                        "SELECT $columns, $distance AS distance_m FROM places p WHERE ${where.joinToString(
                            " AND ",
                        )} ORDER BY distance_m, p.id LIMIT :limit",
                    ).params(params)
                    .query { rs, _ -> summary(rs, rs.getDouble("distance_m")) }
                    .list()
                    .withSources()
            return Cursor.page(rows, limit) { Cursor("distance", it.distanceM.toString(), it.id) }
        }

        Cursor.decode(cursor, "name")?.let {
            where += "(p.name, p.id) > (:cursor_name, :cursor_id)"
            params["cursor_name"] = it.key
            params["cursor_id"] = it.id
        }
        val rows =
            jdbc
                .sql("SELECT $columns FROM places p WHERE ${where.joinToString(" AND ")} ORDER BY p.name, p.id LIMIT :limit")
                .params(params)
                .query { rs, _ -> summary(rs, null) }
                .list()
                .withSources()
        return Cursor.page(rows, limit) { Cursor("name", it.name, it.id) }
    }

    fun find(id: UUID): PlaceDetail? {
        val sources = sources(listOf(id))[id].orEmpty()
        return jdbc
            .sql(
                "SELECT $columns, m.slug AS metro FROM places p JOIN metros m ON m.id = p.metro_id WHERE p.id = :id",
            ).param("id", id)
            .query { rs, _ ->
                val s = summary(rs, null)
                PlaceDetail(
                    s.id,
                    s.name,
                    s.category,
                    s.location,
                    s.address,
                    s.website,
                    s.phone,
                    rs.getString("metro"),
                    sources,
                    s.description,
                    s.claimedAt,
                )
            }.optional()
            .orElse(null)
    }

    /** Sources of each place in [ids], sorted by source and source id; one query. */
    private fun sources(ids: Collection<UUID>): Map<UUID, List<PlaceSource>> {
        if (ids.isEmpty()) return emptyMap()
        return jdbc
            .sql(
                """
                SELECT place_id, source, source_id, license, attribution, last_synced_at
                FROM place_sources WHERE place_id IN (:ids) ORDER BY place_id, source, source_id
                """,
            ).param("ids", ids)
            .query { rs, _ ->
                rs.getObject("place_id", UUID::class.java) to
                    PlaceSource(
                        rs.getString("source"),
                        rs.getString("source_id"),
                        rs.getString("license"),
                        rs.getString("attribution"),
                        rs.getObject("last_synced_at", OffsetDateTime::class.java),
                    )
            }.list()
            .groupBy({ it.first }, { it.second })
    }

    private fun List<PlaceSummary>.withSources(): List<PlaceSummary> {
        val byPlace = sources(map { it.id })
        return map { it.copy(sources = byPlace[it.id].orEmpty()) }
    }

    private val metroColumns = "id, slug, name, timezone, ST_Y(center::geometry) AS lat, ST_X(center::geometry) AS lng"

    fun metro(slug: String): MetroDetail? =
        jdbc
            .sql("SELECT $metroColumns FROM metros WHERE slug = :slug")
            .param("slug", slug)
            .query { rs, _ -> metroDetail(rs) }
            .optional()
            .orElse(null)

    /** Metros in [ids], in that order, skipping unknown ids. */
    fun metrosByIds(ids: List<UUID>): List<MetroDetail> =
        Ids.ordered(
            ids,
            jdbc
                .sql("SELECT $metroColumns FROM metros WHERE id IN (:ids)")
                .param("ids", ids)
                .query { rs, _ -> metroDetail(rs) }
                .list(),
        ) { it.id }

    private fun metroDetail(rs: ResultSet) =
        MetroDetail(
            rs.getObject("id", UUID::class.java),
            rs.getString("slug"),
            rs.getString("name"),
            rs.getString("timezone"),
            LatLng(rs.getDouble("lat"), rs.getDouble("lng")),
        )

    fun nearestMetro(
        point: LatLng,
        withinM: Int,
    ): Metro? =
        jdbc
            .sql(
                """
                SELECT slug, name, timezone, ST_Y(center::geometry) AS lat, ST_X(center::geometry) AS lng,
                       ST_Distance(center, ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography) AS distance_m
                FROM metros
                WHERE ST_DWithin(center, ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography, :within)
                ORDER BY distance_m, slug
                LIMIT 1
                """,
            ).param("lat", point.lat)
            .param("lng", point.lng)
            .param("within", withinM)
            .query { rs, _ ->
                Metro(
                    rs.getString("slug"),
                    rs.getString("name"),
                    rs.getString("timezone"),
                    LatLng(rs.getDouble("lat"), rs.getDouble("lng")),
                    rs.getDouble("distance_m"),
                )
            }.optional()
            .orElse(null)

    fun metroContaining(point: LatLng): MetroRef? =
        jdbc
            .sql(
                """
                SELECT id, slug, timezone FROM metros
                WHERE ST_Covers(bounds, ST_SetSRID(ST_MakePoint(:lng, :lat), 4326))
                ORDER BY ST_Area(bounds), slug
                LIMIT 1
                """,
            ).param("lat", point.lat)
            .param("lng", point.lng)
            .query { rs, _ -> MetroRef(rs.getObject("id", UUID::class.java), rs.getString("slug"), rs.getString("timezone")) }
            .optional()
            .orElse(null)

    fun existingPlaceIds(ids: Collection<UUID>): Set<UUID> =
        jdbc
            .sql("SELECT id FROM places WHERE id IN (:ids)")
            .param("ids", ids)
            .query { rs, _ -> rs.getObject("id", UUID::class.java) }
            .set()

    fun metroExists(slug: String): Boolean =
        jdbc
            .sql("SELECT EXISTS (SELECT 1 FROM metros WHERE slug = :slug)")
            .param("slug", slug)
            .query(Boolean::class.java)
            .single()

    fun neighborhoods(
        metroSlug: String,
        geometry: Boolean,
    ): List<NeighborhoodSummary> {
        // ~11 m tolerance keeps the 77 Chicago areas under 1 MB while staying map-accurate.
        val geo = if (geometry) "ST_AsGeoJSON(ST_Multi(ST_SimplifyPreserveTopology(n.boundary, 0.0001)), 6)" else "NULL"
        return jdbc
            .sql(
                """
                SELECT n.slug, n.name, $geo AS geometry
                FROM neighborhoods n JOIN metros m ON m.id = n.metro_id
                WHERE m.slug = :metro ORDER BY n.name, n.slug
                """,
            ).param("metro", metroSlug)
            .query { rs, _ -> NeighborhoodSummary(rs.getString("slug"), rs.getString("name"), rs.getString("geometry")) }
            .list()
    }

    fun findNeighborhoods(
        slug: String,
        metroSlug: String?,
    ): List<Neighborhood> =
        jdbc
            .sql(
                """
                SELECT n.id, m.slug AS metro, n.slug, n.name, ST_AsBinary(n.boundary) AS boundary
                FROM neighborhoods n JOIN metros m ON m.id = n.metro_id
                WHERE n.slug = :slug AND (CAST(:metro AS text) IS NULL OR m.slug = :metro)
                ORDER BY m.slug
                """,
            ).param("slug", slug)
            .param("metro", metroSlug)
            .query { rs, _ ->
                Neighborhood(
                    rs.getObject("id", UUID::class.java),
                    rs.getString("metro"),
                    rs.getString("slug"),
                    rs.getString("name"),
                    rs.getBytes("boundary"),
                )
            }.list()

    private fun summary(
        rs: ResultSet,
        distance: Double?,
    ) = PlaceSummary(
        rs.getObject("id", UUID::class.java),
        rs.getString("name"),
        rs.getString("category"),
        LatLng(rs.getDouble("lat"), rs.getDouble("lng")),
        Address(
            rs.getString("address_line1"),
            rs.getString("address_line2"),
            rs.getString("city"),
            rs.getString("state"),
            rs.getString("postal_code"),
            rs.getString("country"),
        ),
        rs.getString("website"),
        rs.getString("phone"),
        distance,
        description = rs.getString("description"),
        claimedAt = rs.getObject("claimed_at", OffsetDateTime::class.java),
    )

    private fun invalidCursor(): Nothing =
        throw com.audionekt.core.places.api
            .InvalidParameterException("cursor", "invalid cursor")
}
