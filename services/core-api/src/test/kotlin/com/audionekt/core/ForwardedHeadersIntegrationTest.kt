package com.audionekt.core

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.support.ServletUriComponentsBuilder

/** The app wires [TrustedForwardedHeaderFilter] in front of every request, including Spring Security's. */
@TestPropertySource(properties = ["audionekt.proxy.trusted=10.1.0.0/16"])
@Import(ForwardedHeadersIntegrationTest.Echo::class)
class ForwardedHeadersIntegrationTest : IntegrationTest() {
    @Autowired
    lateinit var mockMvc: MockMvc

    /** A public GET route that redirects relative to the request URL it was given. */
    @TestConfiguration(proxyBeanMethods = false)
    @RestController
    class Echo {
        @GetMapping("/places/forwarded-echo")
        fun echo(
            request: HttpServletRequest,
            response: HttpServletResponse,
        ) {
            response.setHeader("X-Client", request.remoteAddr)
            response.sendRedirect(ServletUriComponentsBuilder.fromCurrentRequest().replacePath("/auth/done").toUriString())
        }
    }

    private fun from(remote: String) =
        mockMvc.get("/places/forwarded-echo") {
            with {
                it.remoteAddr = remote
                it
            }
            header("X-Forwarded-Host", "audionekt.localhost")
            header("X-Forwarded-Proto", "https")
            header("X-Forwarded-For", "203.0.113.7")
        }

    @Test
    fun `redirects built from a BFF request use the forwarded host`() {
        from("10.1.0.9").andExpect {
            redirectedUrl("https://audionekt.localhost/auth/done")
            header { string("X-Client", "203.0.113.7") }
        }
    }

    @Test
    fun `forwarded headers from anyone else are ignored`() {
        from("192.168.0.9").andExpect {
            redirectedUrl("http://localhost/auth/done")
            header { string("X-Client", "192.168.0.9") }
        }
    }
}
