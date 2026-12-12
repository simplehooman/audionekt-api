package com.audionekt.core.notifications

import com.audionekt.core.EventSchemas
import com.audionekt.core.EventsConfig
import com.audionekt.core.FeatureFlagsIntegrationTest
import com.audionekt.core.Flag
import com.audionekt.core.IntegrationTest
import com.audionekt.core.notifications.EventsOutboxIntegrationTest.Companion.await
import com.audionekt.core.notifications.internal.ShowChanges
import com.audionekt.core.users.internal.BffClientHeaderFilter
import com.launchdarkly.sdk.server.integrations.TestData
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.amqp.core.AmqpAdmin
import org.springframework.amqp.core.MessageBuilder
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.event.RecordApplicationEvents
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// Same configuration as NotificationsIntegrationTest, so the two share one Spring context.
@TestPropertySource(properties = ["audionekt.auth.dev-login=true"])
@Import(FeatureFlagsIntegrationTest.TestDataConfig::class)
@RecordApplicationEvents
class ShowChangesIntegrationTest : IntegrationTest() {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var objectMapper: ObjectMapper

    @Autowired
    lateinit var testData: TestData

    @Autowired
    lateinit var rabbit: RabbitTemplate

    @Autowired
    lateinit var admin: AmqpAdmin

