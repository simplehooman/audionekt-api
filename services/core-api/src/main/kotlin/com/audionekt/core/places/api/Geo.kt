package com.audionekt.core.places.api

import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.web.ErrorResponseException
import java.util.Base64
import java.util.UUID

// Query-parameter conventions shared by every list endpoint that filters by area
// (`/places` here, `/venues` and `/shows` in events). They live in places.api because
// places owns the geography, and events already depends on this package for neighborhoods.

/** A 400 rendered as application/problem+json, naming the offending parameter. */
class InvalidParameterException(
    /** Name of the invalid query or request parameter. */
    val parameter: String,
    detail: String,
) : ErrorResponseException(
        HttpStatus.BAD_REQUEST,
        ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, detail).apply {
            title = "Invalid parameter"
            setProperty("parameter", parameter)
        },
        null,
    )

/** A 404 rendered as application/problem+json. */
class NotFoundException(
    detail: String,
) : ErrorResponseException(
        HttpStatus.NOT_FOUND,
        ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, detail),
        null,
    )

/** A WGS 84 point as it appears in every response. */
data class LatLng(
    /** Latitude in decimal degrees (-90 to 90). */
    val lat: Double,
    /** Longitude in decimal degrees (-180 to 180). */
    val lng: Double,
) {
    companion object {
        fun of(
            lat: Double,
            lng: Double,
            parameter: String,
        ): LatLng {
            if (!lat.isFinite() || lat !in -90.0..90.0) throw InvalidParameterException(parameter, "latitude must be between -90 and 90")
            if (!lng.isFinite() || lng !in -180.0..180.0) {
                throw InvalidParameterException(parameter, "longitude must be between -180 and 180")
            }
            return LatLng(lat, lng)
        }

        /** Parses `lat,lng`. */
        fun parse(
            value: String,
            parameter: String,
        ): LatLng {
            val parts = value.split(',').map { it.trim().toDoubleOrNull() }
            if (parts.size != 2 || parts.any { it == null }) {
                throw InvalidParameterException(parameter, "$parameter must be lat,lng")
            }
            return of(parts[0]!!, parts[1]!!, parameter)
        }
    }
}

/** The raw area parameters of a list request; at most one area may be given. */
data class AreaParams(
    /** Center coordinate formatted as `lat,lng`. */
    val near: String? = null,
    /** Search radius in metres when `near` is given. */
    val radiusM: Int? = null,
    /** Bounding box formatted as `minLng,minLat,maxLng,maxLat`. */
    val bbox: String? = null,
    /** Neighborhood slug filter. */
    val neighborhood: String? = null,
    /** Metro slug disambiguating `neighborhood`. */
    val metro: String? = null,
) {
    companion object {
        const val MAX_RADIUS_M = 50_000
    }
}

/** An area filter, rendered as SQL against a `geography(Point, 4326)` column. */
sealed interface Area {
    /**
     * A boolean SQL condition on [column]. Named parameters are added to [params] with an
     * `area_` prefix.
     */
    fun condition(
        column: String,
        params: MutableMap<String, Any>,
    ): String

    /** Within [radiusM] metres of [center], inclusive. Results sort by distance. */
    data class Near(
        /** Center point of the circular search area. */
        val center: LatLng,
        /** Maximum distance in metres from [center]. */
        val radiusM: Int,
    ) : Area {
        override fun condition(
            column: String,
            params: MutableMap<String, Any>,
        ): String {
            params["area_radius"] = radiusM
            return "ST_DWithin($column, ${point(params)}, :area_radius)"
        }

        /** SQL for the distance in metres from [center] to [column]. */
        fun distance(
            column: String,
            params: MutableMap<String, Any>,
        ): String = "ST_Distance($column, ${point(params)})"

        private fun point(params: MutableMap<String, Any>): String {
            params["area_lat"] = center.lat
            params["area_lng"] = center.lng
            return "ST_SetSRID(ST_MakePoint(:area_lng, :area_lat), 4326)::geography"
        }
    }

    /** Inside or on the edge of a lng/lat box. */
    data class Box(
        /** Western longitude bound in decimal degrees. */
        val minLng: Double,
        /** Southern latitude bound in decimal degrees. */
        val minLat: Double,
        /** Eastern longitude bound in decimal degrees. */
        val maxLng: Double,
        /** Northern latitude bound in decimal degrees. */
        val maxLat: Double,
    ) : Area {
        override fun condition(
            column: String,
            params: MutableMap<String, Any>,
        ): String {
            params["area_min_lng"] = minLng
            params["area_min_lat"] = minLat
            params["area_max_lng"] = maxLng
            params["area_max_lat"] = maxLat
            return "ST_Intersects($column::geometry, " +
                "ST_MakeEnvelope(:area_min_lng, :area_min_lat, :area_max_lng, :area_max_lat, 4326))"
        }
    }

    /** Inside or on the boundary of a neighborhood. */
    class InNeighborhood(
        /** Resolved neighborhood whose boundary polygon filters results. */
        val neighborhood: Neighborhood,
    ) : Area {
        override fun condition(
            column: String,
            params: MutableMap<String, Any>,
        ): String {
            params["area_boundary"] = neighborhood.boundaryWkb
            return "ST_Intersects(ST_GeomFromWKB(:area_boundary, 4326), $column::geometry)"
        }
    }

