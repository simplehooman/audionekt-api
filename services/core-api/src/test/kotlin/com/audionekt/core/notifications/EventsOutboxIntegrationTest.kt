package com.audionekt.core.notifications

import com.audionekt.core.EventSchemas
import com.audionekt.core.EventsConfig
import com.audionekt.core.EventsOutboxJobs
import com.audionekt.core.IntegrationTest
import com.audionekt.core.notifications.api.NotificationCreated
import com.audionekt.core.notifications.api.NotificationKind
import com.audionekt.core.notifications.api.NotificationSummary
import com.audionekt.core.notifications.internal.NotificationEvents
import com.audionekt.core.notifications.internal.Notifier
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.amqp.core.AmqpAdmin
import org.springframework.amqp.core.Binding
import org.springframework.amqp.core.Queue
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EventsOutboxIntegrationTest : IntegrationTest() {
    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var notifier: Notifier

    @Autowired
    lateinit var rabbit: RabbitTemplate

    @Autowired
    lateinit var admin: AmqpAdmin

    @Autowired
    lateinit var transactions: TransactionTemplate

    @Autowired
    lateinit var jobs: EventsOutboxJobs

    private val json = JsonMapper()
    private lateinit var queue: String

    @BeforeEach
    fun setUp() {
        jdbc.sql("DELETE FROM spring_session").update()
        jdbc.sql("DELETE FROM users").update()
        queue = "events-outbox-test-${UUID.randomUUID()}"
        admin.declareQueue(Queue(queue, true, false, false))
        admin.declareBinding(
            Binding(queue, Binding.DestinationType.QUEUE, EventsConfig.EXCHANGE, NotificationEvents.NOTIFICATION_CREATED, null),
        )
    }

    @AfterEach
    fun tearDown() {
        admin.deleteQueue(queue)
    }

    private fun user(handle: String): UUID =
        jdbc
            .sql("INSERT INTO users (handle, display_name) VALUES (:handle, :handle) RETURNING id")
            .param("handle", handle)
            .query(UUID::class.java)
            .single()

    private fun publications(userId: UUID): List<OffsetDateTime?> =
        jdbc
            .sql("SELECT completion_date FROM event_publication WHERE serialized_event LIKE :user")
            .param("user", "%$userId%")
            .query { rs, _ -> rs.getObject("completion_date", OffsetDateTime::class.java) }
            .list()

    @Test
    fun `a new notification is published after commit as a notification created envelope matching the schema`() {
        val ann = user("ann")
        val bob = user("bob")

        val notification =
            assertNotNull(notifier.notify(bob, NotificationKind.FRIEND_REQUESTED, NotificationSummary(actorId = ann, actorHandle = "ann")))

        val message = assertNotNull(rabbit.receive(queue, 10_000), "no message on ${EventsConfig.EXCHANGE}")
        assertEquals(NotificationEvents.NOTIFICATION_CREATED, message.messageProperties.receivedRoutingKey)
        assertEquals("application/json", message.messageProperties.contentType)
        val body = String(message.body)
        assertEquals(emptyList(), EventSchemas.errors("notification.created", 1, body), body)

        val envelope = json.readTree(body)
        assertEquals(listOf("data", "id", "occurred_at", "producer", "type", "version"), envelope.propertyNames().sorted())
        assertEquals("notification.created", envelope["type"].asString())
        assertEquals("core-api", envelope["producer"].asString())
        val data = envelope["data"]
        assertEquals(notification.id.toString(), data["notification_id"].asString())
        assertEquals(bob.toString(), data["user_id"].asString())
        assertEquals("friend_requested", data["kind"].asString())
        assertEquals(
            mapOf("actor_handle" to "ann", "actor_id" to ann.toString()),
            data["summary"].properties().associate {
                it.key to
                    it.value.asString()
            },
        )
        assertEquals(notification.createdAt.toInstant(), OffsetDateTime.parse(envelope["occurred_at"].asString()).toInstant())

        assertNull(rabbit.receive(queue, 1_000), "published more than once")
        await { publications(bob).singleOrNull() != null }
    }

    @Test
    fun `a rolled back transaction publishes nothing`() {
        val ann = user("ann")
        val bob = user("bob")

        transactions.executeWithoutResult {
            assertNotNull(notifier.notify(bob, NotificationKind.FRIEND_REQUESTED, NotificationSummary(actorId = ann, actorHandle = "ann")))
            it.setRollbackOnly()
        }

        assertNull(rabbit.receive(queue, 3_000))
        assertEquals(emptyList(), publications(bob))
    }

    @Test
    fun `sent publications are deleted once older than the retention period`() {
        val ann = user("ann")
        val bob = user("bob")
        val carl = user("carl")
        notifier.notify(bob, NotificationKind.FRIEND_REQUESTED, NotificationSummary(actorId = ann, actorHandle = "ann"))
        notifier.notify(carl, NotificationKind.FRIEND_REQUESTED, NotificationSummary(actorId = ann, actorHandle = "ann"))
        await { publications(bob).singleOrNull() != null && publications(carl).singleOrNull() != null }

        jdbc
            .sql(
                "UPDATE event_publication SET publication_date = now() - interval '8 days', " +
                    "completion_date = now() - interval '8 days' WHERE serialized_event LIKE :user",
            ).param("user", "%$bob%")
            .update()
        jobs.cleanUp()

        assertEquals(emptyList(), publications(bob))
        assertEquals(1, publications(carl).size)
    }

    @Test
    fun `the envelope id is the same for every send of one notification and leaves out absent summary fields`() {
        val event =
            NotificationCreated(
                UUID.randomUUID(),
                UUID.randomUUID(),
                NotificationKind.SHOW_CANCELLED,
                OffsetDateTime.now(ZoneOffset.UTC),
                NotificationSummary(showId = UUID.randomUUID(), showName = "Show"),
            )
        val first = NotificationEvents.envelope(event)

        assertEquals(first.id, NotificationEvents.envelope(event).id)
        assertNotEquals(first.id, NotificationEvents.envelope(event.copy(notificationId = UUID.randomUUID())).id)
        @Suppress("UNCHECKED_CAST")
        assertEquals(setOf("show_id", "show_name"), (first.data["summary"] as Map<String, Any>).keys)
    }

    companion object {
        /** Polls [condition] for up to 15 seconds. */
        fun await(condition: () -> Boolean) {
            val deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos()
            while (!condition()) {
                assertTrue(System.nanoTime() < deadline, "condition not met within 15s")
                Thread.sleep(100)
            }
        }
    }
}
