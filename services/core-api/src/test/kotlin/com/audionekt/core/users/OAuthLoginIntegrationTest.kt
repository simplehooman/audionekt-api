package com.audionekt.core.users

import com.audionekt.core.IntegrationTest
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.web.util.UriComponentsBuilder
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Discord and Twitch sign-in against [MockOAuthProvider]; nothing calls the real providers. */
class OAuthLoginIntegrationTest : IntegrationTest() {
    companion object {
        private const val APP = "http://app.test/home"
        private const val BFF = "http://bff.test"
        private val provider = MockOAuthProvider()

        @JvmStatic
        @DynamicPropertySource
        fun oauth(registry: DynamicPropertyRegistry) {
            registry.add("audionekt.oauth.public-base-url") { BFF }
            registry.add("audionekt.oauth.success-redirect") { APP }
            registry.add("audionekt.auth.admin-identities") { "twitch:tw-admin" }
            for (name in listOf("discord", "twitch")) {
                registry.add("audionekt.oauth.$name.client-id") { "$name-client" }
                registry.add("audionekt.oauth.$name.client-secret") { "$name-secret" }
                registry.add("audionekt.oauth.$name.authorization-uri") { provider.url("/$name/authorize") }
                registry.add("audionekt.oauth.$name.token-uri") { provider.url("/$name/token") }
            }
            registry.add("audionekt.oauth.discord.user-info-uri") { provider.url("/discord/users/@me") }
            registry.add("audionekt.oauth.twitch.user-info-uri") { provider.url("/twitch/users") }
        }
    }

    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var objectMapper: ObjectMapper

    @BeforeEach
    fun clean() {
        provider.reset()
        jdbc.sql("DELETE FROM spring_session").update()
        jdbc.sql("DELETE FROM users").update()
    }

    /** The redirect after the callback, and the session cookie the browser holds afterwards. */
    private data class Callback(
        /** Where the core API sent the browser. */
        val location: String,
        /** Session cookie after the callback. */
        val session: Cookie?,
    )

    private fun sessionCookie(response: MockHttpServletResponse): Cookie? =
        response
            .getHeaders("Set-Cookie")
            .firstOrNull { it.startsWith("AUDIONEKT_SESSION=") }
            ?.let { Cookie("AUDIONEKT_SESSION", it.substringAfter("=").substringBefore(";")) }

    private fun start(
        name: String,
        session: Cookie? = null,
    ): Pair<Map<String, String>, Cookie> {
        val response =
            mockMvc
                .get("/auth/login/$name") { session?.let { cookie(it) } }
                .andExpect { status { isFound() } }
                .andReturn()
                .response
        val location = UriComponentsBuilder.fromUriString(response.redirectedUrl!!).build()
        assertEquals(provider.url("/$name/authorize"), location.toUriString().substringBefore('?'))
        val params = location.queryParams.toSingleValueMap().mapValues { java.net.URLDecoder.decode(it.value, Charsets.UTF_8) }
        return params to (sessionCookie(response) ?: session!!)
    }

    private fun signIn(
        name: String,
        code: String,
        session: Cookie? = null,
    ): Callback {
        val (params, started) = start(name, session)
        val response =
            mockMvc
                .get("/auth/callback/$name") {
                    cookie(started)
                    param("code", code)
                    param("state", params.getValue("state"))
                }.andExpect { status { isFound() } }
                .andReturn()
                .response
        return Callback(response.redirectedUrl!!, sessionCookie(response) ?: started)
    }

    private fun me(session: Cookie): JsonNode {
        val body =
            mockMvc
                .get("/me") { cookie(session) }
                .andExpect { status { isOk() } }
                .andReturn()
                .response.contentAsString
        return objectMapper.readTree(body)
    }

    private fun discordUser(
        code: String,
        id: String,
        username: String,
        globalName: String? = null,
        avatar: String? = null,
        connections: String = "[]",
    ) {
        provider.discordUsers[code] =
            objectMapper.writeValueAsString(mapOf("id" to id, "username" to username, "global_name" to globalName, "avatar" to avatar))
        provider.discordConnections[code] = connections
    }

    private fun twitchUser(
        code: String,
        id: String,
        login: String,
        displayName: String = login,
    ) {
        provider.twitchUsers[code] =
            objectMapper.writeValueAsString(
                mapOf("id" to id, "login" to login, "display_name" to displayName, "profile_image_url" to "https://img.test/$login.png"),
            )
    }

    private fun identities(userId: UUID): List<String> =
        jdbc
            .sql(
                "SELECT provider || ':' || provider_user_id || ':' || coalesce(provider_username, '') FROM identities WHERE user_id = :id ORDER BY 1",
            ).param("id", userId)
            .query(String::class.java)
            .list()
            .filterNotNull()

