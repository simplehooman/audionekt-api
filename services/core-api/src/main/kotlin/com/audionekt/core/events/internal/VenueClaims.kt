package com.audionekt.core.events.internal

import com.audionekt.core.places.api.Cursor
import com.audionekt.core.places.api.InvalidParameterException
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
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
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
import java.sql.ResultSet
import java.sql.Types
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.Optional
import java.util.UUID

/** A user's claim to manage an existing venue, and its moderation state. */
data class VenueClaim(
    /** Claim id. */
    val id: UUID,
    /** The claimed venue. */
    val venueId: UUID,
    /** Who made the claim. */
    val claimantId: UUID,
    /** Why they represent the venue (link, handle, explanation). */
    val evidence: String,
    /** `pending`, `approved` or `rejected`. */
    val status: String,
    /** Admin who decided; null while pending. */
    val reviewerId: UUID?,
    /** Admin note; always set when rejected. */
    val reviewNote: String?,
    /** When it was decided; null while pending. */
    val reviewedAt: OffsetDateTime?,
    /** When the claim was created. */
    val createdAt: OffsetDateTime,
    /** When the claim last changed. */
    val updatedAt: OffsetDateTime,
)

/** Body of `POST /venues/{id}/claims`. */
data class VenueClaimRequest(
    /** How you represent the venue (1–2000 characters). */
    val evidence: String? = null,
)

/** Body of `POST /venues/claims/{id}/approve|reject`. `note` is required to reject, optional to approve. */
data class VenueReviewRequest(
    /** Moderation note, at most 1000 characters. */
    val note: String? = null,
)

/**
 * Body of `PATCH /venues/{id}`. Managers may set `description`, `website`, `address_line1` and
 * `address_line2` (an explicit null clears the field; absent leaves it as is). `name` and
 * `location` are admin-only.
 */
data class VenueUpdateRequest(
    /** New description; null clears it. */
    @field:Schema(implementation = String::class, nullable = true)
    val description: Optional<String>? = null,
    /** New https website URL; null clears it. */
    @field:Schema(implementation = String::class, nullable = true)
    val website: Optional<String>? = null,
    /** New primary street address line; null clears it. */
    @field:Schema(implementation = String::class, nullable = true)
    val addressLine1: Optional<String>? = null,
    /** New secondary street address line; null clears it. */
    @field:Schema(implementation = String::class, nullable = true)
    val addressLine2: Optional<String>? = null,
    /** Admin only: new name. */
    val name: String? = null,
    /** Admin only: new coordinates, inside a known metro. */
    val location: LatLng? = null,
)

/** Admin moderation decision on a [VenueClaim]. */
enum class VenueClaimReview(
    /** Persisted claim status value. */
    val status: String,
) {
    /** Approve the claim and add the claimant as a manager. */
    APPROVE("approved"),

    /** Reject the claim with an admin note. */
    REJECT("rejected"),
}

