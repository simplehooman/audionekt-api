package com.audionekt.core.places.internal

import com.audionekt.core.places.api.Cursor
import com.audionekt.core.places.api.InvalidParameterException
import com.audionekt.core.places.api.LatLng
import com.audionekt.core.places.api.Limit
import com.audionekt.core.places.api.NotFoundException
import com.audionekt.core.places.api.Page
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
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.Optional
import java.util.UUID

/**
 * How a submission is matched against existing places: the ingestion matcher's rules (same
 * metro and category, within [radiusM], pg_trgm name similarity of at least [minSimilarity]).
 */
@ConfigurationProperties("audionekt.places.match")
data class PlaceMatchProperties(
    /** Metres; ingestion's `INGEST_MATCH_RADIUS_M`. */
    val radiusM: Double = 75.0,
    /** 0 to 1; ingestion's `INGEST_MATCH_MIN_SIMILARITY`. */
    val minSimilarity: Double = 0.6,
)

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PlaceMatchProperties::class)
class PlaceContributionsConfig

/** Body of `POST /places/submissions`. */
data class PlaceSubmissionRequest(
    /** 1–120 characters. */
    val name: String? = null,
    /** `recording_studio`, `rehearsal_space`, `record_store` or `instrument_store`. */
    @field:Schema(allowableValues = ["recording_studio", "rehearsal_space", "record_store", "instrument_store"])
    val category: String? = null,
    /** Where it is, inside a known metro. Shown on the map once approved. */
    val location: LatLng? = null,
    /** Must be true: a commercial or public location, not a home (home studios belong on profiles). */
    val commercialOrPublic: Boolean? = null,
    /** At most 2000 characters. */
    val description: String? = null,
    /** Postal address; each line at most 200 characters. */
    val address: Address? = null,
    /** `https` link. */
    val website: String? = null,
    /** At most 40 characters. */
    val phone: String? = null,
)

/** Body of `POST /places/{id}/claims`. */
data class PlaceClaimRequest(
    /** Why you run this place (a role, a work email domain, a link): 1–2000 characters. */
    val evidence: String? = null,
)

/** Body of the moderation `approve` and `reject` calls. */
data class ReviewRequest(
    /** Shown to the submitter or claimant; at most 1000 characters, required to reject. */
    val note: String? = null,
)

/**
 * Body of `PATCH /places/{id}`. Absent fields are unchanged; nullable ones clear with null.
 * Managers may change `description`, `website`, `phone` and the address lines; `name`,
 * `category` and `location` are admin-only.
 */
data class PlaceUpdateRequest(
    /** At most 2000 characters. */
    @field:Schema(implementation = String::class, nullable = true)
    val description: Optional<String>? = null,
    /** `https` link. */
    @field:Schema(implementation = String::class, nullable = true)
    val website: Optional<String>? = null,
    /** At most 40 characters. */
    @field:Schema(implementation = String::class, nullable = true)
    val phone: Optional<String>? = null,
    /** At most 200 characters. */
    @field:Schema(implementation = String::class, nullable = true)
    val addressLine1: Optional<String>? = null,
    /** At most 200 characters. */
    @field:Schema(implementation = String::class, nullable = true)
    val addressLine2: Optional<String>? = null,
    /** Admin only; 1–120 characters. */
    val name: String? = null,
    /** Admin only. */
    @field:Schema(allowableValues = ["recording_studio", "rehearsal_space", "record_store", "instrument_store"])
    val category: String? = null,
    /** Admin only; inside a known metro. */
    val location: LatLng? = null,
)

/** A proposed place, as its submitter and the admins see it. */
data class PlaceSubmission(
    val id: UUID,
    /** `pending`, `approved` or `rejected`. */
    @field:Schema(allowableValues = ["pending", "approved", "rejected"])
    val status: String,
    val submitterId: UUID,
    val name: String,
    val category: String,
    val location: LatLng,
    val metro: String,
    val description: String?,
    val address: Address,
    val website: String?,
    val phone: String?,
    /** The place created on approval. */
    val placeId: UUID?,
    val reviewNote: String?,
    val reviewedAt: OffsetDateTime?,
    val createdAt: OffsetDateTime,
)

