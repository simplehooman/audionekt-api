package com.audionekt.core.social.internal

import com.audionekt.core.places.api.Cursor
import com.audionekt.core.places.api.Ids
import com.audionekt.core.places.api.InvalidParameterException
import com.audionekt.core.places.api.Limit
import com.audionekt.core.places.api.Page
import com.audionekt.core.places.api.PlacesApi
import com.audionekt.core.social.api.SavedItemType
import com.audionekt.core.social.api.SavedItemVisibility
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
import org.springframework.web.ErrorResponseException
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.UUID

/** One watchlist entry: what was saved and when. The BFF fills in the item's details. */
data class SavedItem(
    /** `show`, `venue` or `place`. */
    @field:Schema(allowableValues = ["show", "venue", "place"])
    val type: String,
    /** The show, venue or place id. */
    val id: UUID,
    /** When it was saved. */
    val savedAt: OffsetDateTime,
)

@Repository
class SavedItemsRepository(
    private val jdbc: JdbcClient,
) {
    fun save(
        userId: UUID,
        type: SavedItemType,
        id: UUID,
    ) {
        jdbc
            .sql("INSERT INTO saved_items (user_id, item_type, item_id) VALUES (:user, :type, :id) ON CONFLICT DO NOTHING")
            .param("user", userId)
            .param("type", type.value)
            .param("id", id)
            .update()
    }

    fun delete(
        userId: UUID,
        type: SavedItemType,
        id: UUID,
    ) {
        jdbc
            .sql("DELETE FROM saved_items WHERE user_id = :user AND item_type = :type AND item_id = :id")
            .param("user", userId)
            .param("type", type.value)
            .param("id", id)
            .update()
    }

    /** Users who saved each of [ids], keyed by item id. */
    fun savers(
        type: SavedItemType,
        ids: Collection<UUID>,
    ): Map<UUID, Set<UUID>> =
        jdbc
            .sql("SELECT item_id, user_id FROM saved_items WHERE item_type = :type AND item_id IN (:ids)")
            .param("type", type.value)
            .param("ids", ids)
            .query { rs, _ -> rs.getObject("item_id", UUID::class.java) to rs.getObject("user_id", UUID::class.java) }
            .list()
            .groupBy({ it.first }, { it.second })
            .mapValues { it.value.toSet() }

    /** [userId]'s saved items among [ids] (of [type], when given), newest first. */
    fun among(
        userId: UUID,
        type: SavedItemType?,
        ids: Collection<UUID>,
    ): List<SavedItem> =
        jdbc
            .sql(
                "SELECT item_type, item_id, created_at FROM saved_items WHERE user_id = :user AND item_id IN (:ids) " +
                    (if (type == null) "" else "AND item_type = :type ") +
                    "ORDER BY created_at DESC, item_id DESC",
            ).param("user", userId)
            .param("ids", ids)
            .apply { type?.let { param("type", it.value) } }
            .query { rs, _ ->
                SavedItem(
                    rs.getString("item_type"),
                    rs.getObject("item_id", UUID::class.java),
                    rs.getObject("created_at", OffsetDateTime::class.java),
                )
            }.list()

    /** Up to [limit] + 1 rows, newest first, after [after] (`created_at`, `item_id`). */
    fun list(
        userId: UUID,
        type: SavedItemType?,
        after: Pair<OffsetDateTime, UUID>?,
        limit: Int,
    ): List<SavedItem> {
        val params = mutableMapOf<String, Any>("user" to userId, "limit" to limit + 1)
        val where = mutableListOf("user_id = :user")
        type?.let {
            where += "item_type = :type"
            params["type"] = it.value
        }
        after?.let {
            where += "(created_at, item_id) < (:after_at, :after_id)"
            params["after_at"] = it.first
            params["after_id"] = it.second
        }
        return jdbc
            .sql(
                "SELECT item_type, item_id, created_at FROM saved_items WHERE ${where.joinToString(" AND ")} " +
                    "ORDER BY created_at DESC, item_id DESC LIMIT :limit",
            ).params(params)
            .query { rs, _ ->
                SavedItem(
                    rs.getString("item_type"),
                    rs.getObject("item_id", UUID::class.java),
                    rs.getObject("created_at", OffsetDateTime::class.java),
                )
            }.list()
    }
}

