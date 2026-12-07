package com.audionekt.core.events.internal

import com.audionekt.core.places.api.AreaParams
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

@RestController
@Tag(name = "events")
class EventsController(
    private val places: PlacesApi,
    private val repository: EventsRepository,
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
    ): Page<Venue> =
        repository.venues(
            places.resolveArea(AreaParams(near, radiusM, bbox, neighborhood, metro)),
            hasUpcomingShows,
            cursor,
            Limit.of(limit),
        )

    @GetMapping("/venues/{id}")
    @Operation(summary = "A venue")
    fun venue(
        @PathVariable id: UUID,
    ): Venue = repository.venue(id) ?: throw NotFoundException("no venue $id")

    @GetMapping("/venues/{id}/shows")
    @Operation(summary = "A venue's shows in a window, by start time; cancelled shows excluded unless asked for")
    fun venueShows(
        @PathVariable id: UUID,
        @Parameter(description = FROM) @RequestParam(required = false) from: String?,
        @Parameter(description = TO) @RequestParam(required = false) to: String?,
        @Parameter(description = "Repeatable; default all but cancelled") @RequestParam(required = false) status: List<String>?,
        @Parameter(description = "1 to 200, default 50") @RequestParam(required = false) limit: Int?,
        @Parameter(description = "next_cursor of the previous page") @RequestParam(required = false) cursor: String?,
    ): Page<Show> {
        val filter = filter(from, to, status, null).copy(venueId = id)
        repository.venue(id) ?: throw NotFoundException("no venue $id")
        return repository.shows(filter, null, cursor, Limit.of(limit))
    }

    @GetMapping("/shows")
    @Operation(summary = "Shows in a window and area; sorted by start time, or by venue distance with near")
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
    ): Page<Show> {
        val filter = filter(from, to, status, genre)
        val area = places.resolveArea(AreaParams(near, radiusM, bbox, neighborhood, metro))
        return repository.shows(filter, area, cursor, Limit.of(limit))
    }

    @GetMapping("/shows/{id}")
    @Operation(summary = "A show, whatever its status")
    fun show(
        @PathVariable id: UUID,
    ): Show = repository.show(id) ?: throw NotFoundException("no show $id")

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
