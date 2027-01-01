package com.audionekt.core.events.internal

import com.audionekt.core.places.api.AreaParams
import com.audionekt.core.places.api.Ids
import com.audionekt.core.places.api.InvalidParameterException
import com.audionekt.core.places.api.Limit
import com.audionekt.core.places.api.NotFoundException
import com.audionekt.core.places.api.Page
import com.audionekt.core.places.api.PlacesApi
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

private const val FROM = "Inclusive. ISO-8601 date-time with offset, or a date (the show's local date). Default: now"
private const val TO = "Inclusive. ISO-8601 date-time with offset, or a date (the show's local date). Default: from now + 90 days"

private const val VENUE_IDS =
    "Comma-separated venue ids, at most 200: returns those venues in this order, skipping unknown ids, on one page. " +
        "Can't be combined with other parameters"

private const val SHOW_IDS =
    "Comma-separated show ids, at most 200: returns those shows, whatever their date or status, in this order, " +
        "skipping unknown ids, on one page. Can't be combined with other parameters"

private const val SHOW_VISIBILITY =
    "User-created shows are included only when diy-shows is on for the caller and they may see the show: " +
        "public ones, or friends-only ones of a friend, never across a block. A private location is the approximate " +
        "public point (location_precision approximate) unless the caller hosts it or reveal_exact_to allows them; " +
        "area filters and distance use that same point."