    private val now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS)

    /** A dev-login user and their session. */
    private class User(
        /** User id. */
        val id: UUID,
        /** Session cookie. */
        val sessionCookie: Cookie,
    )

    @BeforeEach
    fun setUp() {
        jdbc.sql("DELETE FROM spring_session").update()
        jdbc.sql("DELETE FROM users").update()
        jdbc.sql("TRUNCATE shows, venues, processed_events CASCADE").update()
        admin.purgeQueue(ShowChanges.QUEUE)
        admin.purgeQueue(ShowChanges.DEAD_LETTER_QUEUE)
    }

    @AfterEach
    fun resetFlag() = flag(false)

    private fun flag(on: Boolean) {
        testData.update(testData.flag(Flag.DIY_SHOWS.key).booleanFlag().variationForAll(on))
    }

    private fun login(handle: String): User {
        val response =
            mockMvc
                .post("/auth/dev-login") {
                    header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"handle":"$handle"}"""
                }.andExpect { status { isOk() } }
                .andReturn()
                .response
        val cookie =
            response
                .getHeaders("Set-Cookie")
                .first { it.startsWith("AUDIONEKT_SESSION=") }
                .substringAfter("=")
                .substringBefore(";")
        return User(UUID.fromString(objectMapper.readTree(response.contentAsString)["id"].asString()), Cookie("AUDIONEKT_SESSION", cookie))
    }

    private fun User.post(
        path: String,
        body: String,
    ): ResultActionsDsl =
        mockMvc.post(path) {
            cookie(sessionCookie)
            header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    private fun show(name: String): UUID =
        jdbc
            .sql(
                """
                WITH v AS (
                    INSERT INTO venues (name, location, metro_id, source, source_id)
                    SELECT 'Empty Bottle', ST_SetSRID(ST_MakePoint(-87.6865, 41.9002), 4326)::geography, id, 'ticketmaster', :sid
                    FROM metros WHERE slug = 'chicago'
                    RETURNING id
                )
                INSERT INTO shows (venue_id, name, starts_at, local_date, timezone, time_tba, status, source, source_id)
                SELECT v.id, :name, :start, :start::date, 'America/Chicago', false, 'scheduled', 'ticketmaster', :sid FROM v
                RETURNING id
                """,
            ).param("sid", UUID.randomUUID().toString())
            .param("name", name)
            .param("start", now.plusDays(7))
            .query(UUID::class.java)
            .single()

    private fun save(
        user: User,
        showId: UUID,
    ) {
        jdbc
            .sql("INSERT INTO saved_items (user_id, item_type, item_id) VALUES (:user, 'show', :id)")
            .param("user", user.id)
            .param("id", showId)
            .update()
    }

    /** `kind:show_name` of each of [user]'s show notifications. */
    private fun notified(user: User): List<String> =
        jdbc
            .sql(
                "SELECT kind || ':' || (payload->>'show_name') FROM notifications " +
                    "WHERE user_id = :user AND kind LIKE 'show_%' ORDER BY created_at",
            ).param("user", user.id)
            .query { rs, _ -> rs.getString(1) }
            .list()

    private fun processed(eventId: UUID): Boolean =
        jdbc
            .sql("SELECT count(*) FROM processed_events WHERE event_id = :id AND consumer = :consumer")
            .param("id", eventId)
            .param("consumer", ShowChanges.QUEUE)
            .query(Int::class.java)
            .single() == 1

    private fun event(
        type: String,
        showId: UUID,
        changes: String,
        id: UUID = UUID.randomUUID(),
        source: String = "ticketmaster",
    ): Pair<UUID, String> {
        val body =
            """{"id":"$id","type":"$type","version":1,"occurred_at":"$now","producer":"ingestion",""" +
                """"data":{"show_id":"$showId","venue_id":null,"source":"$source","changes":$changes}}"""
        assertEquals(emptyList(), EventSchemas.errors(type, 1, body), body)
        return id to body
    }

    private fun cancellation(
        showId: UUID,
        source: String = "ticketmaster",
    ) = event(ShowChanges.SHOW_CANCELLED, showId, """{"status":{"from":"scheduled","to":"cancelled"}}""", source = source)

    private fun reschedule(showId: UUID) =
        event(ShowChanges.SHOW_UPDATED, showId, """{"starts_at":{"from":"${now.plusDays(7)}","to":"${now.plusDays(8)}"}}""")

    private fun publish(
        routingKey: String,
        body: String,
        messageId: String? = null,
    ) {
        val message =
            MessageBuilder
                .withBody(body.toByteArray())
                .setContentType("application/json")
                .apply { if (messageId != null) setMessageId(messageId) }
                .build()
        rabbit.send(EventsConfig.EXCHANGE, routingKey, message)
    }

    private fun publish(event: Pair<UUID, String>) {
        val type = objectMapper.readTree(event.second)["type"].asString()
        publish(type, event.second, event.first.toString())
    }

    @Test
    fun `a cancellation notifies each saver once, even when delivered twice`() {
        val ann = login("ann")
        val bob = login("bob")
        val carl = login("carl")
        val showId = show("Wilco")
        save(ann, showId)
        save(bob, showId)

        val cancelled = cancellation(showId)
        publish(cancelled)
        publish(cancelled)
        // The queue is consumed in order, so once this is processed both copies above are too.
        val marker = reschedule(show("Marker"))
        publish(marker)
        await { processed(marker.first) }

        assertEquals(listOf("show_cancelled:Wilco"), notified(ann))
        assertEquals(listOf("show_cancelled:Wilco"), notified(bob))
        assertEquals(emptyList(), notified(carl))
        assertTrue(processed(cancelled.first))
        // No location in what savers get, or in the notification.created event.
        val payload =
            jdbc
                .sql("SELECT payload::text FROM notifications WHERE user_id = :user")
                .param("user", ann.id)
                .query(String::class.java)
                .single()
        assertEquals(objectMapper.readTree("""{"show_id":"$showId","show_name":"Wilco"}"""), objectMapper.readTree(payload))
    }

    @Test
    fun `a start time change notifies savers that the show was rescheduled, and a status-only change notifies nobody`() {
        val ann = login("ann")
        val showId = show("Wilco")
        save(ann, showId)

        val statusOnly = event(ShowChanges.SHOW_UPDATED, showId, """{"status":{"from":"scheduled","to":"postponed"}}""")
        publish(statusOnly)
        val moved = reschedule(showId)
        publish(moved)
        await { processed(moved.first) }

        assertTrue(processed(statusOnly.first))
        assertEquals(listOf("show_rescheduled:Wilco"), notified(ann))

        // Each reschedule is its own event, so a second one notifies again.
        val again = reschedule(showId)
        publish(again)
        await { processed(again.first) }
        assertEquals(listOf("show_rescheduled:Wilco", "show_rescheduled:Wilco"), notified(ann))
    }

    @Test
    fun `only savers who may still see the show are notified`() {
        flag(true)
        val host = login("host")
        val friend = login("friend")
        val stranger = login("stranger")
        val requestId =
            host
                .post("/friends/requests", """{"user_id":"${friend.id}"}""")
                .andExpect { status { isCreated() } }
                .andReturn()
                .response.contentAsString
                .let { objectMapper.readTree(it)["id"].asString() }
        friend.post("/friends/requests/$requestId/accept", "{}").andExpect { status { isOk() } }
        val showId =
            host
                .post(
                    "/shows",
                    """{"name":"Basement","starts_at":"${now.plusHours(30)}","location":{"lat":41.9231,"lng":-87.7093},""" +
                        """"waiver_version":"v1","visibility":"friends"}""",
                ).andExpect { status { isCreated() } }
                .andReturn()
                .response.contentAsString
                .let { UUID.fromString(objectMapper.readTree(it)["id"].asString()) }
        listOf(host, friend, stranger).forEach { save(it, showId) }

        val cancelled = cancellation(showId, source = "user")
        publish(cancelled)
        await { processed(cancelled.first) }

        assertEquals(listOf("show_cancelled:Basement"), notified(host))
        assertEquals(listOf("show_cancelled:Basement"), notified(friend))
        assertEquals(emptyList(), notified(stranger))
    }

    @Test
    fun `a malformed event goes to the dead-letter queue after its retries without blocking the queue`() {
        val ann = login("ann")
        val showId = show("Wilco")
        save(ann, showId)

        val badId = UUID.randomUUID()
        val bad = """{"id":"$badId","type":"show.cancelled","version":1,"producer":"ingestion","data":{"show_id":"$showId"}}"""
        publish(ShowChanges.SHOW_CANCELLED, bad, badId.toString())
        publish(ShowChanges.SHOW_UPDATED, "not json")
        val good = cancellation(showId)
        publish(good)

        await { processed(good.first) }
        assertEquals(listOf("show_cancelled:Wilco"), notified(ann))
        val first = assertNotNull(rabbit.receive(ShowChanges.DEAD_LETTER_QUEUE, 20_000))
        val second = assertNotNull(rabbit.receive(ShowChanges.DEAD_LETTER_QUEUE, 20_000))
        assertEquals(listOf(bad, "not json"), listOf(String(first.body), String(second.body)))
        assertEquals(badId.toString(), first.messageProperties.messageId)
        assertEquals(false, processed(badId))
    }

    @Test
    fun `an event for a show the core API doesn't have creates nothing`() {
        val missing = cancellation(UUID.randomUUID())
        publish(missing)
        await { processed(missing.first) }
        assertEquals(0, jdbc.sql("SELECT count(*) FROM notifications").query(Int::class.java).single())
    }
}