/** A request to manage a place, as its claimant and the admins see it. */
data class PlaceClaim(
    val id: UUID,
    /** `pending`, `approved` or `rejected`. */
    @field:Schema(allowableValues = ["pending", "approved", "rejected"])
    val status: String,
    val placeId: UUID,
    val placeName: String,
    val claimantId: UUID,
    val evidence: String,
    val reviewNote: String?,
    val reviewedAt: OffsetDateTime?,
    val createdAt: OffsetDateTime,
)

/** A review decision. */
enum class Review(
    val status: String,
) {
    APPROVE("approved"),
    REJECT("rejected"),
}

@Repository
class PlaceContributionsRepository(
    private val jdbc: JdbcClient,
    private val match: PlaceMatchProperties,
) {
    private val submissionColumns =
        """
        s.id, s.status, s.submitter_id, s.name, s.category, ST_Y(s.location::geometry) AS lat, ST_X(s.location::geometry) AS lng,
        m.slug AS metro, s.description, s.address_line1, s.address_line2, s.city, s.state, s.postal_code, s.country,
        s.website, s.phone, s.place_id, s.review_note, s.reviewed_at, s.created_at
        """

    private val claimColumns =
        """
        c.id, c.status, c.place_id, p.name AS place_name, c.claimant_id, c.evidence, c.review_note, c.reviewed_at, c.created_at
        """

    /** The best existing place that [name] at [point] likely duplicates. */
    fun likelyDuplicate(
        metroId: UUID,
        category: String,
        point: LatLng,
        name: String,
    ): UUID? =
        jdbc
            .sql(
                """
                WITH c AS (SELECT ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography AS pt)
                SELECT p.id FROM places p, c
                WHERE p.metro_id = :metro AND p.category = :category
                  AND ST_DWithin(p.location, c.pt, :radius)
                  AND similarity(p.name, :name) >= :similarity
                ORDER BY similarity(p.name, :name) DESC, ST_Distance(p.location, c.pt), p.id
                LIMIT 1
                """,
            ).param("lng", point.lng)
            .param("lat", point.lat)
            .param("metro", metroId)
            .param("category", category)
            .param("radius", match.radiusM)
            .param("name", name)
            .param("similarity", match.minSimilarity)
            .query(UUID::class.java)
            .optional()
            .orElse(null)

    /** The oldest pending submission that [name] at [point] likely duplicates, by the same rule as [likelyDuplicate]. */
    fun likelyDuplicateSubmission(
        metroId: UUID,
        category: String,
        point: LatLng,
        name: String,
    ): UUID? =
        jdbc
            .sql(
                """
                WITH c AS (SELECT ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography AS pt)
                SELECT s.id FROM place_submissions s, c
                WHERE s.status = 'pending' AND s.metro_id = :metro AND s.category = :category
                  AND ST_DWithin(s.location, c.pt, :radius)
                  AND similarity(s.name, :name) >= :similarity
                ORDER BY s.created_at, s.id
                LIMIT 1
                """,
            ).param("lng", point.lng)
            .param("lat", point.lat)
            .param("metro", metroId)
            .param("category", category)
            .param("radius", match.radiusM)
            .param("name", name)
            .param("similarity", match.minSimilarity)
            .query(UUID::class.java)
            .optional()
            .orElse(null)

    /** Serializes submissions per metro and category until commit, so two identical ones can't both pass the duplicate check. */
    fun lockSubmissions(
        metroId: UUID,
        category: String,
    ) {
        jdbc
            .sql("SELECT pg_advisory_xact_lock(hashtextextended('place_submissions:' || :metro || ':' || :category, 0))")
            .param("metro", metroId.toString())
            .param("category", category)
            .query()
            .singleValue()
    }

    fun insertSubmission(
        submitterId: UUID,
        metroId: UUID,
        request: PlaceSubmissionRequest,
        name: String,
        point: LatLng,
    ): UUID {
        val address = request.address
        return jdbc
            .sql(
                """
                INSERT INTO place_submissions (submitter_id, name, category, description, address_line1, address_line2, city,
                    state, postal_code, country, website, phone, location, metro_id, commercial_or_public)
                VALUES (:submitter, :name, :category, :description, :line1, :line2, :city, :state, :postal_code, :country,
                    :website, :phone, ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography, :metro, TRUE)
                RETURNING id
                """,
            ).param("submitter", submitterId)
            .param("name", name)
            .param("category", request.category)
            .param("description", request.description)
            .param("line1", address?.line1)
            .param("line2", address?.line2)
            .param("city", address?.city)
            .param("state", address?.state)
            .param("postal_code", address?.postalCode)
            .param("country", address?.country)
            .param("website", request.website)
            .param("phone", request.phone)
            .param("lng", point.lng)
            .param("lat", point.lat)
            .param("metro", metroId)
            .query(UUID::class.java)
            .single()
    }

    fun submission(
        id: UUID,
        lock: Boolean = false,
    ): PlaceSubmission? =
        jdbc
            .sql(
                "SELECT $submissionColumns FROM place_submissions s JOIN metros m ON m.id = s.metro_id WHERE s.id = :id" +
                    if (lock) " FOR UPDATE OF s" else "",
            ).param("id", id)
            .query { rs, _ -> submission(rs) }
            .optional()
            .orElse(null)

    /** A submitter's submissions, newest first. */
    fun submissionsBy(
        submitterId: UUID,
        cursor: String?,
        limit: Int,
    ): Page<PlaceSubmission> =
        page(
            "place_submissions s JOIN metros m ON m.id = s.metro_id",
            "s",
            submissionColumns,
            "s.submitter_id = :user",
            submitterId,
            cursor,
            limit,
            newestFirst = true,
        ) {
            submission(it)
        }

    /** Pending submissions, oldest first. */
    fun pendingSubmissions(
        cursor: String?,
        limit: Int,
    ): Page<PlaceSubmission> =
        page(
            "place_submissions s JOIN metros m ON m.id = s.metro_id",
            "s",
            submissionColumns,
            "s.status = 'pending'",
            null,
            cursor,
            limit,
            newestFirst = false,
        ) {
            submission(it)
        }

    /** Creates the place from [submissionId] with a `user` source row; returns its id. */
    fun createPlaceFrom(submissionId: UUID): UUID {
        val placeId =
            jdbc
                .sql(
                    """
                    INSERT INTO places (name, category, description, address_line1, address_line2, city, state, postal_code,
                        country, location, metro_id, website, phone)
                    SELECT name, category, description, address_line1, address_line2, city, state, postal_code,
                        country, location, metro_id, website, phone
                    FROM place_submissions WHERE id = :id
                    RETURNING id
                    """,
                ).param("id", submissionId)
                .query(UUID::class.java)
                .single()
        jdbc
            .sql(
                """
                INSERT INTO place_sources (place_id, source, source_id, license, attribution, raw, last_synced_at)
                VALUES (:place, 'user', :source_id, :license, :attribution, jsonb_build_object('submission_id', :source_id), now())
                """,
            ).param("place", placeId)
            .param("source_id", submissionId.toString())
            .param("license", USER_LICENSE)
            .param("attribution", USER_ATTRIBUTION)
            .update()
        return placeId
    }

    fun reviewSubmission(
        id: UUID,
        review: Review,
        reviewerId: UUID,
        note: String?,
        placeId: UUID?,
    ) {
        jdbc
            .sql(
                """
                UPDATE place_submissions SET status = :status, reviewer_id = :reviewer, review_note = :note,
                    reviewed_at = now(), place_id = :place, updated_at = now()
                WHERE id = :id
                """,
            ).param("status", review.status)
            .param("reviewer", reviewerId)
            .param("note", note)
            .param("place", placeId)
            .param("id", id)
            .update()
    }

    /** Inserts a pending claim; null when the claimant already has one for this place. */
    fun insertClaim(
        placeId: UUID,
        claimantId: UUID,
        evidence: String,
    ): UUID? =
        jdbc
            .sql(
                """
                INSERT INTO place_claims (place_id, claimant_id, evidence) VALUES (:place, :claimant, :evidence)
                ON CONFLICT (place_id, claimant_id) WHERE status = 'pending' DO NOTHING
                RETURNING id
                """,
            ).param("place", placeId)
            .param("claimant", claimantId)
            .param("evidence", evidence)
            .query(UUID::class.java)
            .optional()
            .orElse(null)

    fun claim(
        id: UUID,
        lock: Boolean = false,
    ): PlaceClaim? =
        jdbc
            .sql(
                "SELECT $claimColumns FROM place_claims c JOIN places p ON p.id = c.place_id WHERE c.id = :id" +
                    if (lock) " FOR UPDATE OF c" else "",
            ).param("id", id)
            .query { rs, _ -> claim(rs) }
            .optional()
            .orElse(null)

    /** A claimant's claims, newest first. */
    fun claimsBy(
        claimantId: UUID,
        cursor: String?,
        limit: Int,
    ): Page<PlaceClaim> =
        page(
            "place_claims c JOIN places p ON p.id = c.place_id",
            "c",
            claimColumns,
            "c.claimant_id = :user",
            claimantId,
            cursor,
            limit,
            newestFirst = true,
        ) {
            claim(it)
        }

    /** Pending claims, oldest first. */
    fun pendingClaims(
        cursor: String?,
        limit: Int,
    ): Page<PlaceClaim> =
        page(
            "place_claims c JOIN places p ON p.id = c.place_id",
            "c",
            claimColumns,
            "c.status = 'pending'",
            null,
            cursor,
            limit,
            newestFirst = false,
        ) {
            claim(it)
        }

    fun reviewClaim(
        id: UUID,
        review: Review,
        reviewerId: UUID,
        note: String?,
    ) {
        jdbc
            .sql(
                """
                UPDATE place_claims SET status = :status, reviewer_id = :reviewer, review_note = :note,
                    reviewed_at = now(), updated_at = now()
                WHERE id = :id
                """,
            ).param("status", review.status)
            .param("reviewer", reviewerId)
            .param("note", note)
            .param("id", id)
            .update()
    }

    /** Makes [userId] a manager of [placeId] and marks the place claimed. */
    fun addManager(
        placeId: UUID,
        userId: UUID,
    ) {
        jdbc
            .sql("INSERT INTO place_managers (place_id, user_id) VALUES (:place, :user) ON CONFLICT DO NOTHING")
            .param("place", placeId)
            .param("user", userId)
            .update()
        jdbc
            .sql("UPDATE places SET claimed_at = coalesce(claimed_at, now()), updated_at = now() WHERE id = :place")
            .param("place", placeId)
            .update()
    }

    fun isManager(
        placeId: UUID,
        userId: UUID,
    ): Boolean =
        jdbc
            .sql("SELECT EXISTS (SELECT 1 FROM place_managers WHERE place_id = :place AND user_id = :user)")
            .param("place", placeId)
            .param("user", userId)
            .query(Boolean::class.java)
            .single()

    /** Applies an already validated update. */
    fun updatePlace(
        placeId: UUID,
        current: PlaceDetail,
        request: PlaceUpdateRequest,
        metroId: UUID?,
    ) {
        val location = request.location ?: current.location
        jdbc
            .sql(
                """
                UPDATE places SET description = :description, website = :website, phone = :phone,
                    address_line1 = :line1, address_line2 = :line2, name = :name, category = :category,
                    location = ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography,
                    metro_id = coalesce(:metro, metro_id), updated_at = now()
                WHERE id = :id
                """,
            ).param("description", request.description.patch(current.description))
            .param("website", request.website.patch(current.website))
            .param("phone", request.phone.patch(current.phone))
            .param("line1", request.addressLine1.patch(current.address.line1))
            .param("line2", request.addressLine2.patch(current.address.line2))
            .param("name", request.name?.trim() ?: current.name)
            .param("category", request.category ?: current.category)
            .param("lng", location.lng)
            .param("lat", location.lat)
            .param("metro", metroId)
            .param("id", placeId)
            .update()
    }

    private fun <T> page(
        from: String,
        alias: String,
        columns: String,
        condition: String,
        userId: UUID?,
        cursor: String?,
        limit: Int,
        newestFirst: Boolean,
        row: (ResultSet) -> T,
    ): Page<T> where T : Any {
        val params = mutableMapOf<String, Any>("limit" to limit + 1)
        userId?.let { params["user"] = it }
        val where = mutableListOf(condition)
        val kind = if (newestFirst) "newest" else "oldest"
        val compare = if (newestFirst) "<" else ">"
        val order = if (newestFirst) "DESC" else "ASC"
        Cursor.decode(cursor, kind)?.let {
            where += "($alias.created_at, $alias.id) $compare (:cursor_at, :cursor_id)"
            params["cursor_at"] =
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
                    "SELECT $columns FROM $from WHERE ${where.joinToString(" AND ")} " +
                        "ORDER BY $alias.created_at $order, $alias.id $order LIMIT :limit",
                ).params(params)
                .query { rs, _ ->
                    (rs.getObject("created_at", OffsetDateTime::class.java) to rs.getObject("id", UUID::class.java)) to
                        row(rs)
                }.list()
        val page = Cursor.page(rows, limit) { Cursor(kind, it.first.first.toString(), it.first.second) }
        return Page(page.items.map { it.second }, page.nextCursor)
    }

    private fun submission(rs: ResultSet) =
        PlaceSubmission(
            id = rs.getObject("id", UUID::class.java),
            status = rs.getString("status"),
            submitterId = rs.getObject("submitter_id", UUID::class.java),
            name = rs.getString("name"),
            category = rs.getString("category"),
            location = LatLng(rs.getDouble("lat"), rs.getDouble("lng")),
            metro = rs.getString("metro"),
            description = rs.getString("description"),
            address =
                Address(
                    rs.getString("address_line1"),
                    rs.getString("address_line2"),
                    rs.getString("city"),
                    rs.getString("state"),
                    rs.getString("postal_code"),
                    rs.getString("country"),
                ),
            website = rs.getString("website"),
            phone = rs.getString("phone"),
            placeId = rs.getObject("place_id", UUID::class.java),
            reviewNote = rs.getString("review_note"),
            reviewedAt = rs.getObject("reviewed_at", OffsetDateTime::class.java),
            createdAt = rs.getObject("created_at", OffsetDateTime::class.java),
        )

    private fun claim(rs: ResultSet) =
        PlaceClaim(
            id = rs.getObject("id", UUID::class.java),
            status = rs.getString("status"),
            placeId = rs.getObject("place_id", UUID::class.java),
            placeName = rs.getString("place_name"),
            claimantId = rs.getObject("claimant_id", UUID::class.java),
            evidence = rs.getString("evidence"),
            reviewNote = rs.getString("review_note"),
            reviewedAt = rs.getObject("reviewed_at", OffsetDateTime::class.java),
            createdAt = rs.getObject("created_at", OffsetDateTime::class.java),
        )

    private fun <T : Any> Optional<T>?.patch(current: T?): T? = if (this == null) current else orElse(null)

    companion object {
        const val USER_LICENSE = "Audionekt user submission"
        const val USER_ATTRIBUTION = "Audionekt contributors"
    }
}

