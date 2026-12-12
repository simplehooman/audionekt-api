package com.audionekt.core

import org.springframework.amqp.core.TopicExchange
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.modulith.events.CompletedEventPublications
import org.springframework.modulith.events.IncompleteEventPublications
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The envelope every event on the `audionekt.events` exchange is wrapped in
 * (`packages/contracts/events/envelope.v1.json`, ADR-0005).
 */
data class EventEnvelope(
    /** Unique event id; consumers record it to ignore redeliveries. Stable across resends. */
    val id: UUID,
    /** Event type, e.g. `notification.created`; also the routing key. */
    val type: String,
    /** Schema version of [data] for [type]. */
    val version: Int,
    /** When the change happened. */
    val occurredAt: OffsetDateTime,
    /** Service that published the event; always `core-api` here. */
    val producer: String,
    /** Event-specific payload, as defined by `<type>.v<version>.json`. */
    val data: Map<String, Any>,
)

/** Outbox configuration bound from `audionekt.events.*`. */
@ConfigurationProperties("audionekt.events")
data class EventsProperties(
    /** How often unsent publications are resubmitted; only those at least this old are. */
    val resubmitInterval: Duration = Duration.ofMinutes(1),
    /** How long sent publications are kept before they're deleted. */
    val retention: Duration = Duration.ofDays(7),
)

/**
 * Sends domain events to RabbitMQ through Spring Modulith's JDBC event publication registry (the
 * transactional outbox, ADR-0005): a publication row is written in the publishing transaction and
 * the event is sent only after it commits. Which events are sent, and their envelopes, is the
 * `EventExternalizationConfiguration` bean of the module that owns them (`notifications`).
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@EnableConfigurationProperties(EventsProperties::class)
class EventsConfig {
    /** The topic exchange every event goes to, declared on connect. */
    @Bean
    fun eventsExchange(): TopicExchange = TopicExchange(EXCHANGE, true, false)

    companion object {
        /** Exchange for every event (ADR-0005). */
        const val EXCHANGE = "audionekt.events"

        /** Producer of every event sent from here. */
        const val PRODUCER = "core-api"

        /** The same id for every send of one event, so a resend after a failure is deduplicated. */
        fun eventId(
            type: String,
            subject: UUID,
        ): UUID = UUID.nameUUIDFromBytes("$type:$subject".toByteArray())
    }
}

/** Resubmits publications that couldn't be sent (e.g. broker down) and deletes old sent ones. */
@Component
class EventsOutboxJobs(
    private val incomplete: IncompleteEventPublications,
    private val completed: CompletedEventPublications,
    private val properties: EventsProperties,
) {
    /** Resends publications still unsent after `audionekt.events.resubmit-interval`. */
    @Scheduled(
        fixedDelayString = "\${audionekt.events.resubmit-interval:PT1M}",
        initialDelayString = "\${audionekt.events.resubmit-interval:PT1M}",
    )
    fun resubmit() {
        incomplete.resubmitIncompletePublicationsOlderThan(properties.resubmitInterval)
    }

    /** Deletes sent publications older than `audionekt.events.retention`. */
    @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT1H")
    fun cleanUp() {
        completed.deletePublicationsOlderThan(properties.retention)
    }
}
