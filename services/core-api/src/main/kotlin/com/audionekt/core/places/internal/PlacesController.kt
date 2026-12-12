package com.audionekt.core.places.internal

import com.audionekt.core.places.api.AreaParams
import com.audionekt.core.places.api.Ids
import com.audionekt.core.places.api.InvalidParameterException
import com.audionekt.core.places.api.LatLng
import com.audionekt.core.places.api.Limit
import com.audionekt.core.places.api.NotFoundException
import com.audionekt.core.places.api.Page
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

private const val PLACE_IDS =
    "Comma-separated place ids, at most 200: returns those places in this order, skipping unknown ids, on one page. " +
        "Can't be combined with other parameters"

/** REST endpoints for querying places, metros, and neighborhoods. */
@RestController
@Tag(name = "places")
class PlacesController(
    /** Places service for resolving area and neighborhood queries. */
    private val places: PlacesService,
    /** Repository serving place, metro, and neighborhood queries. */
    private val repository: PlacesRepository,
) {
    @GetMapping("/places")
    @Operation(summary = "Places with their sources, filtered by category and one area; sorted by distance with near, else by name")
    fun list(
        @Parameter(description = "Repeatable: recording_studio, rehearsal_space, record_store, instrument_store")
        @RequestParam(required = false) category: List<String>?,
        @Parameter(description = "lat,lng; needs radius_m") @RequestParam(required = false) near: String?,
        @Parameter(description = "Metres from near, 1 to 50000") @RequestParam("radius_m", required = false) radiusM: Int?,
        @Parameter(description = "minLng,minLat,maxLng,maxLat") @RequestParam(required = false) bbox: String?,
        @Parameter(description = "Neighborhood slug, e.g. logan-square") @RequestParam(required = false) neighborhood: String?,
        @Parameter(description = "Metro slug, when a neighborhood slug is ambiguous") @RequestParam(required = false) metro: String?,
        @Parameter(description = "1 to 200, default 50") @RequestParam(required = false) limit: Int?,
        @Parameter(description = "next_cursor of the previous page") @RequestParam(required = false) cursor: String?,
        @Parameter(
            description = PLACE_IDS,
        )
        @RequestParam(required = false) ids: List<String>?,
    ): Page<PlaceSummary> {
        Ids.parse(ids, "ids")?.let {
            Ids.alone(
                "ids",
                mapOf(
                    "category" to category,
                    "near" to near,
                    "radius_m" to radiusM,
                    "bbox" to bbox,
                    "neighborhood" to neighborhood,
                    "metro" to metro,
                    "limit" to limit,
                    "cursor" to cursor,
                ),
            )
            return Page(repository.byIds(it), null)
        }
        val categories = category.orEmpty().toSet()
        categories.firstOrNull { it !in CATEGORIES }?.let {
            throw InvalidParameterException("category", "unknown category '$it'; use one of ${CATEGORIES.sorted().joinToString()}")
        }
        val area = places.resolveArea(AreaParams(near, radiusM, bbox, neighborhood, metro))
        return repository.list(categories, area, cursor, Limit.of(limit))
    }

    @GetMapping("/places/{id}")
    @Operation(summary = "A place with its sources, licenses and attribution")
    fun get(
        @PathVariable id: UUID,
    ): PlaceDetail = repository.find(id) ?: throw NotFoundException("no place $id")

    @GetMapping("/metros/nearest")
    @Operation(summary = "The metro whose center is closest to lat/lng, within 150 km")
    fun nearestMetro(
        @RequestParam lat: Double,
        @RequestParam lng: Double,
    ): Metro =
        repository.nearestMetro(LatLng.of(lat, lng, "lat,lng"), SNAP_RADIUS_M)
            ?: throw NotFoundException("no metro within ${SNAP_RADIUS_M / 1000} km")

    @GetMapping("/metros")
    @Operation(summary = "Metros by id, e.g. to resolve a profile's home_metro_id")
    fun metros(
        @Parameter(description = "Comma-separated metro ids, at most 200: returns those metros in this order, skipping unknown ids")
        @RequestParam ids: List<String>,
    ): Page<MetroDetail> = Page(repository.metrosByIds(Ids.parse(ids, "ids")!!), null)

    @GetMapping("/metros/{slug}")
    @Operation(summary = "A metro by slug")
    fun metro(
        @PathVariable slug: String,
    ): MetroDetail = repository.metro(slug) ?: throw NotFoundException("no metro '$slug'")

    @GetMapping("/metros/{slug}/neighborhoods")
    @Operation(summary = "A metro's neighborhoods; geometry=true adds simplified GeoJSON boundaries")
    fun neighborhoods(
        @PathVariable slug: String,
        @RequestParam(defaultValue = "false") geometry: Boolean,
    ): Page<NeighborhoodSummary> {
        if (!repository.metroExists(slug)) throw NotFoundException("no metro '$slug'")
        return Page(repository.neighborhoods(slug, geometry), null)
    }

    companion object {
        const val SNAP_RADIUS_M = 150_000
    }
}
