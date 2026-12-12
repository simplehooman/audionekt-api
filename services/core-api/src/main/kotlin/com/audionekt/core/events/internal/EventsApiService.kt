package com.audionekt.core.events.internal

import com.audionekt.core.events.api.EventsApi
import com.audionekt.core.events.api.ShowRef
import com.audionekt.core.users.api.CurrentUser
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Internal implementation of [EventsApi]. */
@Service
class EventsApiService(
    private val jdbc: JdbcClient,
    private val viewers: Viewers,
    private val repository: EventsRepository,
) : EventsApi {
    override fun showsDueReminder(now: OffsetDateTime): List<ShowRef> {
        val utc = now.withOffsetSameInstant(ZoneOffset.UTC)
        return jdbc
            .sql(
                """
                SELECT id, name FROM shows
                WHERE status NOT IN ('cancelled', 'postponed')
                  AND ((NOT time_tba AND starts_at > :now AND starts_at <= :until)
                    OR (time_tba AND local_date BETWEEN :min_date AND :max_date
                        AND local_date = (CAST(:now AS timestamptz) AT TIME ZONE timezone)::date + 1))
                ORDER BY starts_at, id
                """,
            ).param("now", utc)
            .param("until", utc.plusHours(24))
            // Every timezone is within a day of UTC, so this bounds the TBA scan.
            .param("min_date", utc.toLocalDate())
            .param("max_date", utc.toLocalDate().plusDays(2))
            .query { rs, _ -> ShowRef(rs.getObject("id", UUID::class.java), rs.getString("name")) }
            .list()
    }

    override fun showRefs(showIds: Collection<UUID>): List<ShowRef> =
        if (showIds.isEmpty()) {
            emptyList()
        } else {
            jdbc
                .sql("SELECT id, name FROM shows WHERE id IN (:ids)")
                .param("ids", showIds)
                .query { rs, _ -> ShowRef(rs.getObject("id", UUID::class.java), rs.getString("name")) }
                .list()
        }

    override fun visibleShowIds(
        viewer: CurrentUser,
        showIds: Collection<UUID>,
    ): Set<UUID> = if (showIds.isEmpty()) emptySet() else repository.visibleShowIds(viewers.of(viewer), showIds)
}