@Service
class PlaceContributionsService(
    private val users: UsersApi,
    private val places: PlacesService,
    private val placesRepository: PlacesRepository,
    private val repository: PlaceContributionsRepository,
) {
    @Transactional
    fun submit(request: PlaceSubmissionRequest): PlaceSubmission {
        val user = users.requireCurrentUser()
        if (request.commercialOrPublic != true) {
            throw invalidField(
                "commercial_or_public",
                "confirm this is a commercial or public location, not a home; home studios go on your profile instead",
            )
        }
        val name = name(request.name)
        val category = category(request.category)
        val description = request.description?.also { maxLength(it, "description", DESCRIPTION_MAX) }
        request.address?.let(::validate)
        request.website?.let(::website)
        request.phone?.let(::phone)
        val point = point(required(request.location, "location"), "location")
        val metro = places.metroContaining(point) ?: throw invalidField("location", "location is outside every known metro")
        repository.likelyDuplicate(metro.id, category, point, name)?.let { throw duplicate(it) }
        repository.lockSubmissions(metro.id, category)
        repository.likelyDuplicateSubmission(metro.id, category, point, name)?.let { throw duplicateSubmission(it) }
        val id = repository.insertSubmission(user.id, metro.id, request.copy(category = category, description = description), name, point)
        return repository.submission(id)!!
    }

    fun mySubmissions(
        cursor: String?,
        limit: Int,
    ) = repository.submissionsBy(users.requireCurrentUser().id, cursor, limit)

    fun pendingSubmissions(
        cursor: String?,
        limit: Int,
    ): Page<PlaceSubmission> {
        requireAdmin()
        return repository.pendingSubmissions(cursor, limit)
    }

    /** Approving creates the place, unless one now likely duplicates it (409; reject instead). */
    @Transactional
    fun reviewSubmission(
        id: UUID,
        review: Review,
        request: ReviewRequest?,
    ): PlaceSubmission {
        val admin = requireAdmin()
        val note = note(review, request?.note)
        val submission = repository.submission(id, lock = true) ?: throw NotFoundException("no submission $id")
        if (submission.status != "pending") throw conflict("submission $id is already ${submission.status}")
        var placeId: UUID? = null
        if (review == Review.APPROVE) {
            val metro = places.metroContaining(submission.location) ?: throw conflict("submission $id is outside every known metro")
            repository.likelyDuplicate(metro.id, submission.category, submission.location, submission.name)?.let { throw duplicate(it) }
            placeId = repository.createPlaceFrom(id)
        }
        repository.reviewSubmission(id, review, admin.id, note, placeId)
        return repository.submission(id)!!
    }

    @Transactional
    fun claim(
        placeId: UUID,
        request: PlaceClaimRequest,
    ): PlaceClaim {
        val user = users.requireCurrentUser()
        val evidence = request.evidence?.trim()
        if (evidence.isNullOrEmpty()) throw invalidField("evidence", "evidence is required")
        maxLength(evidence, "evidence", DESCRIPTION_MAX)
        placesRepository.find(placeId) ?: throw NotFoundException("no place $placeId")
        if (repository.isManager(placeId, user.id)) throw conflict("you already manage place $placeId")
        val id = repository.insertClaim(placeId, user.id, evidence) ?: throw conflict("you already have a pending claim on place $placeId")
        return repository.claim(id)!!
    }

    fun myClaims(
        cursor: String?,
        limit: Int,
    ) = repository.claimsBy(users.requireCurrentUser().id, cursor, limit)

    fun pendingClaims(
        cursor: String?,
        limit: Int,
    ): Page<PlaceClaim> {
        requireAdmin()
        return repository.pendingClaims(cursor, limit)
    }

    /** Approving makes the claimant a manager and marks the place claimed. */
    @Transactional
    fun reviewClaim(
        id: UUID,
        review: Review,
        request: ReviewRequest?,
    ): PlaceClaim {
        val admin = requireAdmin()
        val note = note(review, request?.note)
        val claim = repository.claim(id, lock = true) ?: throw NotFoundException("no claim $id")
        if (claim.status != "pending") throw conflict("claim $id is already ${claim.status}")
        if (review == Review.APPROVE) repository.addManager(claim.placeId, claim.claimantId)
        repository.reviewClaim(id, review, admin.id, note)
        return repository.claim(id)!!
    }

    /** Managers edit the details; name, category and location stay admin-only. */
    @Transactional
    fun update(
        placeId: UUID,
        request: PlaceUpdateRequest,
    ): PlaceDetail {
        val user = users.requireCurrentUser()
        val current = placesRepository.find(placeId) ?: throw NotFoundException("no place $placeId")
        if (!user.isAdmin) {
            if (!repository.isManager(placeId, user.id)) throw forbidden("only this place's managers can edit it")
            if (request.name != null || request.category != null || request.location != null) {
                throw forbidden("only an admin can change name, category or location")
            }
        }
        request.description?.orElse(null)?.let { maxLength(it, "description", DESCRIPTION_MAX) }
        request.website?.orElse(null)?.let(::website)
        request.phone?.orElse(null)?.let(::phone)
        request.addressLine1?.orElse(null)?.let { maxLength(it, "address_line1", ADDRESS_MAX) }
        request.addressLine2?.orElse(null)?.let { maxLength(it, "address_line2", ADDRESS_MAX) }
        request.name?.let(::name)
        request.category?.let(::category)
        val metroId =
            request.location?.let {
                (
                    places.metroContaining(
                        point(it, "location"),
                    ) ?: throw invalidField("location", "location is outside every known metro")
                ).id
            }
        repository.updatePlace(placeId, current, request, metroId)
        return placesRepository.find(placeId)!!
    }

    private fun requireAdmin(): CurrentUser = users.requireCurrentUser().also { if (!it.isAdmin) throw forbidden("admins only") }

    private fun note(
        review: Review,
        note: String?,
    ): String? {
        val trimmed = note?.trim()?.takeIf { it.isNotEmpty() }
        if (review == Review.REJECT && trimmed == null) throw invalidField("note", "a note is required to reject")
        trimmed?.let { maxLength(it, "note", NOTE_MAX) }
        return trimmed
    }

    private fun name(value: String?): String {
        val name = required(value, "name").trim()
        if (name.isEmpty() || name.length > NAME_MAX) throw invalidField("name", "name must be 1 to $NAME_MAX characters")
        return name
    }

    private fun category(value: String?): String {
        val category = required(value, "category")
        if (category !in
            CATEGORIES
        ) {
            throw invalidField("category", "unknown category '$category'; use one of ${CATEGORIES.sorted().joinToString()}")
        }
        return category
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

    private fun validate(address: Address) {
        mapOf(
            "address.line1" to address.line1,
            "address.line2" to address.line2,
            "address.city" to address.city,
            "address.state" to address.state,
            "address.postal_code" to address.postalCode,
            "address.country" to address.country,
        ).forEach { (field, value) -> value?.let { maxLength(it, field, ADDRESS_MAX) } }
    }

    private fun website(value: String) {
        val ok =
            value.length <= URL_MAX &&
                runCatching { URI(value) }.getOrNull()?.let { it.scheme == "https" && !it.host.isNullOrEmpty() } == true
        if (!ok) throw invalidField("website", "website must be an https URL")
    }

    private fun phone(value: String) = maxLength(value, "phone", PHONE_MAX)

    private fun maxLength(
        value: String,
        field: String,
        max: Int,
    ) {
        if (value.length > max) throw invalidField(field, "$field must be at most $max characters")
    }

    private fun <T> required(
        value: T?,
        field: String,
    ): T = value ?: throw invalidField(field, "$field is required")

    companion object {
        const val NAME_MAX = 120
        const val DESCRIPTION_MAX = 2000
        const val ADDRESS_MAX = 200
        const val PHONE_MAX = 40
        const val NOTE_MAX = 1000
        const val URL_MAX = 2048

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

        fun forbidden(detail: String) =
            ErrorResponseException(HttpStatus.FORBIDDEN, ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, detail), null)

        fun duplicate(existing: UUID) =
            ErrorResponseException(
                HttpStatus.CONFLICT,
                ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "this looks like a place that's already on the map").apply {
                    title = "Likely duplicate"
                    setProperty("existing_place_id", existing)
                },
                null,
            )

        fun duplicateSubmission(existing: UUID) =
            ErrorResponseException(
                HttpStatus.CONFLICT,
                ProblemDetail
                    .forStatusAndDetail(
                        HttpStatus.CONFLICT,
                        "this place has already been submitted and is waiting for review",
                    ).apply {
                        title = "Likely duplicate"
                        setProperty("existing_submission_id", existing)
                    },
                null,
            )
    }
}

