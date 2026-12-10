package com.audionekt.core.users.internal

import com.audionekt.core.users.api.UserLink
import com.audionekt.core.users.api.UserVisibility
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.ArraySchema
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.web.ErrorResponseException
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.Optional
import java.util.UUID

/**
 * A user's public profile. Never carries identities, connections, admin status or email;
 * bands and solo artists are users too (ADR-0000).
 */
data class PublicProfile(
    /** Stable user UUID. */
    val id: UUID,
    /** Case-insensitively unique public handle. */
    val handle: String,
    /** User-chosen display name shown in the UI. */
    val displayName: String,
    /** Optional short bio written by the user. */
    val bio: String?,
    /** Optional URL to the user's avatar image. */
    val avatarUrl: String?,
    /** Lowercase music genres associated with the user. */
    val genres: List<String>,
    /** Music-scene roles from the fixed role list. */
    val roles: List<String>,
    /** External links shown on the user's profile. */
    val links: List<UserLink>,
    /** Optional metro UUID representing the user's home scene. */
    val homeMetroId: UUID?,
)

/** Public profiles returned by the batch lookup, in request order. */
data class PublicProfileList(
    /** Profiles for the known requested ids. */
    val items: List<PublicProfile>,
)

/**
 * Body of `PATCH /me`. An absent or null field is left unchanged, except `bio` and
 * `home_metro_id`, where an explicit null clears the value.
 */
data class UpdateProfileRequest(
    /** New handle: 3–30 of `[a-z0-9_]`, not reserved, unique case-insensitively. Frees the old one. */
    val handle: String? = null,
    /** New display name, 1–50 characters. */
    val displayName: String? = null,
    /** New bio, at most 500 characters; null or blank clears it. */
    @field:Schema(implementation = String::class, nullable = true, maxLength = ProfileRules.BIO_MAX)
    val bio: Optional<String>? = null,
    /** Replaces the genres: at most 10, lowercased; suggested values plus free text. */
    val genres: List<String>? = null,
    /** Replaces the roles; each must be from the fixed role list. */
    @field:ArraySchema(
        schema =
            Schema(
                allowableValues = [
                    "band", "composer", "dj", "engineer", "instrumentalist", "producer", "promoter", "rapper",
                    "songwriter", "vocalist",
                ],
            ),
    )
    val roles: List<String>? = null,
    /** Replaces the links: at most 8, each `https` with a label. */
    val links: List<UserLink>? = null,
    /** New home metro id, which must exist; null clears it. */
    @field:Schema(implementation = UUID::class, nullable = true)
    val homeMetroId: Optional<UUID>? = null,
)

@RestController
@Tag(name = "users")
class ProfileController(
    private val users: UsersService,
    private val repository: UsersRepository,
    private val visibility: ObjectProvider<UserVisibility>,
) {
    @GetMapping("/users/{id}")
    @Operation(summary = "A user's public profile")
    fun get(
        @PathVariable id: UUID,
    ): PublicProfile =
        repository.findById(id)?.takeIf { visible(listOf(it)).isNotEmpty() }?.toPublicProfile() ?: throw notFound("no user $id")

    @GetMapping("/users/by-handle/{handle}")
    @Operation(summary = "A user's public profile by handle, case-insensitively")
    fun byHandle(
        @PathVariable handle: String,
    ): PublicProfile =
        repository.findByHandle(handle)?.takeIf { visible(listOf(it)).isNotEmpty() }?.toPublicProfile()
            ?: throw notFound("no user '$handle'")

    @GetMapping("/users")
    @Operation(summary = "Public profiles for up to 200 ids, in request order, skipping unknown ids")
    fun batch(
        @Parameter(description = "Comma-separated user ids, at most 200")
        @RequestParam ids: List<String>,
    ): PublicProfileList = PublicProfileList(visible(repository.findByIds(parseIds(ids))).map { it.toPublicProfile() })

    @PatchMapping("/me")
    @Operation(summary = "Edit the signed-in user's profile")
    fun update(
        @RequestBody body: UpdateProfileRequest,
    ): MeResponse = users.meResponse(users.updateProfile(body))

    /** [records] minus anyone hidden from the signed-in viewer (e.g. users who blocked them). */
    private fun visible(records: List<UserRecord>): List<UserRecord> {
        val viewer = users.currentUser()?.id ?: return records
        val ids = records.map { it.id }.filter { it != viewer }
        if (ids.isEmpty()) return records
        val hidden = visibility.orderedStream().toList().flatMapTo(HashSet()) { it.hiddenFrom(viewer, ids) }
        return records.filter { it.id !in hidden }
    }

    private fun parseIds(values: List<String>): List<UUID> {
        val raw = values.flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
        if (raw.isEmpty()) throw InvalidFieldException("ids", "ids needs at least one id")
        if (raw.size > MAX_IDS) throw InvalidFieldException("ids", "ids takes at most $MAX_IDS ids")
        return raw
            .map { value ->
                runCatching { UUID.fromString(value) }.getOrNull()?.takeIf { it.toString() == value.lowercase() }
                    ?: throw InvalidFieldException("ids", "'$value' is not a UUID")
            }.distinct()
    }

    private fun notFound(detail: String) =
        ErrorResponseException(HttpStatus.NOT_FOUND, ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, detail), null)

    private fun UserRecord.toPublicProfile() =
        PublicProfile(
            id = id,
            handle = handle,
            displayName = displayName,
            bio = bio,
            avatarUrl = avatarUrl,
            genres = genres,
            roles = roles,
            links = links,
            homeMetroId = homeMetroId,
        )

    companion object {
        const val MAX_IDS = 200
    }
}