/** REST endpoints for querying venues and shows. */
@RestController
@Tag(name = "events")
class EventsController(
    /** Places module API for resolving geographic area filters. */
    private val places: PlacesApi,
    /** Repository serving venue and show queries. */
    private val repository: EventsRepository,
    /** Resolves the current viewer's visibility and feature-flag permissions. */
    private val viewers: Viewers,
) {
    @GetMapping("/venues")
    @Operation(summary = "Venues in one area; sorted by distance with near, else by name")
    fun venues(
        @Parameter(description = "lat,lng; needs radius_m") @RequestParam(required = false) near: String?,
        @Parameter(description = "Metres from near, 1 to 50000") @RequestParam("radius_m", required = false) radiusM: Int?,
        @Parameter(description = "minLng,minLat,maxLng,maxLat") @RequestParam(required = false) bbox: String?,
        @Parameter(description = "Neighborhood slug, e.g. logan-square") @RequestParam(required = false) neighborhood: String?,
        @Parameter(description = "Metro slug, when a neighborhood slug is ambiguous") @RequestParam(required = false) metro: String?,
        @Parameter(description = "true: only venues with an upcoming, not cancelled show; false: only venues without")
        @RequestParam("has_upcoming_shows", required = false) hasUpcomingShows: Boolean?,
        @Parameter(description = "1 to 200, default 50") @RequestParam(required = false) limit: Int?,
        @Parameter(description = "next_cursor of the previous page") @RequestParam(required = false) cursor: String?,
        @Parameter(
            description = VENUE_IDS,
        )
        @RequestParam(required = false) ids: List<String>?,
    ): Page<Venue> {
        val viewer = viewers.current()
        Ids.parse(ids, "ids")?.let {
            Ids.alone(
                "ids",
                areaParams(near, radiusM, bbox, neighborhood, metro) +
                    mapOf("has_upcoming_shows" to hasUpcomingShows, "limit" to limit, "cursor" to cursor),
            )
            return Page(repository.venuesByIds(it, viewer.userId), null)
        }
        return repository.venues(
            places.resolveArea(AreaParams(near, radiusM, bbox, neighborhood, metro)),
            hasUpcomingShows,
            cursor,
            Limit.of(limit),
            viewerId = viewer.userId,
            includeVerifiedVenueShows = viewer.venueShows,
        )
    }

    @GetMapping("/venues/{id}")
    @Operation(summary = "A venue with its sources, licenses and attribution")
    fun venue(
        @PathVariable id: UUID,
    ): Venue = repository.venue(id, viewers.current().userId) ?: throw NotFoundException("no venue $id")

    @GetMapping("/venues/{id}/shows")
    @Operation(
        summary = "A venue's shows in a window, by start time; cancelled shows excluded unless asked for",
        description = SHOW_VISIBILITY,
    )
    fun venueShows(
        @PathVariable id: UUID,
        @Parameter(description = FROM) @RequestParam(required = false) from: String?,
        @Parameter(description = TO) @RequestParam(required = false) to: String?,
        @Parameter(description = "Repeatable; default all but cancelled") @RequestParam(required = false) status: List<String>?,
        @Parameter(description = "1 to 200, default 50") @RequestParam(required = false) limit: Int?,
        @Parameter(description = "next_cursor of the previous page") @RequestParam(required = false) cursor: String?,
    ): Page<Show> {
        val filter = filter(from, to, status, null).copy(venueIds = setOf(id))
        repository.venue(id) ?: throw NotFoundException("no venue $id")
        return repository.shows(viewers.current(), filter, null, cursor, Limit.of(limit))
    }

    @GetMapping("/shows")
    @Operation(
        summary = "Shows in a window and area; sorted by start time, or by distance with near",
        description = SHOW_VISIBILITY,
    )
    fun shows(
        @Parameter(description = "lat,lng; needs radius_m") @RequestParam(required = false) near: String?,
        @Parameter(description = "Metres from near, 1 to 50000") @RequestParam("radius_m", required = false) radiusM: Int?,
        @Parameter(description = "minLng,minLat,maxLng,maxLat") @RequestParam(required = false) bbox: String?,
        @Parameter(description = "Neighborhood slug, e.g. logan-square") @RequestParam(required = false) neighborhood: String?,
        @Parameter(description = "Metro slug, when a neighborhood slug is ambiguous") @RequestParam(required = false) metro: String?,
        @Parameter(description = FROM) @RequestParam(required = false) from: String?,
        @Parameter(description = TO) @RequestParam(required = false) to: String?,
        @Parameter(description = "Repeatable, case-insensitive (e.g. Rock)") @RequestParam(required = false) genre: List<String>?,
        @Parameter(description = "Repeatable: scheduled, postponed, rescheduled, cancelled; default all but cancelled")
        @RequestParam(required = false) status: List<String>?,
        @Parameter(description = "1 to 200, default 50") @RequestParam(required = false) limit: Int?,
        @Parameter(description = "next_cursor of the previous page") @RequestParam(required = false) cursor: String?,
        @Parameter(
            description = SHOW_IDS,
        )
        @RequestParam(required = false) ids: List<String>?,
        @Parameter(description = "Comma-separated venue ids, at most 200: only shows at these venues")
        @RequestParam("venue_ids", required = false) venueIds: List<String>?,
    ): Page<Show> {
        Ids.parse(ids, "ids")?.let {
            Ids.alone(
                "ids",
                areaParams(near, radiusM, bbox, neighborhood, metro) +
                    mapOf(
                        "from" to from,
                        "to" to to,
                        "genre" to genre,
                        "status" to status,
                        "venue_ids" to venueIds,
                        "limit" to limit,
                        "cursor" to cursor,
                    ),
            )
            return Page(repository.showsByIds(viewers.current(), it), null)
        }
        val filter = filter(from, to, status, genre).copy(venueIds = Ids.parse(venueIds, "venue_ids")?.toSet())
        val area = places.resolveArea(AreaParams(near, radiusM, bbox, neighborhood, metro))
        return repository.shows(viewers.current(), filter, area, cursor, Limit.of(limit))
    }

    @GetMapping("/shows/{id}")
    @Operation(summary = "A show, whatever its status; 404 when the caller may not see it", description = SHOW_VISIBILITY)
    fun show(
        @PathVariable id: UUID,
    ): Show = repository.show(viewers.current(), id) ?: throw NotFoundException("no show $id")

    private fun areaParams(
        near: String?,
        radiusM: Int?,
        bbox: String?,
        neighborhood: String?,
        metro: String?,
    ): Map<String, Any?> = mapOf("near" to near, "radius_m" to radiusM, "bbox" to bbox, "neighborhood" to neighborhood, "metro" to metro)

    private fun filter(
        from: String?,
        to: String?,
        status: List<String>?,
        genre: List<String>?,
    ): ShowFilter {
        val statuses = status.orEmpty().toSet().ifEmpty { STATUSES - "cancelled" }
        statuses.firstOrNull { it !in STATUSES }?.let {
            throw InvalidParameterException("status", "unknown status '$it'; use one of ${STATUSES.joinToString()}")
        }
        return ShowFilter(TimeWindow.parse(from, to), statuses, genre.orEmpty().toSet())
    }
}
