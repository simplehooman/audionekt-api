package com.audionekt.core

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TrustedForwardedHeaderFilterTest {
    private val filter = TrustedForwardedHeaderFilter(listOf("loopback", "10.1.0.0/16", "fd00::5"))

    /** What the app sees of a request from [remote] the BFF forwarded from `https://audionekt.localhost`. */
    private fun seen(remote: String): Pair<HttpServletRequest, MockHttpServletResponse> {
        val request =
            MockHttpServletRequest("GET", "/auth/login/discord").apply {
                remoteAddr = remote
                serverName = "core-api"
                serverPort = 8080
                addHeader("X-Forwarded-Host", "audionekt.localhost")
                addHeader("X-Forwarded-Proto", "https")
                addHeader("X-Forwarded-For", "203.0.113.7")
            }
        val response = MockHttpServletResponse()
        lateinit var inner: HttpServletRequest
        filter.doFilter(request, response) { req, res ->
            inner = req as HttpServletRequest
            (res as HttpServletResponse).sendRedirect("/auth/done")
        }
        return inner to response
    }

    @Test
    fun `a trusted proxy's forwarded host, proto and client apply, also to redirects`() {
        for (remote in listOf("127.0.0.1", "10.1.2.3", "fd00::5", "::1")) {
            val (request, response) = seen(remote)
            assertEquals("https://audionekt.localhost/auth/login/discord", request.requestURL.toString(), remote)
            assertEquals("203.0.113.7", request.remoteAddr, remote)
            assertEquals("https://audionekt.localhost/auth/done", response.redirectedUrl, remote)
        }
    }

    @Test
    fun `anyone else's forwarded headers are stripped`() {
        for (remote in listOf("10.2.0.1", "192.168.1.1", "203.0.113.9", "fd00::6")) {
            val (request, response) = seen(remote)
            assertEquals("http://core-api:8080/auth/login/discord", request.requestURL.toString(), remote)
            assertEquals(remote, request.remoteAddr)
            assertNull(request.getHeader("X-Forwarded-Host"), remote)
            assertNull(request.getHeader("X-Forwarded-For"), remote)
            assertEquals("/auth/done", response.redirectedUrl, remote)
        }
    }

    @Test
    fun `no trusted proxies trusts nobody`() {
        val request =
            MockHttpServletRequest("GET", "/").apply {
                remoteAddr = "127.0.0.1"
                addHeader("X-Forwarded-Host", "evil.example")
            }
        lateinit var inner: HttpServletRequest
        TrustedForwardedHeaderFilter(
            emptyList(),
        ).doFilter(request, MockHttpServletResponse()) { req, _ -> inner = req as HttpServletRequest }
        assertEquals("localhost", inner.serverName)
    }

    @Test
    fun `keywords expand and anything else is rejected without a DNS lookup`() {
        assertEquals(
            listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "fc00::/7"),
            TrustedForwardedHeaderFilter.expand(" UniqueLocal "),
        )
        assertEquals(listOf("10.0.0.1"), TrustedForwardedHeaderFilter.expand("10.0.0.1"))
        assertEquals(listOf("fd00::/8"), TrustedForwardedHeaderFilter.expand("FD00::/8"))
        for (bad in listOf("bff", "cafe", "bff.internal", "10.0.0.0/8; drop", "")) {
            assertThrows<IllegalArgumentException> { TrustedForwardedHeaderFilter.expand(bad) }
        }
    }
}
