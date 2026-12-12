package com.audionekt.core.events.api

import com.audionekt.core.users.api.CurrentUser
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Entry point other modules use to talk to the events module.
 * Implementations live in `com.audionekt.core.events.internal` and stay private to the module.
 */
interface EventsApi {
    /**
     * Shows due a reminder at [now]: timed shows starting in the next 24 hours, and TBA shows
     * whose local date is tomorrow in their timezone. Cancelled and postponed shows are left out.
     */
    fun showsDueReminder(now: OffsetDateTime): List<ShowRef>

    /** Id and name of each of [showIds] that exists, in no particular order. */
    fun showRefs(showIds: Collection<UUID>): List<ShowRef>

    /** The subset of [showIds] that [viewer] may see (ADR-0008). */
    fun visibleShowIds(
        viewer: CurrentUser,
        showIds: Collection<UUID>,
    ): Set<UUID>
}

/** A show's id and display name; never its location. */
data class ShowRef(
    /** Show id. */
    val id: UUID,
    /** Show name. */
    val name: String,
)
