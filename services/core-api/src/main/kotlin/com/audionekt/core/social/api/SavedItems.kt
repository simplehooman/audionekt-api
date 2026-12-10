package com.audionekt.core.social.api

import com.audionekt.core.users.api.CurrentUser
import java.util.UUID

/** What a user can save to their watchlist (`saved_items.item_type`). */
enum class SavedItemType(
    /** API and database value. */
    val value: String,
) {
    SHOW("show"),
    VENUE("venue"),
    PLACE("place"),
    ;

    companion object {
        fun of(value: String): SavedItemType? = entries.firstOrNull { it.value == value }
    }
}

/**
 * Which shows or venues a user may see, so saved items stay visible only while the item is. The
 * events module implements it; it depends on social, so social can't call `events.api`.
 */
interface SavedItemVisibility {
    /** The types this checks. */
    val types: Set<SavedItemType>

    /** The subset of [ids] of [type] that exist and [viewer] may see. */
    fun visible(
        viewer: CurrentUser,
        type: SavedItemType,
        ids: Collection<UUID>,
    ): Set<UUID>
}
