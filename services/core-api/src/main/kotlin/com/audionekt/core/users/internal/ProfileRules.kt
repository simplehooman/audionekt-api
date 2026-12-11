package com.audionekt.core.users.internal

import com.audionekt.core.users.api.UserLink
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.web.ErrorResponseException
import java.net.URI

/** A 400 rendered as application/problem+json, naming the offending request field. */
class InvalidFieldException(
    val field: String,
    detail: String,
) : ErrorResponseException(
        HttpStatus.BAD_REQUEST,
        ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, detail).apply {
            title = "Invalid field"
            setProperty("field", field)
        },
        null,
    )

/** Validation and normalization rules for profile edits (`PATCH /me`). */
object ProfileRules {
    const val HANDLE_MIN = 3
    const val HANDLE_MAX = 30
    const val DISPLAY_NAME_MAX = 50
    const val BIO_MAX = 500
    const val GENRES_MAX = 10
    const val GENRE_MAX_LENGTH = 30
    const val LINKS_MAX = 8
    const val LINK_LABEL_MAX = 40
    const val LINK_URL_MAX = 2048

    private val HANDLE_PATTERN = Regex("^[a-z0-9_]+$")
    private val WHITESPACE = Regex("\\s+")
    private val NON_HANDLE_CHARS = Regex("[^a-z0-9_]+")

    /** Handles that would collide with routes, staff or system names. */
    val RESERVED_HANDLES =
        setOf(
            "about",
            "admin",
            "administrator",
            "api",
            "audionekt",
            "auth",
            "edit",
            "explore",
            "help",
            "login",
            "logout",
            "map",
            "me",
            "metros",
            "mod",
            "moderator",
            "new",
            "null",
            "places",
            "root",
            "search",
            "settings",
            "shows",
            "signin",
            "signup",
            "staff",
            "support",
            "system",
            "undefined",
            "user",
            "users",
            "venues",
            "www",
        )

    /** Suggested genres clients offer as choices; any other lowercase free text is also accepted. */
    val KNOWN_GENRES =
        listOf(
            "alternative",
            "ambient",
            "americana",
            "blues",
            "classical",
            "country",
            "drum and bass",
            "dubstep",
            "electronic",
            "emo",
            "experimental",
            "folk",
            "funk",
            "gospel",
            "hardcore",
            "hip hop",
            "house",
            "indie",
            "jazz",
            "latin",
            "metal",
            "noise",
            "pop",
            "post-punk",
            "punk",
            "r&b",
            "reggae",
            "rock",
            "shoegaze",
            "soul",
            "techno",
        )

    /** The fixed set of roles a user can list on their profile. */
    val ROLES =
        listOf(
            "band",
            "composer",
            "dj",
            "engineer",
            "instrumentalist",
            "producer",
            "promoter",
            "rapper",
            "songwriter",
            "vocalist",
        )

    fun handle(value: String): String {
        val handle = value.trim()
        if (handle.length !in HANDLE_MIN..HANDLE_MAX) {
            throw InvalidFieldException("handle", "handle must be $HANDLE_MIN to $HANDLE_MAX characters")
        }
        if (!HANDLE_PATTERN.matches(handle)) {
            throw InvalidFieldException("handle", "handle may only contain lowercase letters, digits and underscores")
        }
        if (handle in RESERVED_HANDLES) throw InvalidFieldException("handle", "handle '$handle' is reserved")
        return handle
    }

    /**
     * Valid handles derived from a provider username, in order of preference: the sanitized name,
     * then the same with `2`, `3`, ... appended (trimmed to fit). Callers take the first free one.
     */
    fun handleCandidates(providerUsername: String): Sequence<String> {
        val sanitized =
            providerUsername
                .lowercase()
                .replace(NON_HANDLE_CHARS, "_")
                .trim('_')
                .take(HANDLE_MAX)
        val base = if (sanitized.length < HANDLE_MIN) "${sanitized}_user".trimStart('_') else sanitized
        return sequenceOf(base)
            .plus(generateSequence(2) { it + 1 }.map { n -> "$n".let { base.take(HANDLE_MAX - it.length) + it } })
            .filter { it !in RESERVED_HANDLES }
    }

    /** A provider display name trimmed to [DISPLAY_NAME_MAX], or [fallback] when blank. */
    fun displayNameFrom(
        providerName: String?,
        fallback: String,
    ): String {
        val name = providerName?.trim()?.replace(WHITESPACE, " ").orEmpty()
        if (name.isEmpty()) return fallback
        return if (name.codePointCount(0, name.length) > DISPLAY_NAME_MAX) {
            name.substring(0, name.offsetByCodePoints(0, DISPLAY_NAME_MAX)).trim()
        } else {
            name
        }
    }

    fun displayName(value: String): String {
        val name = value.trim()
        if (name.isEmpty()) throw InvalidFieldException("display_name", "display_name must not be blank")
        if (name.codePointCount(0, name.length) > DISPLAY_NAME_MAX) {
            throw InvalidFieldException("display_name", "display_name must be at most $DISPLAY_NAME_MAX characters")
        }
        return name
    }

    /** Blank clears the bio. */
    fun bio(value: String?): String? {
        val bio = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (bio.codePointCount(0, bio.length) > BIO_MAX) {
            throw InvalidFieldException("bio", "bio must be at most $BIO_MAX characters")
        }
        return bio
    }

    /** Lowercases, collapses whitespace and drops duplicates. */
    fun genres(values: List<String>): List<String> {
        val genres =
            values
                .map { it.trim().replace(WHITESPACE, " ").lowercase() }
                .onEach {
                    if (it.isEmpty()) throw InvalidFieldException("genres", "genres must not contain blank entries")
                    if (it.length > GENRE_MAX_LENGTH) {
                        throw InvalidFieldException("genres", "each genre must be at most $GENRE_MAX_LENGTH characters")
                    }
                }.distinct()
        if (genres.size > GENRES_MAX) throw InvalidFieldException("genres", "at most $GENRES_MAX genres")
        return genres
    }

    fun roles(values: List<String>): List<String> {
        val roles = values.map { it.trim().lowercase() }.distinct()
        roles.firstOrNull { it !in ROLES }?.let {
            throw InvalidFieldException("roles", "unknown role '$it'; use one of ${ROLES.joinToString()}")
        }
        return roles
    }

    fun links(values: List<UserLink>): List<UserLink> {
        if (values.size > LINKS_MAX) throw InvalidFieldException("links", "at most $LINKS_MAX links")
        return values.map { link ->
            val label = link.label.trim()
            if (label.isEmpty()) throw InvalidFieldException("links", "every link needs a label")
            if (label.length > LINK_LABEL_MAX) {
                throw InvalidFieldException("links", "link labels must be at most $LINK_LABEL_MAX characters")
            }
            val url = link.url.trim()
            if (url.length > LINK_URL_MAX) throw InvalidFieldException("links", "link urls must be at most $LINK_URL_MAX characters")
            val uri = runCatching { URI(url) }.getOrNull()
            if (uri == null || !uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrEmpty()) {
                throw InvalidFieldException("links", "link '$label' must be an https URL")
            }
            UserLink(label = label, url = url)
        }
    }
}
