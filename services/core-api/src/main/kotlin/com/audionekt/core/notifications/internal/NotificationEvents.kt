package com.audionekt.core.notifications.internal

import com.audionekt.core.EventEnvelope
import com.audionekt.core.EventsConfig
import com.audionekt.core.notifications.api.NotificationCreated
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.modulith.events.EventExternalizationConfiguration
import org.springframework.modulith.events.RoutingTarget

/**
 * Sends [NotificationCreated] to RabbitMQ as `notification.created` (see `EventsConfig`). This is
 * the app's only `EventExternalizationConfiguration`; another module's events get added here.
 */
@Configuration(proxyBeanMethods = false)
class NotificationEvents {
    /** Selects [NotificationCreated], maps it to its envelope and routes it by type. */
    @Bean
    fun eventExternalization(): EventExternalizationConfiguration =
        EventExternalizationConfiguration
            .externalizing()
            .selectByType(NotificationCreated::class.java)
            .mapping(NotificationCreated::class.java) { envelope(it) }
            .route(NotificationCreated::class.java) {
                RoutingTarget.forTarget(EventsConfig.EXCHANGE).andKey(NOTIFICATION_CREATED)
            }.build()

    companion object {
        /** Type and routing key of [NotificationCreated]. */
        const val NOTIFICATION_CREATED = "notification.created"

        /** [event] as a `notification.created` v1 envelope. Absent summary fields are left out. */
        fun envelope(event: NotificationCreated): EventEnvelope =
            EventEnvelope(
                id = EventsConfig.eventId(NOTIFICATION_CREATED, event.notificationId),
                type = NOTIFICATION_CREATED,
                version = 1,
                occurredAt = event.createdAt,
                producer = EventsConfig.PRODUCER,
                data =
                    mapOf(
                        "notification_id" to event.notificationId,
                        "user_id" to event.userId,
                        "kind" to event.kind.value,
                        "created_at" to event.createdAt,
                        "summary" to
                            listOfNotNull(
                                event.summary.actorId?.let { "actor_id" to it },
                                event.summary.actorHandle?.let { "actor_handle" to it },
                                event.summary.showId?.let { "show_id" to it },
                                event.summary.showName?.let { "show_name" to it },
                            ).toMap(),
                    ),
            )
    }
}
