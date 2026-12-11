package com.audionekt.core.places.api

import java.util.UUID

/**
 * Entry point other modules use to talk to the places module, which owns metros,
 * neighborhoods and places. Implementations live in `com.audionekt.core.places.internal`.
 */
interface PlacesApi {
    /** A neighborhood by slug, or null. Without [metroSlug], the slug must be unambiguous. */
    fun findNeighborhood(
        slug: String,
        metroSlug: String? = null,
    ): Neighborhood?

    /**
     * Turns the shared area query parameters into an [Area], resolving `neighborhood`
     * through [findNeighborhood]. Throws [InvalidParameterException] for bad input.
     */
    fun resolveArea(params: AreaParams): Area?

    /** The metro whose bounds contain [point], or null when it's outside every known metro. */
    fun metroContaining(point: LatLng): MetroRef?

    /** The subset of [ids] that are places. */
    fun existingPlaceIds(ids: Collection<UUID>): Set<UUID>
}

/** A metro as other modules need it. */
data class MetroRef(
    /** Metro id. */
    val id: UUID,
    /** Metro slug, e.g. `chicago`. */
    val slug: String,
    /** IANA time zone, e.g. `America/Chicago`. */
    val timezone: String,
)

/** Resolved neighborhood with its boundary polygon for cross-module geographic queries. */
class Neighborhood(
    /** Unique neighborhood identifier. */
    val id: UUID,
    /** Slug of the metro containing this neighborhood. */
    val metroSlug: String,
    /** URL-safe neighborhood slug. */
    val slug: String,
    /** Display name of the neighborhood. */
    val name: String,
    /** Boundary as WKB (MultiPolygon, SRID 4326), for use in another module's SQL. */
    val boundaryWkb: ByteArray,
)