    companion object {
        /** Parses [params]; [neighborhoods] resolves a neighborhood slug (and optional metro). */
        fun parse(
            params: AreaParams,
            neighborhoods: (slug: String, metro: String?) -> Neighborhood?,
        ): Area? {
            val given = listOfNotNull(params.near?.let { "near" }, params.bbox?.let { "bbox" }, params.neighborhood?.let { "neighborhood" })
            if (given.size > 1) throw InvalidParameterException(given[1], "use only one of near, bbox and neighborhood")
            if (params.radiusM != null && params.near == null) throw InvalidParameterException("radius_m", "radius_m needs near")
            if (params.metro != null && params.neighborhood == null) throw InvalidParameterException("metro", "metro needs neighborhood")
            return when {
                params.near != null -> {
                    val radius = params.radiusM ?: throw InvalidParameterException("radius_m", "near needs radius_m")
                    if (radius !in 1..AreaParams.MAX_RADIUS_M) {
                        throw InvalidParameterException("radius_m", "radius_m must be between 1 and ${AreaParams.MAX_RADIUS_M}")
                    }
                    Near(LatLng.parse(params.near, "near"), radius)
                }

                params.bbox != null -> {
                    parseBox(params.bbox)
                }

                params.neighborhood != null -> {
                    InNeighborhood(
                        neighborhoods(params.neighborhood, params.metro)
                            ?: throw InvalidParameterException("neighborhood", "unknown neighborhood '${params.neighborhood}'"),
                    )
                }

                else -> {
                    null
                }
            }
        }

        private fun parseBox(value: String): Box {
            val n = value.split(',').map { it.trim().toDoubleOrNull() }
            if (n.size != 4 || n.any { it == null }) throw InvalidParameterException("bbox", "bbox must be minLng,minLat,maxLng,maxLat")
            val min = LatLng.of(n[1]!!, n[0]!!, "bbox")
            val max = LatLng.of(n[3]!!, n[2]!!, "bbox")
            if (min.lng >= max.lng || min.lat >= max.lat) {
                throw InvalidParameterException("bbox", "bbox minimums must be below its maximums")
            }
            return Box(min.lng, min.lat, max.lng, max.lat)
        }
    }
}

/**
 * Batch lookups (`ids`, `venue_ids`): comma-separated or repeated UUIDs, at most [MAX]. An
 * `ids` lookup returns the rows in the order asked for, skipping unknown ids, on one page.
 */
object Ids {
    const val MAX = 200

    /** Parses [values], dropping duplicates; null when the parameter is absent. */
    fun parse(
        values: List<String>?,
        parameter: String,
    ): List<UUID>? {
        if (values == null) return null
        val raw = values.flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
        if (raw.isEmpty()) throw InvalidParameterException(parameter, "$parameter needs at least one id")
        if (raw.size > MAX) throw InvalidParameterException(parameter, "$parameter takes at most $MAX ids")
        return raw
            .map { value ->
                runCatching { UUID.fromString(value) }.getOrNull()?.takeIf { it.toString() == value.lowercase() }
                    ?: throw InvalidParameterException(parameter, "'$value' is not a UUID")
            }.distinct()
    }

    /** Rejects [parameter] together with any of [others] that is present. */
    fun alone(
        parameter: String,
        others: Map<String, Any?>,
    ) {
        others.entries.firstOrNull { it.value != null }?.let {
            throw InvalidParameterException(parameter, "$parameter can't be combined with ${it.key}")
        }
    }

    /** [rows] in the order of [ids]. */
    fun <T> ordered(
        ids: List<UUID>,
        rows: List<T>,
        id: (T) -> UUID,
    ): List<T> {
        val byId = rows.associateBy(id)
        return ids.mapNotNull { byId[it] }
    }
}

/** A page of results. [nextCursor] is null on the last page. */
data class Page<T>(
    /** Items returned for this page. */
    val items: List<T>,
    /** Opaque cursor to fetch the next page, or null on the final page. */
    val nextCursor: String?,
)

/** `limit`: default 50, 1 to 200. */
object Limit {
    const val DEFAULT = 50
    const val MAX = 200

    fun of(limit: Int?): Int {
        val value = limit ?: DEFAULT
        if (value !in 1..MAX) throw InvalidParameterException("limit", "limit must be between 1 and $MAX")
        return value
    }
}

/**
 * Opaque keyset cursor: the sort key and id of the last row of a page. [kind] names the
 * sort, so a cursor from one sort is rejected by another.
 */
data class Cursor(
    /** Sort kind tag preventing cursors from being reused across different queries. */
    val kind: String,
    /** Encoded sort key of the last row on the previous page. */
    val key: String,
    /** Tie-breaking UUID of the last row on the previous page. */
    val id: UUID,
) {
    fun encode(): String = Base64.getUrlEncoder().withoutPadding().encodeToString("$kind|$key|$id".toByteArray())

    companion object {
        fun decode(
            value: String?,
            kind: String,
        ): Cursor? {
            if (value == null) return null
            val decoded =
                runCatching { String(Base64.getUrlDecoder().decode(value)) }
                    .getOrElse { throw InvalidParameterException("cursor", "invalid cursor") }
            val first = decoded.indexOf('|')
            val last = decoded.lastIndexOf('|')
            if (first < 0 || last <= first || decoded.substring(0, first) != kind) {
                throw InvalidParameterException("cursor", "invalid cursor for this query")
            }
            val idText = decoded.substring(last + 1)
            val id =
                runCatching { UUID.fromString(idText) }
                    .getOrNull()
                    ?.takeIf { it.toString() == idText }
                    ?: throw InvalidParameterException("cursor", "invalid cursor")
            return Cursor(kind, decoded.substring(first + 1, last), id)
        }

        /** Builds the page from up to `limit + 1` rows. */
        fun <T> page(
            rows: List<T>,
            limit: Int,
            next: (T) -> Cursor,
        ): Page<T> {
            val items = rows.take(limit)
            return Page(items, if (rows.size > limit) next(items.last()).encode() else null)
        }
    }
}