@Service
class SavedItemsService(
    private val users: UsersApi,
    private val repository: SavedItemsRepository,
    private val places: PlacesApi,
    private val visibility: List<SavedItemVisibility>,
) {
    /** Saves [id]; 404 unless it exists and the user may see it. Saving twice is a no-op. */
    fun save(
        type: String,
        id: UUID,
    ) {
        val user = users.requireCurrentUser()
        val itemType = type(type)
        if (id !in visible(user, itemType, listOf(id))) {
            throw ErrorResponseException(HttpStatus.NOT_FOUND, ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "no $type $id"), null)
        }
        repository.save(user.id, itemType, id)
    }

    fun unsave(
        type: String,
        id: UUID,
    ) = repository.delete(users.requireCurrentUser().id, type(type), id)

    /**
     * Newest first. Items that no longer exist or that the user may no longer see are left out
     * (but stay saved), so a page can hold fewer than [limit] items; follow `next_cursor`.
     */
    fun list(
        type: String?,
        cursor: String?,
        limit: Int,
    ): Page<SavedItem> {
        val user = users.requireCurrentUser()
        val itemType = type?.let { type(it, "type") }
        val after =
            Cursor.decode(cursor, "saved_at")?.let {
                val at =
                    try {
                        OffsetDateTime.parse(it.key)
                    } catch (_: DateTimeParseException) {
                        throw InvalidParameterException("cursor", "invalid cursor")
                    }
                at to it.id
            }
        val rows = repository.list(user.id, itemType, after, limit)
        return visibleOnly(user, Cursor.page(rows, limit) { Cursor("saved_at", it.savedAt.toString(), it.id) })
    }

    /** Which of [ids] the user saved (and may still see), newest first, on one page. */
    fun among(
        type: String?,
        ids: List<UUID>,
    ): Page<SavedItem> {
        val user = users.requireCurrentUser()
        val itemType = type?.let { type(it, "type") }
        return visibleOnly(user, Page(repository.among(user.id, itemType, ids), null))
    }

    private fun visibleOnly(
        user: CurrentUser,
        page: Page<SavedItem>,
    ): Page<SavedItem> {
        val visibleIds =
            page.items
                .groupBy { SavedItemType.of(it.type)!! }
                .flatMap { (t, items) -> visible(user, t, items.map { it.id }).map { t.value to it } }
                .toSet()
        return page.copy(items = page.items.filter { (it.type to it.id) in visibleIds })
    }

    private fun visible(
        user: CurrentUser,
        type: SavedItemType,
        ids: Collection<UUID>,
    ): Set<UUID> =
        when (type) {
            SavedItemType.PLACE -> places.existingPlaceIds(ids)
            else -> visibility.filter { type in it.types }.flatMapTo(HashSet()) { it.visible(user, type, ids) }
        }

    private fun type(
        value: String,
        parameter: String = "type",
    ): SavedItemType =
        SavedItemType.of(value)
            ?: throw InvalidParameterException(
                parameter,
                "unknown type '$value'; use one of ${SavedItemType.entries.joinToString { it.value }}",
            )
}

@RestController
@Tag(name = "social")
class SavedItemsController(
    private val saved: SavedItemsService,
) {
    @PutMapping("/me/saved/{type}/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Save a show, venue or place (idempotent); 404 unless it exists and you may see it")
    fun save(
        @Parameter(schema = Schema(allowableValues = ["show", "venue", "place"])) @PathVariable type: String,
        @PathVariable id: UUID,
    ) = saved.save(type, id)

    @DeleteMapping("/me/saved/{type}/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Unsave an item (idempotent)")
    fun unsave(
        @Parameter(schema = Schema(allowableValues = ["show", "venue", "place"])) @PathVariable type: String,
        @PathVariable id: UUID,
    ) = saved.unsave(type, id)

    @GetMapping("/me/saved")
    @Operation(
        summary = "My saved items, newest first: types and ids only",
        description =
            "Items that no longer exist or that you may no longer see (e.g. a friends-only show after unfriending) " +
                "are left out, so a page can hold fewer than limit items; follow next_cursor.",
    )
    fun list(
        @Parameter(schema = Schema(allowableValues = ["show", "venue", "place"]))
        @RequestParam(required = false) type: String?,
        @Parameter(description = "1 to 200, default 50") @RequestParam(required = false) limit: Int?,
        @Parameter(description = "next_cursor of the previous page") @RequestParam(required = false) cursor: String?,
        @Parameter(
            description =
                "Comma-separated item ids, at most 200: returns which of them you saved (of type, when given), on one page. " +
                    "Can't be combined with limit or cursor",
        )
        @RequestParam(required = false) ids: List<String>?,
    ): Page<SavedItem> {
        Ids.parse(ids, "ids")?.let {
            Ids.alone("ids", mapOf("limit" to limit, "cursor" to cursor))
            return saved.among(type, it)
        }
        return saved.list(type, cursor, Limit.of(limit))
    }
}
