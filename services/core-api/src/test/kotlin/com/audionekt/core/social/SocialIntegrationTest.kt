package com.audionekt.core.social

import com.audionekt.core.IntegrationTest
import com.audionekt.core.social.api.FriendAccepted
import com.audionekt.core.social.api.FriendRequested
import com.audionekt.core.social.api.SocialApi
import com.audionekt.core.users.internal.BffClientHeaderFilter
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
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
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@TestPropertySource(properties = ["audionekt.auth.dev-login=true"])
@RecordApplicationEvents
class SocialIntegrationTest : IntegrationTest() {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var objectMapper: ObjectMapper

    @Autowired
    lateinit var social: SocialApi

    @Autowired
    lateinit var events: ApplicationEvents

    /** A dev-login user and their session. */
    data class User(
        /** User id. */
        val id: UUID,
        /** Handle. */
        val handle: String,
        /** Session cookie. */
        val sessionCookie: Cookie,
    )

    @BeforeEach
    fun clean() {
        jdbc.sql("DELETE FROM spring_session").update()
        jdbc.sql("DELETE FROM users").update()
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
        val id = UUID.fromString(objectMapper.readTree(response.contentAsString)["id"].asString())
        return User(id, handle, Cookie("AUDIONEKT_SESSION", cookie))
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

    private fun JsonNode.handles(): List<String> = toList().map { it["user"]["handle"].asString() }

    private fun ResultActionsDsl.json(): JsonNode = objectMapper.readTree(andReturn().response.contentAsString)

    private fun User.requestTo(other: User): ResultActionsDsl = post("/friends/requests", """{"user_id":"${other.id}"}""")

    private fun User.block(other: User): ResultActionsDsl = post("/blocks", """{"user_id":"${other.id}"}""")

    private fun User.list(path: String): List<String> =
        get(path)
            .andExpect {
                status { isOk() }
            }.json()["items"]
            .handles()

    private fun befriend(
        a: User,
        b: User,
    ) {
        val id =
            a
                .requestTo(b)
                .andExpect { status { isCreated() } }
                .json()["id"]
                .asString()
        b.post("/friends/requests/$id/accept").andExpect { status { isOk() } }
    }

    @Test
    fun `request, accept and unfriend`() {
        val ann = login("ann")
        val bob = login("bob")

        val request =
            ann
                .requestTo(bob)
                .andExpect {
                    status { isCreated() }
                    jsonPath("$.status") { value("requested") }
                    jsonPath("$.user.handle") { value("bob") }
                    jsonPath("$.accepted_at") { value(null) }
                }.json()
        val requestId = UUID.fromString(request["id"].asString())
        assertEquals(listOf(FriendRequested(requestId, ann.id, bob.id)), events.stream(FriendRequested::class.java).toList())

        assertEquals(listOf("ann"), bob.list("/friends/requests?direction=incoming"))
        assertEquals(listOf("ann"), bob.list("/friends/requests"))
        assertEquals(listOf("bob"), ann.list("/friends/requests?direction=outgoing"))
        assertEquals(emptyList<String>(), ann.list("/friends/requests?direction=incoming"))
        assertFalse(social.areFriends(ann.id, bob.id))

        // Only the addressee can accept.
        ann.post("/friends/requests/$requestId/accept").andExpect { status { isNotFound() } }
        bob
            .post("/friends/requests/$requestId/accept")
            .andExpect {
                status { isOk() }
                jsonPath("$.status") { value("accepted") }
                jsonPath("$.user.handle") { value("ann") }
            }
        bob.post("/friends/requests/$requestId/accept").andExpect { status { isConflict() } }
        assertEquals(listOf(FriendAccepted(requestId, ann.id, bob.id)), events.stream(FriendAccepted::class.java).toList())

        assertTrue(social.areFriends(ann.id, bob.id))
        assertTrue(social.areFriends(bob.id, ann.id))
        assertEquals(listOf("bob"), ann.list("/friends"))
        assertEquals(listOf("ann"), bob.list("/friends"))
        assertEquals(emptyList<String>(), bob.list("/friends/requests"))
        ann.requestTo(bob).andExpect { status { isConflict() } }

        ann.delete("/friends/${bob.id}").andExpect { status { isNoContent() } }
        assertFalse(social.areFriends(ann.id, bob.id))
        assertEquals(emptyList<String>(), bob.list("/friends"))
        ann.delete("/friends/${bob.id}").andExpect { status { isNotFound() } }
    }

    @Test
    fun `decline and cancel`() {
        val ann = login("ann")
        val bob = login("bob")

        val first = ann.requestTo(bob).json()["id"].asString()
        ann.requestTo(bob).andExpect { status { isConflict() } }
        ann.post("/friends/requests/$first/decline").andExpect { status { isNotFound() } }
        bob.post("/friends/requests/$first/decline").andExpect { status { isNoContent() } }
        assertEquals(emptyList<String>(), bob.list("/friends/requests"))
        assertEquals(emptyList<String>(), ann.list("/friends/requests?direction=outgoing"))

        val second =
            ann
                .requestTo(bob)
                .andExpect { status { isCreated() } }
                .json()["id"]
                .asString()
        bob.delete("/friends/requests/$second").andExpect { status { isNotFound() } }
        ann.delete("/friends/requests/$second").andExpect { status { isNoContent() } }
        assertEquals(emptyList<String>(), bob.list("/friends/requests"))
        ann.delete("/friends/requests/$second").andExpect { status { isNotFound() } }

        // Accepted friendships can't be cancelled, only unfriended.
        val third = ann.requestTo(bob).json()["id"].asString()
        bob.post("/friends/requests/$third/accept").andExpect { status { isOk() } }
        ann.delete("/friends/requests/$third").andExpect { status { isConflict() } }
        bob.post("/friends/requests/$third/decline").andExpect { status { isConflict() } }
    }

    @Test
    fun `a request to someone who already requested you accepts theirs`() {
        val ann = login("ann")
        val bob = login("bob")
        val requestId = ann.requestTo(bob).json()["id"].asString()

        bob
            .requestTo(ann)
            .andExpect {
                status { isOk() }
                jsonPath("$.id") { value(requestId) }
                jsonPath("$.status") { value("accepted") }
                jsonPath("$.user.handle") { value("ann") }
            }
        assertTrue(social.areFriends(ann.id, bob.id))
        assertEquals(1, events.stream(FriendRequested::class.java).count())
        assertEquals(
            listOf(FriendAccepted(UUID.fromString(requestId), ann.id, bob.id)),
            events.stream(FriendAccepted::class.java).toList(),
        )
        assertEquals(1, jdbc.sql("SELECT count(*) FROM friendships").query(Int::class.java).single())
    }

    @Test
    fun `every endpoint rejects targeting yourself`() {
        val ann = login("ann")
        ann.requestTo(ann).andExpect {
            status { isBadRequest() }
            jsonPath("$.field") { value("user_id") }
        }
        ann.delete("/friends/${ann.id}").andExpect { status { isBadRequest() } }
        ann.block(ann).andExpect { status { isBadRequest() } }
        ann.delete("/blocks/${ann.id}").andExpect { status { isBadRequest() } }
    }

    @Test
    fun `unknown users, sessions and the BFF header`() {
        val ann = login("ann")
        val nobody = UUID.randomUUID()
        ann.post("/friends/requests", """{"user_id":"$nobody"}""").andExpect { status { isNotFound() } }
        ann.post("/blocks", """{"user_id":"$nobody"}""").andExpect { status { isNotFound() } }
        ann.post("/friends/requests/$nobody/accept").andExpect { status { isNotFound() } }
        ann.get("/friends/requests?direction=sideways").andExpect {
            status { isBadRequest() }
            jsonPath("$.parameter") { value("direction") }
        }

        for (path in listOf("/friends", "/friends/requests", "/blocks")) {
            mockMvc.get(path).andExpect { status { isUnauthorized() } }
        }
        mockMvc
            .post("/friends/requests") {
                cookie(ann.sessionCookie)
                contentType = MediaType.APPLICATION_JSON
                content = """{"user_id":"$nobody"}"""
            }.andExpect { status { isForbidden() } }
    }

    @Test
    fun `blocking ends friendships and requests and hides the blocker from the blocked user`() {
        val ann = login("ann")
        val bob = login("bob")
        val cat = login("cat")
        befriend(ann, bob)
        cat.requestTo(ann).andExpect { status { isCreated() } }

        ann.block(bob).andExpect { status { isNoContent() } }
        ann.block(bob).andExpect { status { isNoContent() } }
        ann.block(cat).andExpect { status { isNoContent() } }

        assertFalse(social.areFriends(ann.id, bob.id))
        assertTrue(social.isBlocked(ann.id, bob.id))
        assertTrue(social.isBlocked(bob.id, ann.id))
        assertFalse(social.isBlocked(bob.id, cat.id))
        assertEquals(emptyList<String>(), ann.list("/friends"))
        assertEquals(emptyList<String>(), bob.list("/friends"))
        assertEquals(emptyList<String>(), ann.list("/friends/requests"))
        assertEquals(emptyList<String>(), cat.list("/friends/requests?direction=outgoing"))
        assertEquals(listOf("cat", "bob"), ann.list("/blocks"))

        // No new requests either way.
        bob.requestTo(ann).andExpect { status { isNotFound() } }
        ann.requestTo(bob).andExpect { status { isConflict() } }

        // To Bob, Ann doesn't exist; Ann still sees Bob.
        bob.get("/users/${ann.id}").andExpect { status { isNotFound() } }
        bob.get("/users/by-handle/ann").andExpect { status { isNotFound() } }
        val batch =
            bob
                .get("/users?ids=${ann.id},${cat.id}")
                .json()["items"]
                .toList()
                .map { it["handle"].asString() }
        assertEquals(listOf("cat"), batch)
        bob.block(ann).andExpect { status { isNotFound() } }
        ann.get("/users/${bob.id}").andExpect { status { isOk() } }
        mockMvc.get("/users/${ann.id}").andExpect { status { isOk() } }

        ann.delete("/blocks/${bob.id}").andExpect { status { isNoContent() } }
        ann.delete("/blocks/${bob.id}").andExpect { status { isNoContent() } }
        assertFalse(social.isBlocked(ann.id, bob.id))
        bob.get("/users/${ann.id}").andExpect { status { isOk() } }
        bob.requestTo(ann).andExpect { status { isCreated() } }
        assertEquals(listOf("cat"), ann.list("/blocks"))
    }

    @Test
    fun `lists are paged newest first`() {
        val ann = login("ann")
        val others = listOf("bob", "cat", "dan").map { login(it) }
        others.forEach { befriend(ann, it) }
        others.forEach { ann.block(login("x_${it.handle}")) }
        others.forEach { login("y_${it.handle}").requestTo(ann) }

        for (
        (path, expected) in
        listOf(
            "/friends" to listOf("dan", "cat", "bob"),
            "/blocks" to listOf("x_dan", "x_cat", "x_bob"),
            "/friends/requests" to listOf("y_dan", "y_cat", "y_bob"),
        )
        ) {
            val sep = if ('?' in path) '&' else '?'
            val first = ann.get("$path${sep}limit=2").andExpect { status { isOk() } }.json()
            assertEquals(expected.take(2), first["items"].handles())
            val cursor = first["next_cursor"].asString()
            val second = ann.get("$path${sep}limit=2&cursor=$cursor").json()
            assertEquals(expected.drop(2), second["items"].handles())
            assertTrue(second["next_cursor"].isNull)
        }
        ann.get("/friends?cursor=nonsense").andExpect { status { isBadRequest() } }
        ann.get("/friends?limit=0").andExpect { status { isBadRequest() } }
    }
}
