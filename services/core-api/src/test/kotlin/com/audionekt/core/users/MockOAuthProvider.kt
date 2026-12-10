package com.audionekt.core.users

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A local stand-in for Discord's and Twitch's OAuth2 and profile endpoints. Each authorization
 * code maps to a canned profile; the access token issued for it is `token-<code>`.
 */
class MockOAuthProvider {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    /** Discord `/users/@me` JSON by code. */
    val discordUsers = ConcurrentHashMap<String, String>()

    /** Discord `/users/@me/connections` JSON by code. */
    val discordConnections = ConcurrentHashMap<String, String>()

    /** Twitch Helix user JSON (one element of `data`) by code. */
    val twitchUsers = ConcurrentHashMap<String, String>()

    /** Every request received, for asserting how the core API called the provider. */
    val requests = CopyOnWriteArrayList<Recorded>()

    /** One request to the mock provider. */
    data class Recorded(
        /** Request path. */
        val path: String,
        /** Request headers, keys lowercased. */
        val headers: Map<String, String>,
        /** Raw request body. */
        val body: String,
    )

    init {
        server.createContext("/discord/token") { token(it) }
        server.createContext("/twitch/token") { token(it) }
        server.createContext("/discord/users/@me/connections") { profile(it, discordConnections) }
        server.createContext("/discord/users/@me") { profile(it, discordUsers) }
        server.createContext("/twitch/users") { exchange ->
            profile(exchange, twitchUsers.mapValuesTo(HashMap()) { """{"data":[${it.value}]}""" })
        }
        server.start()
    }

    fun url(path: String): String = "http://127.0.0.1:${server.address.port}$path"

    fun reset() {
        discordUsers.clear()
        discordConnections.clear()
        twitchUsers.clear()
        requests.clear()
    }

    private fun record(exchange: HttpExchange): Recorded {
        val body = exchange.requestBody.readAllBytes().decodeToString()
        val headers = exchange.requestHeaders.entries.associate { (k, v) -> k.lowercase() to v.joinToString(",") }
        return Recorded(exchange.requestURI.path, headers, body).also { requests += it }
    }

    private fun token(exchange: HttpExchange) {
        val recorded = record(exchange)
        val form =
            recorded.body.split('&').filter { it.isNotEmpty() }.associate {
                val (k, v) = it.split('=', limit = 2) + ""
                URLDecoder.decode(k, Charsets.UTF_8) to URLDecoder.decode(v, Charsets.UTF_8)
            }
        val code = form["code"].orEmpty()
        respond(exchange, 200, """{"access_token":"token-$code","token_type":"Bearer","expires_in":3600}""")
    }

    private fun profile(
        exchange: HttpExchange,
        byCode: Map<String, String>,
    ) {
        val recorded = record(exchange)
        val code = recorded.headers["authorization"]?.removePrefix("Bearer token-")
        val body = code?.let { byCode[it] }
        if (body == null) respond(exchange, 401, """{"message":"401: Unauthorized"}""") else respond(exchange, 200, body)
    }

    private fun respond(
        exchange: HttpExchange,
        status: Int,
        body: String,
    ) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}
