package com.audionekt.core.events.internal

import com.audionekt.core.FeatureFlags
import com.audionekt.core.Flag
import com.audionekt.core.FlagUser
import com.audionekt.core.places.api.LatLng
import com.audionekt.core.places.api.Limit
import com.audionekt.core.places.api.NotFoundException
import com.audionekt.core.places.api.Page
import com.audionekt.core.places.api.PlacesApi
import com.audionekt.core.users.api.CurrentUser
import com.audionekt.core.users.api.UsersApi
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.ErrorResponseException
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.security.SecureRandom
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.Optional
import java.util.UUID
import kotlin.math.PI

/** User-created show settings, bound from `audionekt.diy-shows.*`. */
@ConfigurationProperties("audionekt.diy-shows")
data class DiyShowsProperties(
    /** Closest the public point of a private-location show gets to the exact one, in metres. */
    val jitterMinM: Double = 200.0,
    /** Farthest it gets, in metres. */
    val jitterMaxM: Double = 400.0,
    /** The public point is regenerated only when the exact point moves more than this, in metres. */
    val regenerateAfterM: Double = 50.0,
    /** Waiver version a host must accept to post a private-location show. */
    val waiverVersion: String = "v1",
    /** Where the current waiver text lives. */
    val waiverUrl: String = "https://github.com/simplehooman/audionekt-api/blob/main/docs/legal/diy-show-waiver-v1.md",
) {
    init {
        require(jitterMinM > 0 && jitterMaxM >= jitterMinM) { "need 0 < jitter-min-m <= jitter-max-m" }
        require(regenerateAfterM >= 0) { "regenerate-after-m must not be negative" }
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DiyShowsProperties::class)
class DiyShowsConfig

/** Body of `POST /shows`. Give exactly one of `venue_id` and `location`. */
data class CreateShowRequest(
    /** Title, 1–120 characters. */
    val name: String? = null,
    /** Description, at most 2000 characters. */
    val description: String? = null,
    /** Start; must be in the future. */
    val startsAt: OffsetDateTime? = null,
    /** End; after the start. */
    val endsAt: OffsetDateTime? = null,
    /** A known venue. The show then uses the venue's public location. */
    val venueId: UUID? = null,
    /**
     * The exact private location, inside a known metro. Stored as given and never shown to
     * anyone but the host (unless `reveal_exact_to` allows); everyone else gets a point 200–400 m away.
     */
    val location: LatLng? = null,
    /** `public` (default) or `friends`. */
    @field:Schema(allowableValues = ["public", "friends"])
    val visibility: String? = null,
    /** Who else may see the exact location: `nobody` (default), `friends` or `everyone`. */
    @field:Schema(allowableValues = ["nobody", "friends", "everyone"])
    val revealExactTo: String? = null,
    /** The current waiver version (`GET /shows/waiver`); required with `location`. */
    val waiverVersion: String? = null,
    /** Genre, at most 30 characters. */
    val genre: String? = null,
    /** Performer names: at most 20, each 1–100 characters. */
    val performers: List<String>? = null,
    /** `https` ticket or info link. */
    val ticketUrl: String? = null,
)

/**
 * Body of `PATCH /shows/{id}`. An absent or null field is left unchanged, except `description`,
 * `ends_at`, `genre` and `ticket_url`, where an explicit null clears the value. Giving `venue_id`
 * or `location` moves the show (`location` on a venue show needs `waiver_version`).
 */
data class UpdateShowRequest(
    /** New title. */
    val name: String? = null,
    /** New description; null clears it. */
    @field:Schema(implementation = String::class, nullable = true)
    val description: Optional<String>? = null,
    /** New start; must be in the future. */
    val startsAt: OffsetDateTime? = null,
    /** New end; null clears it. */
    @field:Schema(implementation = OffsetDateTime::class, nullable = true)
    val endsAt: Optional<OffsetDateTime>? = null,
    /** Move to this venue. */
    val venueId: UUID? = null,
    /** Move to this private location. */
    val location: LatLng? = null,
    /** New visibility. */
    @field:Schema(allowableValues = ["public", "friends"])
    val visibility: String? = null,
    /** New exact-location audience. */
    @field:Schema(allowableValues = ["nobody", "friends", "everyone"])
    val revealExactTo: String? = null,
    /** The current waiver version, when moving a venue show to a private location. */
    val waiverVersion: String? = null,
    /** New genre; null clears it. */
    @field:Schema(implementation = String::class, nullable = true)
    val genre: Optional<String>? = null,
    /** Replaces the performers. */
    val performers: List<String>? = null,
    /** New ticket link; null clears it. */
    @field:Schema(implementation = String::class, nullable = true)
    val ticketUrl: Optional<String>? = null,
)

/** The waiver a host accepts before posting a private-location show. */
data class Waiver(
    /** Version to send as `waiver_version`. */
    val version: String,
    /** Where to read it. */
    val url: String,
)

@Service
class UserShowsService(
    private val repository: UserShowsRepository,
    private val venueClaims: VenueClaimsRepository,
    private val users: UsersApi,
    private val places: PlacesApi,
    private val flags: FeatureFlags,
    private val properties: DiyShowsProperties,
) {
    private val random = SecureRandom()

    fun waiver(): Waiver {
        requireFlag(users.currentUser())
        return Waiver(properties.waiverVersion, properties.waiverUrl)
    }

    fun mine(
        cursor: String?,
        limit: Int,
    ): Page<HostedShow> {
        val host = users.requireCurrentUser()
        val diy = hasFlag(Flag.DIY_SHOWS, host)
        val venue = hasFlag(Flag.VENUE_SHOWS, host)
        if (!diy && !venue) throw NotFoundException("not found")
        return repository.hostedBy(host.id, cursor, limit, includeDiy = diy, includeVerifiedVenue = venue)
    }

    @Transactional
    fun create(request: CreateShowRequest): HostedShow {
        val host = users.requireCurrentUser()
        val diy = hasFlag(Flag.DIY_SHOWS, host)
        val venue = hasFlag(Flag.VENUE_SHOWS, host)
        if (!diy && !venue) throw NotFoundException("not found")
        val private = request.location != null
        val verified = !private && request.venueId != null && venueClaims.isManager(request.venueId, host.id)
        if (verified) {
            if (!venue) throw NotFoundException("not found")
        } else {
            if (!diy) throw NotFoundException("not found")
        }
        val name = required(request.name, "name")
        val startsAt = required(request.startsAt, "starts_at")
        if (private == (request.venueId != null)) throw invalidField("location", "give exactly one of venue_id and location")
        if (private) requireWaiver(request.waiverVersion)
        val visibility = request.visibility ?: "public"
        if (verified && visibility != "public") {
            throw invalidField("visibility", "verified venue shows must be public")
        }
        val values =
            values(
                name = name,
                description = request.description,
                startsAt = startsAt,
                endsAt = request.endsAt,
                venueId = request.venueId,
                location = request.location,
                visibility = visibility,
                revealExactTo = request.revealExactTo ?: "nobody",
                waiverVersion = request.waiverVersion.takeIf { private },
                genre = request.genre,
                performers = request.performers.orEmpty(),
                ticketUrl = request.ticketUrl,
                isVerifiedVenueShow = verified,
            )
        val id = repository.insert(host.id, values, jitter())
        return repository.find(id)!!
    }

    @Transactional
    fun update(
        id: UUID,
        request: UpdateShowRequest,
    ): HostedShow {
        val host = users.requireCurrentUser()
        val current = hosted(id, host)
        if (current.status == "cancelled") throw conflict("this show is cancelled")
        if (request.venueId != null && request.location != null) {
            throw invalidField("location", "give at most one of venue_id and location")
        }
        val startsAt = request.startsAt ?: current.startsAt
        val (venueId, location) =
            when {
                request.venueId != null -> request.venueId to null
                request.location != null -> null to request.location
                else -> current.venue?.id to current.locationExact
            }
        val verified = location == null && venueId != null && venueClaims.isManager(venueId, host.id)
        if (verified) {
            if (!hasFlag(Flag.VENUE_SHOWS, host)) throw NotFoundException("not found")
        } else {
            if (!hasFlag(Flag.DIY_SHOWS, host)) throw NotFoundException("not found")
        }
        val visibility = request.visibility ?: current.visibility
        if (verified && visibility != "public") {
            throw invalidField("visibility", "verified venue shows must be public")
        }
        val newlyPrivate = request.location != null && current.locationExact == null
        if (newlyPrivate) requireWaiver(request.waiverVersion)
        val values =
            values(
                name = request.name ?: current.name,
                description = request.description.patch(current.description),
                startsAt = startsAt,
                endsAt = request.endsAt.patch(current.endsAt),
                venueId = venueId,
                location = location,
                visibility = visibility,
                revealExactTo = request.revealExactTo ?: current.revealExactTo,
                waiverVersion = request.waiverVersion.takeIf { newlyPrivate },
                genre = request.genre.patch(current.genre),
                performers = request.performers ?: current.performers,
                ticketUrl = request.ticketUrl.patch(current.ticketUrl),
                startMustBeFuture = request.startsAt != null,
                isVerifiedVenueShow = verified,
            )
        repository.update(id, values, jitter(), properties.jitterMinM, properties.jitterMaxM, properties.regenerateAfterM)
        return repository.find(id)!!
    }

    @Transactional
    fun cancel(id: UUID): HostedShow {
        hosted(id, users.requireCurrentUser())
        repository.cancel(id)
        return repository.find(id)!!
    }

    /** The caller's own user-created show; 404 for anything else, so other shows aren't revealed. */
    private fun hosted(
        id: UUID,
        host: CurrentUser,
    ): HostedShow {
        val diy = hasFlag(Flag.DIY_SHOWS, host)
        val venue = hasFlag(Flag.VENUE_SHOWS, host)
        if (!diy && !venue) throw NotFoundException("not found")
        val show = repository.find(id)?.takeIf { it.hostUserId == host.id } ?: throw NotFoundException("no show $id")
        val allowed = if (show.isVerifiedVenueShow) venue else diy
        if (!allowed) throw NotFoundException("no show $id")
        return show
    }

    private fun hasFlag(
        flag: Flag,
        user: CurrentUser,
    ): Boolean = flags.isEnabled(flag, FlagUser(user.id, user.isAdmin))

    private fun requireFlag(user: CurrentUser?): CurrentUser {
        if (user == null || !hasFlag(Flag.DIY_SHOWS, user)) throw NotFoundException("not found")
        return user
    }

    private fun requireWaiver(version: String?) {
        if (version != properties.waiverVersion) {
            throw invalidField("waiver_version", "accept the current waiver (${properties.waiverVersion}) to post at a private location")
        }
    }

    private fun values(
        name: String,
        description: String?,
        startsAt: OffsetDateTime,
        endsAt: OffsetDateTime?,
        venueId: UUID?,
        location: LatLng?,
        visibility: String,
        revealExactTo: String,
        waiverVersion: String?,
        genre: String?,
        performers: List<String>,
        ticketUrl: String?,
        startMustBeFuture: Boolean = true,
        isVerifiedVenueShow: Boolean = false,
    ): UserShowValues {
        val title = name.trim()
        if (title.isEmpty() || title.length > NAME_MAX) throw invalidField("name", "name must be 1–$NAME_MAX characters")
        val text = description?.trim()?.ifEmpty { null }
        if (text != null && text.length > DESCRIPTION_MAX) {
            throw invalidField("description", "description must be at most $DESCRIPTION_MAX characters")
        }
        if (startMustBeFuture && !startsAt.isAfter(OffsetDateTime.now())) {
            throw invalidField("starts_at", "starts_at must be in the future")
        }
        if (endsAt != null && !endsAt.isAfter(startsAt)) throw invalidField("ends_at", "ends_at must be after starts_at")
        if (visibility !in VISIBILITIES) throw invalidField("visibility", "visibility must be one of ${VISIBILITIES.joinToString()}")
        if (revealExactTo !in REVEAL_TO) {
            throw invalidField("reveal_exact_to", "reveal_exact_to must be one of ${REVEAL_TO.joinToString()}")
        }
        val cleanGenre = genre?.trim()?.ifEmpty { null }
        if (cleanGenre != null && cleanGenre.length > GENRE_MAX) throw invalidField("genre", "genre must be at most $GENRE_MAX characters")
        val names = performers.map { it.trim() }
        if (names.size > PERFORMERS_MAX || names.any { it.isEmpty() || it.length > PERFORMER_MAX }) {
            throw invalidField("performers", "at most $PERFORMERS_MAX performers, each 1–$PERFORMER_MAX characters")
        }
        val link = ticketUrl?.trim()?.ifEmpty { null }
        if (link != null && !isHttps(link)) throw invalidField("ticket_url", "ticket_url must be an https URL")

        val point =
            when {
                location != null -> {
                    if (!location.lat.isFinite() || location.lat !in -90.0..90.0 || !location.lng.isFinite() ||
                        location.lng !in -180.0..180.0
                    ) {
                        throw invalidField("location", "location must be a valid lat/lng")
                    }
                    location
                }

                else -> {
                    repository.venueLocation(venueId!!) ?: throw invalidField("venue_id", "no venue $venueId")
                }
            }
        val metro =
            places.metroContaining(point)
                ?: throw invalidField(if (location != null) "location" else "venue_id", "the show must be inside a known metro")
        return UserShowValues(
            name = title,
            description = text,
            startsAt = startsAt,
            endsAt = endsAt,
            localDate = startsAt.atZoneSameInstant(ZoneId.of(metro.timezone)).toLocalDate(),
            timezone = metro.timezone,
            genre = cleanGenre,
            performers = names,
            ticketUrl = link,
            venueId = venueId,
            locationExact = location,
            visibility = visibility,
            revealExactTo = revealExactTo,
            waiverVersion = waiverVersion,
            isVerifiedVenueShow = isVerifiedVenueShow,
        )
    }

    private fun jitter() =
        Jitter(
            distanceM = properties.jitterMinM + random.nextDouble() * (properties.jitterMaxM - properties.jitterMinM),
            azimuth = random.nextDouble() * 2 * PI,
        )

    private fun isHttps(value: String): Boolean =
        value.length <= URL_MAX &&
            runCatching { URI(value) }.getOrNull()?.let { it.scheme == "https" && !it.host.isNullOrEmpty() } == true

    private fun <T> required(
        value: T?,
        field: String,
    ): T = value ?: throw invalidField(field, "$field is required")

    private fun <T : Any> Optional<T>?.patch(current: T?): T? = if (this == null) current else orElse(null)

    companion object {
        const val NAME_MAX = 120
        const val DESCRIPTION_MAX = 2000
        const val GENRE_MAX = 30
        const val PERFORMERS_MAX = 20
        const val PERFORMER_MAX = 100
        const val URL_MAX = 2048
        val VISIBILITIES = listOf("public", "friends")
        val REVEAL_TO = listOf("nobody", "friends", "everyone")

        fun invalidField(
            field: String,
            detail: String,
        ) = ErrorResponseException(
            HttpStatus.BAD_REQUEST,
            ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, detail).apply {
                title = "Invalid field"
                setProperty("field", field)
            },
            null,
        )

        fun conflict(detail: String) =
            ErrorResponseException(HttpStatus.CONFLICT, ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, detail), null)
    }
}