    private fun connections(userId: UUID): List<String> =
        jdbc
            .sql("SELECT type || ':' || name || ':' || visibility FROM user_connections WHERE user_id = :id ORDER BY 1")
            .param("id", userId)
            .query(String::class.java)
            .list()
            .filterNotNull()

    private fun id(me: JsonNode) = UUID.fromString(me["id"].asString())

    @Test
    fun `Discord first login creates a user from the profile and records verified connections`() {
        discordUser(
            code = "c1",
            id = "d-1",
            username = "Cool.Dude",
            globalName = "Cool Dude",
            avatar = "abc123",
            connections =
                """
                [
                  {"type":"spotify","id":"sp1","name":"cooldude","verified":true,"visibility":1,"access_token":"never-stored"},
                  {"type":"youtube","id":"yt1","name":"Cool Dude Music","verified":true,"visibility":0},
                  {"type":"twitter","id":"tw1","name":"notmine","verified":false,"visibility":1}
                ]
                """,
        )

        val (params, _) = start("discord")
        assertEquals("discord-client", params["client_id"])
        assertEquals("code", params["response_type"])
        assertEquals("identify connections", params["scope"])
        assertEquals("$BFF/auth/callback/discord", params["redirect_uri"])
        assertNotNull(params["state"])

        val callback = signIn("discord", "c1")
        assertEquals(APP, callback.location)
        val me = me(callback.session!!)
        assertEquals("cool_dude", me["handle"].asString())
        assertEquals("Cool Dude", me["display_name"].asString())
        assertEquals("https://cdn.discordapp.com/avatars/d-1/abc123.png", me["avatar_url"].asString())
        assertFalse(me["is_admin"].asBoolean())
        val userId = id(me)
        assertEquals(listOf("discord:d-1:Cool.Dude"), identities(userId))
        assertEquals(listOf("spotify:cooldude:public", "youtube:Cool Dude Music:private"), connections(userId))

        // Discord's token endpoint gets HTTP Basic client auth; profile calls carry the one-time token.
        val tokenCall = provider.requests.last { it.path == "/discord/token" }
        assertTrue(tokenCall.headers["authorization"]!!.startsWith("Basic "))
        assertTrue(
            provider.requests.any { it.path == "/discord/users/@me/connections" && it.headers["authorization"] == "Bearer token-c1" },
        )
    }

    @Test
    fun `provider tokens are not stored in the session`() {
        discordUser("secretcode", "d-9", "tokenless")
        val callback = signIn("discord", "secretcode")
        me(callback.session!!)

        val stored =
            jdbc
                .sql("SELECT attribute_bytes FROM spring_session_attributes")
                .query { rs, _ -> rs.getBytes(1).decodeToString() }
                .list()
        assertTrue(stored.isNotEmpty())
        assertTrue(stored.none { "token-secretcode" in it || "secretcode" in it })
    }

    @Test
    fun `first login de-duplicates the handle`() {
        discordUser("a", "d-a", "samename")
        discordUser("b", "d-b", "samename")
        discordUser("c", "d-c", "a")
        discordUser("d", "d-d", "admin")

        assertEquals("samename", me(signIn("discord", "a").session!!)["handle"].asString())
        assertEquals("samename2", me(signIn("discord", "b").session!!)["handle"].asString())
        assertEquals("a_user", me(signIn("discord", "c").session!!)["handle"].asString())
        assertEquals("admin2", me(signIn("discord", "d").session!!)["handle"].asString())
    }

    @Test
    fun `repeat login matches the identity and refreshes username, avatar and connections`() {
        discordUser(
            "first",
            "d-1",
            "oldname",
            avatar = "old",
            connections = """[{"type":"spotify","name":"a","verified":true,"visibility":1}]""",
        )
        val first = me(signIn("discord", "first").session!!)

        discordUser(
            "again",
            "d-1",
            "newname",
            avatar = "new",
            connections = """[{"type":"soundcloud","name":"b","verified":true,"visibility":0}]""",
        )
        val again = me(signIn("discord", "again").session!!)

        assertEquals(first["id"], again["id"])
        assertEquals("oldname", again["handle"].asString())
        assertEquals("https://cdn.discordapp.com/avatars/d-1/new.png", again["avatar_url"].asString())
        assertEquals(listOf("discord:d-1:newname"), identities(id(again)))
        assertEquals(listOf("soundcloud:b:private"), connections(id(again)))
        assertEquals(1, jdbc.sql("SELECT count(*) FROM users").query(Int::class.java).single())
    }

