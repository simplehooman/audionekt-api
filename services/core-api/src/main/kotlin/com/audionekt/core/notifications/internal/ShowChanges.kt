package com.audionekt.core.notifications.internal

import com.audionekt.core.EventsConfig
import com.audionekt.core.notifications.api.NotificationKind
import org.slf4j.LoggerFactory
import org.springframework.amqp.AmqpRejectAndDontRequeueException
import org.springframework.amqp.core.Binding
import org.springframework.amqp.core.BindingBuilder
import org.springframework.amqp.core.Declarables
import org.springframework.amqp.core.Message
import org.springframework.amqp.core.QueueBuilder
import org.springframework.amqp.core.TopicExchange
import org.springframework.amqp.rabbit.annotation.RabbitListener
import org.springframework.amqp.rabbit.config.RetryInterceptorBuilder
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory
import org.springframework.amqp.rabbit.connection.ConnectionFactory
import org.springframework.amqp.rabbit.retry.MessageRecoverer
import org.springframework.boot.rabbitmq.autoconfigure.SimpleRabbitListenerContainerFactoryConfigurer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.UUID

/** A `show.updated` or `show.cancelled` event from ingestion, reduced to what notifications need. */
data class ShowChange(
    /** Envelope id; recorded in `processed_events` so a redelivery is ignored. */
    val eventId: UUID,
    /** Show that changed. */
    val showId: UUID,
    /** True for `show.cancelled`. */
    val cancelled: Boolean,
    /** True when the start time changed. */
    val startsAtChanged: Boolean,
) {
    /** The notification savers get: cancellation wins over a reschedule; a status-only update gets none. */
    val kind: NotificationKind?
        get() =
            when {
                cancelled -> NotificationKind.SHOW_CANCELLED
                startsAtChanged -> NotificationKind.SHOW_RESCHEDULED
                else -> null
            }
}

/** A message that doesn't match its `packages/contracts/events` schema. */
class InvalidEventException(
    message: String,
) : RuntimeException(message)

/**
 * Consumes ingestion's show changes (ADR-0005): the `core-api.show-changes` queue, bound to
 * `show.updated` and `show.cancelled` on `audionekt.events`, with a dead-letter queue. A message
 * that fails (schema or otherwise) is retried `audionekt.notifications.show-change-retries` times
 * with backoff, then logged with its event id and dead-lettered, so it never blocks the queue.
 */
@Configuration(proxyBeanMethods = false)
class ShowChanges {
    /** The queue, its dead-letter queue and the bindings, declared on connect. */
    @Bean
    fun showChangesDeclarables(): Declarables {
        val exchange = TopicExchange(EventsConfig.EXCHANGE, true, false)
        val queue =
            QueueBuilder
                .durable(QUEUE)
                .deadLetterExchange("")
                .deadLetterRoutingKey(DEAD_LETTER_QUEUE)
                .build()
        val bindings: List<Binding> = TYPES.map { BindingBuilder.bind(queue).to(exchange).with(it) }
        return Declarables(listOf(QueueBuilder.durable(DEAD_LETTER_QUEUE).build(), queue) + bindings)
    }

    /** Listener container factory with retries, then rejection to the dead-letter queue. */
    @Bean(LISTENER_FACTORY)
    fun showChangesListenerFactory(
        configurer: SimpleRabbitListenerContainerFactoryConfigurer,
        connectionFactory: ConnectionFactory,
        properties: NotificationsProperties,
    ): SimpleRabbitListenerContainerFactory =
        SimpleRabbitListenerContainerFactory().apply {
            configurer.configure(this, connectionFactory)
            setDefaultRequeueRejected(false)
            val backoff = properties.showChangeRetryBackoff.toMillis()
            setAdviceChain(
                RetryInterceptorBuilder
                    .stateless()
                    .maxRetries(properties.showChangeRetries)
                    .backOffOptions(backoff, 2.0, backoff * 10)
                    .recoverer(DeadLetter)
                    .build(),
            )
        }

    /** Logs a message that ran out of retries with its event id, then dead-letters it. */
    private object DeadLetter : MessageRecoverer {
        override fun recover(
            message: Message,
            cause: Throwable,
        ) {
            val reason = (cause.cause ?: cause).message
            log.warn("Dead-lettering show change event {} after retries: {}", eventId(message), reason)
            throw AmqpRejectAndDontRequeueException("event ${eventId(message)} failed: $reason", cause)
        }
    }