/** JDBC repository for venue claims, venue managers, and manager/admin venue edits. */
@Repository
class VenueClaimsRepository(
    /** Spring JDBC client used to execute SQL queries. */
    private val jdbc: JdbcClient,
) {
    private val claimColumns =
        "id, venue_id, claimant_id, evidence, status, reviewer_id, review_note, reviewed_at, created_at, updated_at"

    /** True when [userId] is an approved manager of [venueId]. */
    fun isManager(
        venueId: UUID,
        userId: UUID,
    ): Boolean =
        jdbc
            .sql("SELECT EXISTS (SELECT 1 FROM venue_managers WHERE venue_id = :venue_id AND user_id = :user_id)")
            .param("venue_id", venueId)
            .param("user_id", userId)
            .query(Boolean::class.java)
            .single()

    /** Inserts a pending claim; returns null if [claimantId] already has a pending claim on [venueId]. */
    fun insertClaim(
        venueId: UUID,
        claimantId: UUID,
        evidence: String,
    ): UUID? =
        jdbc
            .sql(
                """
                INSERT INTO venue_claims (venue_id, claimant_id, evidence)
                VALUES (:venue_id, :claimant_id, :evidence)
                ON CONFLICT (venue_id, claimant_id) WHERE status = 'pending' DO NOTHING
                RETURNING id
                """,
            ).param("venue_id", venueId)
            .param("claimant_id", claimantId)
            .param("evidence", evidence)
            .query(UUID::class.java)
            .optional()
            .orElse(null)

    /** Looks up a single claim by [id], optionally locking it for update. */
    fun claim(
        id: UUID,
        lock: Boolean = false,
    ): VenueClaim? =
        jdbc
            .sql("SELECT $claimColumns FROM venue_claims WHERE id = :id" + if (lock) " FOR UPDATE" else "")
            .param("id", id)
            .query { rs, _ -> claim(rs) }
            .optional()
            .orElse(null)

    /** Claims submitted by [claimantId], newest first. */
    fun claimsBy(
        claimantId: UUID,
        cursor: String?,
        limit: Int,
    ): Page<VenueClaim> {
        val params = mutableMapOf<String, Any>("claimant_id" to claimantId, "limit" to limit + 1)
        var after = ""
        Cursor.decode(cursor, "created_at")?.let {
            after = "AND (created_at, id) < (:cursor_created_at, :cursor_id)"
            params["cursor_created_at"] = parseTime(it.key)
            params["cursor_id"] = it.id
        }
        val rows =
            jdbc
                .sql(
                    "SELECT $claimColumns FROM venue_claims WHERE claimant_id = :claimant_id $after ORDER BY created_at DESC, id DESC LIMIT :limit",
                ).params(params)
                .query { rs, _ -> claim(rs) }
                .list()
        return Cursor.page(rows, limit) { Cursor("created_at", it.createdAt.toString(), it.id) }
    }

    /** Pending venue claims, oldest first for FIFO moderation. */
    fun pendingClaims(
        cursor: String?,
        limit: Int,
    ): Page<VenueClaim> {
        val params = mutableMapOf<String, Any>("limit" to limit + 1)
        var after = ""
        Cursor.decode(cursor, "created_at")?.let {
            after = "AND (created_at, id) > (:cursor_created_at, :cursor_id)"
            params["cursor_created_at"] = parseTime(it.key)
            params["cursor_id"] = it.id
        }
        val rows =
            jdbc
                .sql("SELECT $claimColumns FROM venue_claims WHERE status = 'pending' $after ORDER BY created_at ASC, id ASC LIMIT :limit")
                .params(params)
                .query { rs, _ -> claim(rs) }
                .list()
        return Cursor.page(rows, limit) { Cursor("created_at", it.createdAt.toString(), it.id) }
    }

    /** Adds [userId] as a manager of [venueId] and records `claimed_at` if not already set. */
    fun addManager(
        venueId: UUID,
        userId: UUID,
    ) {
        jdbc
            .sql("INSERT INTO venue_managers (venue_id, user_id) VALUES (:venue_id, :user_id) ON CONFLICT DO NOTHING")
            .param("venue_id", venueId)
            .param("user_id", userId)
            .update()
        jdbc
            .sql("UPDATE venues SET claimed_at = coalesce(claimed_at, now()), updated_at = now() WHERE id = :venue_id")
            .param("venue_id", venueId)
            .update()
    }

    /** Records an admin's approval or rejection of [id]. */
    fun reviewClaim(
        id: UUID,
        review: VenueClaimReview,
        reviewerId: UUID,
        note: String?,
    ) {
        jdbc
            .sql(
                """
                UPDATE venue_claims
                SET status = :status, reviewer_id = :reviewer_id, review_note = :note, reviewed_at = now(), updated_at = now()
                WHERE id = :id
                """,
            ).param("id", id)
            .param("status", review.status)
            .param("reviewer_id", reviewerId)
            .param("note", note, Types.VARCHAR)
            .update()
    }

    /** Applies validated fields from [request] to [venueId]. */
    fun updateVenue(
        venueId: UUID,
        current: Venue,
        request: VenueUpdateRequest,
        metroId: UUID?,
    ) {
        val name = request.name?.trim() ?: current.name
        val description = request.description.patch(current.description)
        val url = request.website.patch(current.url)
        val line1 = request.addressLine1.patch(current.address.line1)
        val line2 = request.addressLine2.patch(current.address.line2)
        val locationWkt = request.location?.let { "SRID=4326;POINT(${it.lng} ${it.lat})" }
        jdbc
            .sql(
                """
                UPDATE venues
                SET name = :name,
                    description = :description,
                    url = :url,
                    address_line1 = :line1,
                    address_line2 = :line2,
                    location = coalesce(ST_GeogFromText(CAST(:location_wkt AS text)), location),
                    metro_id = coalesce(:metro_id, metro_id),
                    updated_at = now()
                WHERE id = :id
                """,
            ).param("id", venueId)
            .param("name", name)
            .param("description", description, Types.VARCHAR)
            .param("url", url, Types.VARCHAR)
            .param("line1", line1, Types.VARCHAR)
            .param("line2", line2, Types.VARCHAR)
            .param("location_wkt", locationWkt, Types.VARCHAR)
            .param("metro_id", metroId, Types.OTHER)
            .update()
    }

    private fun claim(rs: ResultSet) =
        VenueClaim(
            id = rs.getObject("id", UUID::class.java),
            venueId = rs.getObject("venue_id", UUID::class.java),
            claimantId = rs.getObject("claimant_id", UUID::class.java),
            evidence = rs.getString("evidence"),
            status = rs.getString("status"),
            reviewerId = rs.getObject("reviewer_id", UUID::class.java),
            reviewNote = rs.getString("review_note"),
            reviewedAt = rs.getObject("reviewed_at", OffsetDateTime::class.java),
            createdAt = rs.getObject("created_at", OffsetDateTime::class.java),
            updatedAt = rs.getObject("updated_at", OffsetDateTime::class.java),
        )

    private fun parseTime(value: String): OffsetDateTime =
        try {
            OffsetDateTime.parse(value)
        } catch (_: DateTimeParseException) {
            throw InvalidParameterException("cursor", "invalid cursor")
        }

    private fun Optional<String>?.patch(current: String?): String? = if (this == null) current else orElse(null)?.trim()?.ifEmpty { null }
}

