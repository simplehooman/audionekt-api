package com.audionekt.core.users.internal

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ProblemDetail
import org.springframework.web.filter.OncePerRequestFilter
import tools.jackson.databind.ObjectMapper

/**
 * CSRF defense-in-depth for the core API (ADR-0006): every state-changing request must carry
 * `X-Audionekt-Client: bff`. Because the core API sends no CORS headers, a browser on another
 * origin cannot attach this custom header.
 */
class BffClientHeaderFilter(
    private val objectMapper: ObjectMapper,
) : OncePerRequestFilter() {
    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        if (request.method.uppercase() !in SAFE_METHODS && request.getHeader(HEADER_NAME) != EXPECTED_VALUE) {
            val problem =
                ProblemDetail.forStatusAndDetail(
                    HttpStatus.FORBIDDEN,
                    "Missing or invalid $HEADER_NAME header",
                )
            response.status = HttpStatus.FORBIDDEN.value()
            response.contentType = MediaType.APPLICATION_PROBLEM_JSON_VALUE
            objectMapper.writeValue(response.outputStream, problem)
            return
        }
        filterChain.doFilter(request, response)
    }

    companion object {
        const val HEADER_NAME = "X-Audionekt-Client"
        const val EXPECTED_VALUE = "bff"
        private val SAFE_METHODS = setOf("GET", "HEAD", "OPTIONS", "TRACE")
    }
}