@RestController
@Tag(name = "events")
class UserShowsController(
    private val shows: UserShowsService,
) {
    @GetMapping("/shows/waiver")
    @Operation(summary = "The waiver hosts accept for private-location shows. 404 when diy-shows is off for the caller")
    fun waiver(): Waiver = shows.waiver()

    @GetMapping("/me/shows")
    @Operation(summary = "Shows I host, cancelled ones included, latest start first (diy-shows flag; 404 when off)")
    fun mine(
        @Parameter(description = "1 to 200, default 50") @RequestParam(required = false) limit: Int?,
        @Parameter(description = "next_cursor of the previous page") @RequestParam(required = false) cursor: String?,
    ): Page<HostedShow> = shows.mine(cursor, Limit.of(limit))

    @PostMapping("/shows")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Post a show (diy-shows flag; 404 when off for the caller)",
        description =
            "At a known venue (venue_id) or at a private location (location, plus the current waiver_version). " +
                "The response is the host's view, with both the exact and the public point.",
    )
    fun createShow(
        @RequestBody body: CreateShowRequest,
    ): HostedShow = shows.create(body)

    @PatchMapping("/shows/{id}")
    @Operation(
        summary = "Edit your show (host only; diy-shows flag)",
        description =
            "The public point is regenerated only when the exact point moves more than 50 m (configurable), " +
                "so repeated small edits can't be averaged to find the real spot.",
    )
    fun updateShow(
        @PathVariable id: UUID,
        @RequestBody body: UpdateShowRequest,
    ): HostedShow = shows.update(id, body)

    @PostMapping("/shows/{id}/cancel")
    @Operation(summary = "Cancel your show (host only; diy-shows flag)")
    fun cancelShow(
        @PathVariable id: UUID,
    ): HostedShow = shows.cancel(id)
}