/** Business logic for venue claims, admin moderation, and manager/admin venue edits. */
@Service
class VenueClaimsService(
    /** Repository for venue claims and managers. */
    private val repository: VenueClaimsRepository,
    /** Repository for reading venues. */
    private val eventsRepository: EventsRepository,
    /** Places module API for metro lookup on admin location updates. */
    private val places: PlacesApi,
    /** Users module API for caller identity and admin checks. */
    private val users: UsersApi,
) {
    /** Submits a pending claim on [venueId]; 409 if already a manager or already has a pending claim. */
    @Transactional
    fun claim(
        venueId: UUID,
        request: VenueClaimRequest,
    ): VenueClaim {
        val user = users.requireCurrentUser()
        val evidence = request.evidence?.trim()
        if (evidence.isNullOrEmpty()) throw invalidField("evidence", "evidence is required")
        maxLength(evidence, "evidence", DESCRIPTION_MAX)
        eventsRepository.venue(venueId) ?: throw NotFoundException("no venue $venueId")
        if (repository.isManager(venueId, user.id)) throw conflict("you already manage venue $venueId")
        val id = repository.insertClaim(venueId, user.id, evidence) ?: throw conflict("you already have a pending claim on venue $venueId")
        return repository.claim(id)!!
    }

    /** Current user's venue claims, newest first. */
    fun myClaims(
        cursor: String?,
        limit: Int,
    ): Page<VenueClaim> = repository.claimsBy(users.requireCurrentUser().id, cursor, limit)

    /** Admin-only queue of pending venue claims, oldest first. */
    fun pendingClaims(
        cursor: String?,
        limit: Int,
    ): Page<VenueClaim> {
        requireAdmin()
        return repository.pendingClaims(cursor, limit)
    }

    /** Admin-only moderation of [id]; approving adds the claimant as a manager and marks the venue claimed. */
    @Transactional
    fun reviewClaim(
        id: UUID,
        review: VenueClaimReview,
        request: VenueReviewRequest?,
    ): VenueClaim {
        val admin = requireAdmin()
        val note = note(review, request?.note)
        val claim = repository.claim(id, lock = true) ?: throw NotFoundException("no claim $id")
        if (claim.status != "pending") throw conflict("claim $id is already ${claim.status}")
        if (review == VenueClaimReview.APPROVE) repository.addManager(claim.venueId, claim.claimantId)
        repository.reviewClaim(id, review, admin.id, note)
        return repository.claim(id)!!
    }

    /** Managers edit description, website and address lines; name and location stay admin-only. */
    @Transactional
    fun update(
        venueId: UUID,
        request: VenueUpdateRequest,
    ): Venue {
        val user = users.requireCurrentUser()
        val current = eventsRepository.venue(venueId, user.id) ?: throw NotFoundException("no venue $venueId")
        if (!user.isAdmin) {
            if (!repository.isManager(venueId, user.id)) throw forbidden("only this venue's managers can edit it")
            if (request.name != null || request.location != null) {
                throw forbidden("only an admin can change name or location")
            }
        }
        request.description?.orElse(null)?.let { maxLength(it, "description", DESCRIPTION_MAX) }
        request.website
            ?.orElse(null)
            ?.trim()
            ?.ifEmpty { null }
            ?.let(::website)
        request.addressLine1?.orElse(null)?.let { maxLength(it, "address_line1", ADDRESS_MAX) }
        request.addressLine2?.orElse(null)?.let { maxLength(it, "address_line2", ADDRESS_MAX) }
        request.name?.let(::name)
        val metroId =
            request.location?.let {
                (
                    places.metroContaining(point(it, "location"))
                        ?: throw invalidField("location", "location is outside every known metro")
                ).id
            }
        repository.updateVenue(venueId, current, request, metroId)
        return eventsRepository.venue(venueId, user.id)!!
    }

    private fun requireAdmin(): CurrentUser = users.requireCurrentUser().also { if (!it.isAdmin) throw forbidden("admins only") }

    private fun note(
        review: VenueClaimReview,
        note: String?,
    ): String? {
        val trimmed = note?.trim()?.takeIf { it.isNotEmpty() }
        if (review == VenueClaimReview.REJECT && trimmed == null) throw invalidField("note", "a note is required to reject")
        trimmed?.let { maxLength(it, "note", NOTE_MAX) }
        return trimmed
    }

    private fun name(value: String): String {
        val trimmed = value.trim()
        if (trimmed.isEmpty() || trimmed.length > NAME_MAX) throw invalidField("name", "name must be 1 to $NAME_MAX characters")
        return trimmed
    }

    private fun point(
        value: LatLng,
        field: String,
    ): LatLng {
        if (!value.lat.isFinite() || value.lat !in -90.0..90.0 || !value.lng.isFinite() || value.lng !in -180.0..180.0) {
            throw invalidField(field, "$field must be a valid lat/lng")
        }
        return value
    }

    private fun website(value: String) {
        val ok =
            value.length <= URL_MAX &&
                runCatching { URI(value) }.getOrNull()?.let { it.scheme == "https" && !it.host.isNullOrEmpty() } == true
        if (!ok) throw invalidField("website", "website must be an https URL")
    }

    private fun maxLength(
        value: String,
        field: String,
        max: Int,
    ) {
        if (value.length > max) throw invalidField(field, "$field must be at most $max characters")
    }

    /** Validation limits and RFC 7807 error helpers for venue claims and edits. */
    companion object {
        /** Maximum length of a venue name. */
        const val NAME_MAX = 120

        /** Maximum length of a venue description or claim evidence. */
        const val DESCRIPTION_MAX = 2000

        /** Maximum length of an address line. */
        const val ADDRESS_MAX = 200

        /** Maximum length of a moderation note. */
        const val NOTE_MAX = 1000

        /** Maximum length of a website URL. */
        const val URL_MAX = 2048

        /** Builds a 400 ProblemDetail pointing at [field]. */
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

        /** Builds a 409 Conflict ProblemDetail. */
        fun conflict(detail: String) =
            ErrorResponseException(HttpStatus.CONFLICT, ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, detail), null)

        /** Builds a 403 Forbidden ProblemDetail. */
        fun forbidden(detail: String) =
            ErrorResponseException(HttpStatus.FORBIDDEN, ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, detail), null)
    }
}

