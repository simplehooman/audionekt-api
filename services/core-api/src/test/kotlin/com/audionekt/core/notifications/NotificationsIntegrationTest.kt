package com.audionekt.core.notifications

import com.audionekt.core.FeatureFlagsIntegrationTest
import com.audionekt.core.Flag
import com.audionekt.core.IntegrationTest
import com.audionekt.core.notifications.api.NotificationCreated
import com.audionekt.core.notifications.api.NotificationKind
import com.audionekt.core.notifications.api.NotificationSummary
import com.audionekt.core.notifications.internal.NotificationsService
import com.audionekt.core.notifications.internal.Notifier
import com.audionekt.core.users.internal.BffClientHeaderFilter
import com.launchdarkly.sdk.server.integrations.TestData
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.event.ApplicationEvents
import org.springframework.test.context.event.RecordApplicationEvents
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestPropertySource(properties = ["audionekt.auth.dev-login=true"])
@Import(FeatureFlagsIntegrationTest.TestDataConfig::class)
@RecordApplicationEvents
class NotificationsIntegrationTest : IntegrationTest() {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var objectMapper: ObjectMapper

    @Autowired
    lateinit var testData: TestData

    @Autowired
    lateinit var events: ApplicationEvents

    @Autowired
    lateinit var notifications: NotificationsService

    @Autowired
    lateinit var notifier: Notifier