    companion object {
        /** Work queue the core API declares and consumes. */
        const val QUEUE = "core-api.show-changes"

        /** Where messages go once their retries are used up. */
        const val DEAD_LETTER_QUEUE = "core-api.show-changes.dlq"

        /** Bean name of the listener container factory. */
        const val LISTENER_FACTORY = "showChangesListenerFactory"

        /** `show.updated`: status (not to cancelled) or start time changed. */
        const val SHOW_UPDATED = "show.updated"

        /** `show.cancelled`: status changed to cancelled. */
        const val SHOW_CANCELLED = "show.cancelled"

        private val TYPES = listOf(SHOW_UPDATED, SHOW_CANCELLED)
        private val STATUSES = setOf("scheduled", "postponed", "rescheduled", "cancelled")
        private val PRODUCERS = setOf("core-api", "ingestion")
        private val SOURCES = setOf("ticketmaster", "user")
        private val UUID_PATTERN = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
        private val json = JsonMapper()
        private val log = LoggerFactory.getLogger(ShowChanges::class.java)

        /** The message's event id for logs: its AMQP message id, else the envelope's `id`. */
        fun eventId(message: Message): String =
            message.messageProperties.messageId
                ?: runCatching { json.readTree(message.body)["id"]?.asString() }.getOrNull()
                ?: "unknown"

        /**
         * Parses a `show.updated` or `show.cancelled` v1 envelope, checking it against its schema in
         * `packages/contracts/events`. Throws [InvalidEventException] when it doesn't match.
         */
        fun parse(body: ByteArray): ShowChange {
            val root =
                try {
                    json.readTree(body)
                } catch (e: Exception) {
                    throw InvalidEventException("not JSON: ${e.message}")
                }
            val errors = mutableListOf<String>()

            fun check(
                ok: Boolean,
                error: () -> String,
            ) {
                if (!ok) errors += error()
            }
            if (!root.isObject) throw InvalidEventException("not a JSON object")
            only(root, "", setOf("id", "type", "version", "occurred_at", "producer", "data"), errors)
            val type = root["type"]?.takeIf { it.isString }?.asString()
            check(type in TYPES) { "type: want show.updated or show.cancelled, got ${root["type"]}" }
            check(isUuid(root["id"])) { "id: want a UUID" }
            check(root["version"]?.let { it.isIntegralNumber && it.asInt() == 1 } == true) { "version: want 1" }
            check(isDateTime(root["occurred_at"])) { "occurred_at: want an RFC 3339 date-time" }
            check(root["producer"]?.takeIf { it.isString }?.asString() in PRODUCERS) { "producer: unknown" }
            val data = root["data"]
            if (data == null || !data.isObject) throw invalid(errors + "data: want an object")
            only(data, "data.", setOf("show_id", "venue_id", "source", "changes"), errors)
            check(isUuid(data["show_id"])) { "data.show_id: want a UUID" }
            check(data.has("venue_id") && (data["venue_id"].isNull || isUuid(data["venue_id"]))) { "data.venue_id: want a UUID or null" }
            check(data["source"]?.takeIf { it.isString }?.asString() in SOURCES) { "data.source: unknown" }
            val changes = data["changes"]
            if (changes == null || !changes.isObject) throw invalid(errors + "data.changes: want an object")
            only(changes, "data.changes.", setOf("status", "starts_at"), errors)
            val status = changes["status"]
            val startsAt = changes["starts_at"]
            if (status != null) {
                change(status, "data.changes.status", errors) { it.isString && it.asString() in STATUSES }
                val to = status["to"]?.takeIf { it.isString }?.asString()
                if (type == SHOW_CANCELLED) {
                    check(to == "cancelled") { "data.changes.status.to: want cancelled" }
                } else {
                    check(to != "cancelled") { "data.changes.status.to: a change to cancelled is show.cancelled" }
                }
            }
            if (startsAt != null) change(startsAt, "data.changes.starts_at", errors) { isDateTime(it) }
            check(type != SHOW_CANCELLED || status != null) { "data.changes.status: required for show.cancelled" }
            check(status != null || startsAt != null) { "data.changes: want at least one change" }
            if (errors.isNotEmpty()) throw invalid(errors)
            return ShowChange(
                eventId = UUID.fromString(root["id"].asString()),
                showId = UUID.fromString(data["show_id"].asString()),
                cancelled = type == SHOW_CANCELLED,
                startsAtChanged = startsAt != null,
            )
        }

        private fun invalid(errors: List<String>) = InvalidEventException(errors.joinToString("; "))

        private fun only(
            node: JsonNode,
            path: String,
            allowed: Set<String>,
            errors: MutableList<String>,
        ) {
            node.propertyNames().filter { it !in allowed }.forEach { errors += "$path$it: unexpected property" }
            (allowed - node.propertyNames().toSet())
                .filter { path.isEmpty() || path == "data." }
                .forEach { errors += "$path$it: required" }
        }

        /** Checks a `{from, to}` change object whose values satisfy [valid]. */
        private fun change(
            node: JsonNode,
            path: String,
            errors: MutableList<String>,
            valid: (JsonNode) -> Boolean,
        ) {
            if (!node.isObject) {
                errors += "$path: want an object"
                return
            }
            node.propertyNames().filter { it != "from" && it != "to" }.forEach { errors += "$path.$it: unexpected property" }
            listOf("from", "to").forEach { key ->
                val value = node[key]
                if (value == null || !valid(value)) errors += "$path.$key: missing or invalid"
            }
        }

        private fun isUuid(node: JsonNode?) = node != null && node.isString && UUID_PATTERN.matches(node.asString())

        private fun isDateTime(node: JsonNode?) =
            node != null &&
                node.isString &&
                try {
                    OffsetDateTime.parse(node.asString())
                    true
                } catch (_: DateTimeParseException) {
                    false
                }
    }
}

/** Turns each show change into notifications for the show's savers (see [ShowChanges]). */
@Component
class ShowChangesConsumer(
    private val notifications: NotificationsService,
) {
    /** Handles one message; any exception is retried, then dead-lettered. */
    @RabbitListener(queues = [ShowChanges.QUEUE], containerFactory = ShowChanges.LISTENER_FACTORY)
    fun on(message: Message) {
        notifications.onShowChange(ShowChanges.parse(message.body))
    }
}