@RestController
@Tag(name = "places")
class PlaceContributionsController(
    private val contributions: PlaceContributionsService,
) {
    @PostMapping("/places/submissions")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Submit a missing place for review",
        description =
            "Commercial or public locations only (commercial_or_public must be true). A likely duplicate of an existing place " +
                "(same category, within 75 m, similar name) is a 409 with existing_place_id; a likely duplicate of a pending " +
                "submission is a 409 with existing_submission_id.",
    )
    fun submit(
        @RequestBody request: PlaceSubmissionRequest,
    ): PlaceSubmission = contributions.submit(request)

    @PostMapping("/places/{id}/claims")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Claim a place you run; one pending claim per place (409)")
    fun claim(
        @PathVariable id: UUID,
        @RequestBody request: PlaceClaimRequest,
    ): PlaceClaim = contributions.claim(id, request)

    @PatchMapping("/places/{id}")
    @Operation(
        summary = "Edit a place: managers change description, website, phone and address lines; admins also name, category and location",
    )
    fun update(
        @PathVariable id: UUID,
        @RequestBody request: PlaceUpdateRequest,
    ): PlaceDetail = contributions.update(id, request)

    @GetMapping("/me/submissions")
    @Operation(summary = "My place submissions, newest first")
    fun mySubmissions(
        @Parameter(description = "1 to 200, default 50") @RequestParam(required = false) limit: Int?,
        @Parameter(description = "next_cursor of the previous page") @RequestParam(required = false) cursor: String?,
    ): Page<PlaceSubmission> = contributions.mySubmissions(cursor, Limit.of(limit))

    @GetMapping("/me/claims")
    @Operation(summary = "My place claims, newest first")
    fun myClaims(
        @Parameter(description = "1 to 200, default 50") @RequestParam(required = false) limit: Int?,
        @Parameter(description = "next_cursor of the previous page") @RequestParam(required = false) cursor: String?,
    ): Page<PlaceClaim> = contributions.myClaims(cursor, Limit.of(limit))

    @GetMapping("/places/submissions/pending")
    @Operation(summary = "Admin: pending submissions, oldest first")
    fun pendingSubmissions(
        @Parameter(description = "1 to 200, default 50") @RequestParam(required = false) limit: Int?,
        @Parameter(description = "next_cursor of the previous page") @RequestParam(required = false) cursor: String?,
    ): Page<PlaceSubmission> = contributions.pendingSubmissions(cursor, Limit.of(limit))

    @PostMapping("/places/submissions/{id}/approve")
    @Operation(summary = "Admin: approve a submission, creating the place (409 if it now duplicates one)")
    fun approveSubmission(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: ReviewRequest?,
    ): PlaceSubmission = contributions.reviewSubmission(id, Review.APPROVE, request)

    @PostMapping("/places/submissions/{id}/reject")
    @Operation(summary = "Admin: reject a submission with a note")
    fun rejectSubmission(
        @PathVariable id: UUID,
        @RequestBody request: ReviewRequest,
    ): PlaceSubmission = contributions.reviewSubmission(id, Review.REJECT, request)

    @GetMapping("/places/claims/pending")
    @Operation(summary = "Admin: pending claims, oldest first")
    fun pendingClaims(
        @Parameter(description = "1 to 200, default 50") @RequestParam(required = false) limit: Int?,
        @Parameter(description = "next_cursor of the previous page") @RequestParam(required = false) cursor: String?,
    ): Page<PlaceClaim> = contributions.pendingClaims(cursor, Limit.of(limit))

    @PostMapping("/places/claims/{id}/approve")
    @Operation(summary = "Admin: approve a claim, making the claimant a manager")
    fun approveClaim(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: ReviewRequest?,
    ): PlaceClaim = contributions.reviewClaim(id, Review.APPROVE, request)

    @PostMapping("/places/claims/{id}/reject")
    @Operation(summary = "Admin: reject a claim with a note")
    fun rejectClaim(
        @PathVariable id: UUID,
        @RequestBody request: ReviewRequest,
    ): PlaceClaim = contributions.reviewClaim(id, Review.REJECT, request)
}
