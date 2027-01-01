package com.audionekt.core.events.internal

import com.audionekt.core.FeatureFlags
import com.audionekt.core.Flag
import com.audionekt.core.FlagUser
import com.audionekt.core.social.api.SavedItemType
import com.audionekt.core.social.api.SavedItemVisibility
import com.audionekt.core.social.api.SocialApi
import com.audionekt.core.users.api.CurrentUser
import com.audionekt.core.users.api.UsersApi
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Who is reading shows, and what decides which user-created shows they see and at what
 * precision (ADR-0008).
 */
data class Viewer(
    /** Signed-in user, or null when anonymous. */
    val userId: UUID?,
    /** Whether `diy-shows` is on for them; when off they see no unverified user-created shows. */
    val diyShows: Boolean,
    /** Their friends. */
    val friends: Set<UUID> = emptySet(),
    /** Everyone they blocked or who blocked them. */
    val blocked: Set<UUID> = emptySet(),
    /** Whether `venue-shows` is on for them; when off they see no verified venue shows. */
    val venueShows: Boolean = false,
) {
    /**
     * SQL for this viewer over `shows s LEFT JOIN venues v`, with named parameters added to
     * [params] with a `viewer_` prefix.
     */
    fun sql(params: MutableMap<String, Any>): ViewerSql {
        if (!diyShows) {
            val visible = if (venueShows) "(s.source <> 'user' OR s.is_verified_venue_show)" else "s.source <> 'user'"
            return ViewerSql(visible = visible, point = "v.location", exact = "true")
        }
        var host = "false"
        var friend = "false"
        var notBlocked = "true"
        if (userId != null) {
            params["viewer_id"] = userId
            host = "s.host_user_id = :viewer_id"
        }
        if (friends.isNotEmpty()) {
            params["viewer_friends"] = friends
            friend = "s.host_user_id IN (:viewer_friends)"
        }
        if (blocked.isNotEmpty()) {
            params["viewer_blocked"] = blocked
            notBlocked = "s.host_user_id NOT IN (:viewer_blocked)"
        }
        val reveal = "($host OR s.reveal_exact_to = 'everyone' OR (s.reveal_exact_to = 'friends' AND $friend))"
        val exact = "(s.location_exact IS NULL OR $reveal)"
        val diyVisible = "(NOT s.is_verified_venue_show AND ($host OR ($notBlocked AND (s.visibility = 'public' OR $friend))))"
        val visible =
            if (venueShows) {
                "(s.source <> 'user' OR s.is_verified_venue_show OR $diyVisible)"
            } else {
                "(s.source <> 'user' OR $diyVisible)"
            }
        return ViewerSql(
            visible = visible,
            point = "(CASE WHEN s.location_exact IS NULL THEN v.location WHEN $reveal THEN s.location_exact ELSE s.location_public END)",
            exact = exact,
        )
    }
}

/** SQL fragments for one [Viewer]. */
data class ViewerSql(
    /** Condition: the viewer may see the show at all. */
    val visible: String,
    /** The point the viewer may see: the venue's, the exact one, or the public one. Filter and sort on this only. */
    val point: String,
    /** Condition: [point] is exact (a venue, or a private location revealed to the viewer). */
    val exact: String,
)

@Component
class Viewers(
    private val users: UsersApi,
    private val flags: FeatureFlags,
    private val social: SocialApi,
) {
    fun current(): Viewer =
        users.currentUser()?.let(::of) ?: Viewer(
            userId = null,
            diyShows = flags.isEnabled(Flag.DIY_SHOWS, null),
            venueShows = flags.isEnabled(Flag.VENUE_SHOWS, null),
        )

    fun of(user: CurrentUser): Viewer {
        val flagUser = FlagUser(user.id, user.isAdmin)
        val diy = flags.isEnabled(Flag.DIY_SHOWS, flagUser)
        val venue = flags.isEnabled(Flag.VENUE_SHOWS, flagUser)
        if (!diy) return Viewer(userId = user.id, diyShows = false, venueShows = venue)
        return Viewer(user.id, true, social.friendIds(user.id), social.blockedEitherWay(user.id), venueShows = venue)
    }
}

/** Saved shows and venues stay in a user's list only while they exist and the user may see them. */
@Component
class SavedEventsVisibility(
    private val viewers: Viewers,
    private val repository: EventsRepository,
) : SavedItemVisibility {
    override val types = setOf(SavedItemType.SHOW, SavedItemType.VENUE)

    override fun visible(
        viewer: CurrentUser,
        type: SavedItemType,
        ids: Collection<UUID>,
    ): Set<UUID> =
        when {
            ids.isEmpty() -> emptySet()
            type == SavedItemType.SHOW -> repository.visibleShowIds(viewers.of(viewer), ids)
            type == SavedItemType.VENUE -> repository.existingVenueIds(ids)
            else -> emptySet()
        }
}
