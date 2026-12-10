package com.audionekt.core.events.internal

import com.audionekt.core.FeatureFlags
import com.audionekt.core.Flag
import com.audionekt.core.FlagUser
import com.audionekt.core.social.api.SocialApi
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
    /** Whether `diy-shows` is on for them; when off they see no user-created shows. */
    val diyShows: Boolean,
    /** Their friends. */
    val friends: Set<UUID> = emptySet(),
    /** Everyone they blocked or who blocked them. */
    val blocked: Set<UUID> = emptySet(),
) {
    /**
     * SQL for this viewer over `shows s LEFT JOIN venues v`, with named parameters added to
     * [params] with a `viewer_` prefix.
     */
    fun sql(params: MutableMap<String, Any>): ViewerSql {
        if (!diyShows) return ViewerSql(visible = "s.source <> 'user'", point = "v.location", exact = "true")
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
        return ViewerSql(
            visible = "(s.source <> 'user' OR $host OR ($notBlocked AND (s.visibility = 'public' OR $friend)))",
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
    fun current(): Viewer {
        val user = users.currentUser()
        val diyShows = flags.isEnabled(Flag.DIY_SHOWS, user?.let { FlagUser(it.id, it.isAdmin) })
        if (user == null || !diyShows) return Viewer(user?.id, diyShows)
        return Viewer(user.id, true, social.friendIds(user.id), social.blockedEitherWay(user.id))
    }
}