    @Test
    fun `Twitch login uses the minimum scope, client secret post and the Client-Id header`() {
        twitchUser("t1", "tw-admin", "streamer", "Streamer")

        val (params, _) = start("twitch")
        assertEquals("", params["scope"])
        assertEquals("$BFF/auth/callback/twitch", params["redirect_uri"])

        val me = me(signIn("twitch", "t1").session!!)
        assertEquals("streamer", me["handle"].asString())
        assertEquals("Streamer", me["display_name"].asString())
        assertEquals("https://img.test/streamer.png", me["avatar_url"].asString())
        assertTrue(me["is_admin"].asBoolean(), "ADMIN_IDENTITIES applies to provider identities")
        assertEquals(emptyList(), connections(id(me)))

        val tokenCall = provider.requests.last { it.path == "/twitch/token" }
        assertTrue("client_secret=twitch-secret" in tokenCall.body)
        val userCall = provider.requests.last { it.path == "/twitch/users" }
        assertEquals("twitch-client", userCall.headers["client-id"])
        assertEquals("Bearer token-t1", userCall.headers["authorization"])
    }

    @Test
    fun `signing in with another provider while signed in links it to the current user`() {
        discordUser("d", "d-1", "linker")
        twitchUser("t", "tw-1", "linker_tv")
        val discord = signIn("discord", "d")
        val userId = id(me(discord.session!!))

        val linked = signIn("twitch", "t", discord.session)
        assertEquals(APP, linked.location)
        assertEquals(userId, id(me(linked.session!!)))
        assertEquals(listOf("discord:d-1:linker", "twitch:tw-1:linker_tv"), identities(userId))
        assertEquals(1, jdbc.sql("SELECT count(*) FROM users").query(Int::class.java).single())

        // Afterwards either provider signs in as the same user.
        assertEquals(userId, id(me(signIn("twitch", "t").session!!)))
    }

    @Test
    fun `linking an identity that belongs to another user fails and never merges`() {
        discordUser("alice", "d-alice", "alice")
        twitchUser("bob", "tw-bob", "bob")
        val alice = id(me(signIn("discord", "alice").session!!))
        val bobSession = signIn("twitch", "bob").session!!
        val bob = id(me(bobSession))

        val conflict = signIn("discord", "alice", bobSession)
        assertEquals("$APP?auth_error=identity_in_use", conflict.location)

        assertEquals(listOf("discord:d-alice:alice"), identities(alice))
        assertEquals(listOf("twitch:tw-bob:bob"), identities(bob))
        assertEquals(bob, id(me(conflict.session!!)), "Bob stays signed in as Bob")
    }

    @Test
    fun `a forged state or a cancelled login redirects back with an error`() {
        discordUser("c", "d-1", "someone")
        val (_, session) = start("discord")
        val forged =
            mockMvc
                .get("/auth/callback/discord") {
                    cookie(session)
                    param("code", "c")
                    param("state", "not-the-state")
                }.andExpect { status { isFound() } }
                .andReturn()
                .response
        assertEquals("$APP?auth_error=login_failed", forged.redirectedUrl)

        val (params, again) = start("discord")
        val cancelled =
            mockMvc
                .get("/auth/callback/discord") {
                    cookie(again)
                    param("error", "access_denied")
                    param("state", params.getValue("state"))
                }.andExpect { status { isFound() } }
                .andReturn()
                .response
        assertEquals("$APP?auth_error=access_denied", cancelled.redirectedUrl)
        assertEquals(0, jdbc.sql("SELECT count(*) FROM users").query(Int::class.java).single())
    }

    @Test
    fun `an unknown provider is a 404`() {
        mockMvc.get("/auth/login/soundcloud").andExpect {
            status { isNotFound() }
            content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
        }
    }

    @Test
    fun `provider errors while reading the profile redirect back with login_failed`() {
        // No canned profile for this code: the mock provider answers 401.
        val callback = signIn("discord", "unknown-code")
        assertEquals("$APP?auth_error=login_failed", callback.location)
        mockMvc.get("/me") { cookie(callback.session!!) }.andExpect { status { isUnauthorized() } }
        assertNotEquals(0, provider.requests.size)
    }
}

/** With no client credentials, both providers are disabled, not broken. */
class OAuthLoginDisabledIntegrationTest : IntegrationTest() {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Test
    fun `providers without credentials are disabled`() {
        for (name in listOf("discord", "twitch")) {
            mockMvc.get("/auth/login/$name").andExpect {
                status { isNotFound() }
                content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
                jsonPath("$.detail") { value("Sign-in with '$name' is not available") }
            }
        }
        mockMvc.get("/me").andExpect { status { isUnauthorized() } }
    }
}