/** REST endpoints for claiming venues, moderating venue claims, and editing claimed venues. */
@RestController
@Tag(name = "events")
class VenueClaimsController(
    /** Service backing venue claims and edits. */
    private val claims: VenueClaimsService,
) {
    @PostMapping("/venues/{id}/claims")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Claim a venue you run; one pending claim per venue (409)")
    fun claim(
        @PathVariable id: UUID,
        @RequestBody request: VenueClaimRequest,
    ): VenueClaim = claims.claim(id, request)

    @PatchMapping("/venues/{id}")
    @Operation(summary = "Edit a venue: managers change description, website and address lines; admins also name and location")
    fun update(
        @PathVariable id: UUID,
        @RequestBody request: VenueUpdateRequest,
    ): Venue = claims.update(id, request)

    @GetMapping("/me/venue-claims")
    @Operation(summary = "My venue claims, newest first")
    fun myClaims(
        @Parameter(description = "1 to 200, default 50") @RequestParam(required = false) limit: Int?,
        @Parameter(description = "next_cursor of the previous page") @RequestParam(required = false) cursor: String?,
    ): Page<VenueClaim> = claims.myClaims(cursor, Limit.of(limit))

    @GetMapping("/venues/claims/pending")
    @Operation(summary = "Admin: pending venue claims, oldest first")
    fun pendingClaims(
        @Parameter(description = "1 to 200, default 50") @RequestParam(required = false) limit: Int?,
        @Parameter(description = "next_cursor of the previous page") @RequestParam(required = false) cursor: String?,
    ): Page<VenueClaim> = claims.pendingClaims(cursor, Limit.of(limit))

    @PostMapping("/venues/claims/{id}/approve")
    @Operation(summary = "Admin: approve a venue claim, making the claimant a manager")
    fun approveClaim(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: VenueReviewRequest?,
    ): VenueClaim = claims.reviewClaim(id, VenueClaimReview.APPROVE, request)

    @PostMapping("/venues/claims/{id}/reject")
    @Operation(summary = "Admin: reject a venue claim with a note")
    fun rejectClaim(
        @PathVariable id: UUID,
        @RequestBody request: VenueReviewRequest,
    ): VenueClaim = claims.reviewClaim(id, VenueClaimReview.REJECT, request)
}