    private val now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS)
    private val chicago = ZoneId.of("America/Chicago")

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
        jdbc.sql("TRUNCATE shows, venues CASCADE").update()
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
        body: String? = null,
    ): ResultActionsDsl =
        mockMvc.post(path) {
            cookie(sessionCookie)
            header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
            if (body != null) {
                contentType = MediaType.APPLICATION_JSON
                content = body
            }
        }

    private fun User.delete(path: String): ResultActionsDsl =
        mockMvc.delete(path) {
            cookie(sessionCookie)
            header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
        }

    private fun User.get(path: String): ResultActionsDsl = mockMvc.get(path) { cookie(sessionCookie) }

    private fun ResultActionsDsl.json(): JsonNode = objectMapper.readTree(andReturn().response.contentAsString)

    private fun User.notifications(query: String = ""): JsonNode =
        get("/me/notifications$query")
            .andExpect { status { isOk() } }
            .json()

    private fun User.kinds(): List<String> = notifications()["items"].toList().map { it["kind"].asString() }

    private fun User.unread(): Long = get("/me/notifications/unread-count").json()["count"].asLong()

    private fun User.requestTo(other: User): String =
        post("/friends/requests", """{"user_id":"${other.id}"}""")
            .andExpect { status { isCreated() } }
            .json()["id"]
            .asString()

    private fun befriend(
        a: User,
        b: User,
    ) {
        val id = a.requestTo(b)
        b.post("/friends/requests/$id/accept").andExpect { status { isOk() } }
    }

    private fun venue(): UUID =
        jdbc
            .sql(
                """
                INSERT INTO venues (name, location, metro_id, source, source_id)
                SELECT 'Empty Bottle', ST_SetSRID(ST_MakePoint(-87.6865, 41.9002), 4326)::geography, id, 'ticketmaster', :sid
                FROM metros WHERE slug = 'chicago'
                RETURNING id
                """,
            ).param("sid", UUID.randomUUID().toString())
            .query(UUID::class.java)
            .single()

    private fun show(
        venue: UUID,
        name: String,
        startsAt: OffsetDateTime,
        timeTba: Boolean = false,
        status: String = "scheduled",
    ): UUID =
        jdbc
            .sql(
                """
                INSERT INTO shows (venue_id, name, starts_at, local_date, timezone, time_tba, status, source, source_id)
                VALUES (:venue, :name, :start, :date, 'America/Chicago', :tba, :status, 'ticketmaster', :sid) RETURNING id
                """,
            ).param("venue", venue)
            .param("name", name)
            .param("start", startsAt)
            .param("date", startsAt.atZoneSameInstant(chicago).toLocalDate())
            .param("tba", timeTba)
            .param("status", status)
            .param("sid", UUID.randomUUID().toString())
            .query(UUID::class.java)
            .single()

    /** A TBA show on [date] in Chicago: starts_at is local midnight. */
    private fun tbaShow(
        venue: UUID,
        name: String,
        date: LocalDate,
    ): UUID = show(venue, name, date.atStartOfDay(chicago).toOffsetDateTime(), timeTba = true)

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

    private fun reminded(user: User): Set<String> =
        user
            .notifications()["items"]
            .toList()
            .filter { it["kind"].asString() == "show_reminder" }
            .map { it["summary"]["show_name"].asString() }
            .toSet()

    @Test
    fun `a friend request notifies the addressee, and acceptance notifies the requester`() {
        val ann = login("ann")
        val bob = login("bob")

        ann.requestTo(bob)
        val items = bob.notifications()["items"]
        assertEquals(1, items.size())
        assertEquals("friend_requested", items[0]["kind"].asString())
        assertEquals(ann.id.toString(), items[0]["summary"]["actor_id"].asString())
        assertEquals("ann", items[0]["summary"]["actor_handle"].asString())
        assertTrue(items[0]["read_at"].isNull)
        assertEquals(listOf("actor_handle", "actor_id"), items[0]["summary"].propertyNames().sorted())
        assertEquals(emptyList(), ann.kinds())

        val created = events.stream(NotificationCreated::class.java).toList()
        assertEquals(1, created.size)
        assertEquals(bob.id, created[0].userId)
        assertEquals(NotificationKind.FRIEND_REQUESTED, created[0].kind)
        assertEquals(UUID.fromString(items[0]["id"].asString()), created[0].notificationId)

        val requestId = jdbc.sql("SELECT id FROM friendships").query(UUID::class.java).single()
        bob.post("/friends/requests/$requestId/accept").andExpect { status { isOk() } }
        val accepted = ann.notifications()["items"]
        assertEquals(listOf("friend_accepted"), accepted.toList().map { it["kind"].asString() })
        assertEquals("bob", accepted[0]["summary"]["actor_handle"].asString())
        assertEquals(listOf("friend_requested"), bob.kinds())
    }

    @Test
    fun `a mutual request accepts the first one and notifies its sender`() {
        val ann = login("ann")
        val bob = login("bob")
        ann.requestTo(bob)
        bob.post("/friends/requests", """{"user_id":"${ann.id}"}""").andExpect { status { isOk() } }
        assertEquals(listOf("friend_accepted"), ann.kinds())
    }

    @Test
    fun `cancelling or declining a request removes its notification`() {
        val ann = login("ann")
        val bob = login("bob")

        val first = ann.requestTo(bob)
        assertEquals(1L, bob.unread())
        ann.delete("/friends/requests/$first").andExpect { status { isNoContent() } }
        assertEquals(emptyList(), bob.kinds())
        assertEquals(0L, bob.unread())

        val second = ann.requestTo(bob)
        assertEquals(listOf("friend_requested"), bob.kinds())
        bob.post("/friends/requests/$second/decline").andExpect { status { isNoContent() } }
        assertEquals(emptyList(), bob.kinds())
    }

    @Test
    fun `blocking removes notifications between the two either way, and nothing is sent across a block`() {
        val ann = login("ann")
        val bob = login("bob")
        val cat = login("cat")
        befriend(ann, bob)
        cat.requestTo(bob)
        assertEquals(listOf("friend_requested", "friend_requested"), bob.kinds())
        assertEquals(listOf("friend_accepted"), ann.kinds())

        // Bob blocks Ann: Ann's acceptance notification about Bob and Bob's request notification about Ann go.
        bob.post("/blocks", """{"user_id":"${ann.id}"}""").andExpect { status { isNoContent() } }
        assertEquals(emptyList(), ann.kinds())
        assertEquals("cat", bob.notifications()["items"].single()["summary"]["actor_handle"].asString())

        // Either direction of a block stops new notifications.
        val summary = NotificationSummary(actorId = ann.id, actorHandle = "ann")
        assertNull(notifier.notify(bob.id, NotificationKind.FRIEND_ACCEPTED, summary))
        assertNull(notifier.notify(ann.id, NotificationKind.FRIEND_ACCEPTED, NotificationSummary(bob.id, "bob")))
        assertEquals(1, bob.notifications()["items"].size())
    }

    @Test
    fun `show reminders cover the next 24 hours and TBA shows the day before, once per user per show`() {
        val ann = login("ann")
        val bob = login("bob")
        val venue = venue()
        val today = now.atZoneSameInstant(chicago).toLocalDate()
        val shows =
            listOf(
                show(venue, "in 23h59", now.plusHours(23).plusMinutes(59)),
                show(venue, "in 24h01", now.plusHours(24).plusMinutes(1)),
                show(venue, "an hour ago", now.minusHours(1)),
                show(venue, "cancelled", now.plusHours(2), status = "cancelled"),
                show(venue, "postponed", now.plusHours(2), status = "postponed"),
                tbaShow(venue, "TBA tomorrow", today.plusDays(1)),
                tbaShow(venue, "TBA today", today),
                tbaShow(venue, "TBA in two days", today.plusDays(2)),
            )
        shows.forEach { save(ann, it) }
        save(bob, shows[0])

        assertEquals(3, notifications.remindShows(now))
        assertEquals(setOf("in 23h59", "TBA tomorrow"), reminded(ann))
        assertEquals(setOf("in 23h59"), reminded(bob))
        val reminder = ann.notifications()["items"].first { it["summary"]["show_name"].asString() == "in 23h59" }
        assertEquals(shows[0].toString(), reminder["summary"]["show_id"].asString())
        assertEquals(listOf("show_id", "show_name"), reminder["summary"].propertyNames().sorted())

        assertEquals(0, notifications.remindShows(now))
        assertEquals(2, ann.notifications()["items"].size())
        assertEquals(1, bob.notifications()["items"].size())

        // 24h01 comes into range two minutes later; the next run reminds nobody twice.
        assertEquals(1, notifications.remindShows(now.plusMinutes(2)))
        assertEquals(0, notifications.remindShows(now.plusMinutes(15)))
        assertEquals(setOf("in 23h59", "in 24h01", "TBA tomorrow"), reminded(ann))
        assertEquals(3, ann.notifications()["items"].size())
    }

    @Test
    fun `show reminders go only to users who may still see the show`() {
        flag(true)
        val host = login("host")
        val friend = login("friend")
        val stranger = login("stranger")
        val blocked = login("blocked")
        befriend(host, friend)
        befriend(host, blocked)
        val showId =
            host
                .post(
                    "/shows",
                    """{"name":"Basement","starts_at":"${now.plusHours(3)}","location":{"lat":41.9231,"lng":-87.7093},""" +
                        """"waiver_version":"v1","visibility":"friends"}""",
                ).andExpect { status { isCreated() } }
                .json()["id"]
                .asString()
                .let(UUID::fromString)
        listOf(host, friend, stranger, blocked).forEach { save(it, showId) }
        host.post("/blocks", """{"user_id":"${blocked.id}"}""").andExpect { status { isNoContent() } }

        assertEquals(2, notifications.remindShows(now))
        assertEquals(setOf("Basement"), reminded(host))
        assertEquals(setOf("Basement"), reminded(friend))
        assertEquals(emptySet(), reminded(stranger))
        assertEquals(emptySet(), reminded(blocked))
        // No location of any kind in the notification.
        val body =
            friend
                .get("/me/notifications")
                .andReturn()
                .response.contentAsString
        listOf("lat", "lng", "location").forEach { assertTrue(it !in body, body) }

        // With diy-shows off, user-created shows are invisible, so no reminders for them.
        jdbc.sql("DELETE FROM notifications").update()
        flag(false)
        assertEquals(0, notifications.remindShows(now))
    }

    @Test
    fun `pages newest first, and reading updates the unread count`() {
        val ann = login("ann")
        val bob = login("bob")
        val names = (1..5).map { "show $it" }
        names.forEach {
            notifier.notify(
                ann.id,
                NotificationKind.SHOW_REMINDER,
                NotificationSummary(showId = UUID.randomUUID(), showName = it),
            )
        }
        assertEquals(5L, ann.unread())

        val first = ann.notifications("?limit=2")
        val second = ann.notifications("?limit=2&cursor=${first["next_cursor"].asString()}")
        val third = ann.notifications("?limit=2&cursor=${second["next_cursor"].asString()}")
        val paged = listOf(first, second, third).flatMap { page -> page["items"].toList().map { it["summary"]["show_name"].asString() } }
        assertEquals(names.reversed(), paged)
        assertTrue(third["next_cursor"].isNull)
        ann.get("/me/notifications?cursor=bogus").andExpect { status { isBadRequest() } }
        ann.get("/me/notifications?limit=0").andExpect { status { isBadRequest() } }

        val id = first["items"][0]["id"].asString()
        ann.post("/me/notifications/$id/read").andExpect { status { isNoContent() } }
        val readAt = ann.notifications()["items"][0]["read_at"].asString()
        ann.post("/me/notifications/$id/read").andExpect { status { isNoContent() } }
        assertEquals(readAt, ann.notifications()["items"][0]["read_at"].asString())
        assertEquals(4L, ann.unread())

        // Someone else's notification, or an unknown one, is 404.
        bob.post("/me/notifications/$id/read").andExpect { status { isNotFound() } }
        bob.post("/me/notifications/${UUID.randomUUID()}/read").andExpect { status { isNotFound() } }

        ann.post("/me/notifications/read-all").andExpect { status { isNoContent() } }
        assertEquals(0L, ann.unread())
        assertTrue(ann.notifications()["items"].all { !it["read_at"].isNull })
    }

    @Test
    fun `sign-in is required`() {
        mockMvc.get("/me/notifications").andExpect { status { isUnauthorized() } }
        mockMvc.get("/me/notifications/unread-count").andExpect { status { isUnauthorized() } }
        mockMvc
            .post("/me/notifications/read-all") {
                header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
            }.andExpect { status { isUnauthorized() } }
    }
}
