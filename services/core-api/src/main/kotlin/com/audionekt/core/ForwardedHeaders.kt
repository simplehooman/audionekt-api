package com.audionekt.core

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.security.web.util.matcher.IpAddressMatcher
import org.springframework.web.filter.ForwardedHeaderFilter
import org.springframework.web.filter.OncePerRequestFilter

/** Proxies whose `Forwarded` / `X-Forwarded-*` headers are trusted, bound from `audionekt.proxy.*`. */
@ConfigurationProperties("audionekt.proxy")
data class ProxyProperties(
    /** IPs, CIDRs, or `loopback`, `linklocal`, `uniquelocal` (as in the BFF). Empty: trust no proxy. */
    val trusted: List<String> = emptyList(),
)

/**
 * Applies forwarded headers (host, proto, port, prefix, client IP) only on requests from a trusted
 * proxy, the BFF; from anyone else they are stripped, so URLs Spring builds from the request and
 * relative redirects can't be pointed at another host.
 */
class TrustedForwardedHeaderFilter(
    trusted: List<String>,
) : OncePerRequestFilter() {
    private val matchers = trusted.flatMap(::expand).map(::IpAddressMatcher)
    private val apply = ForwardedHeaderFilter()
    private val strip = ForwardedHeaderFilter().apply { setRemoveOnly(true) }

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        val remote = request.remoteAddr
        val filter = if (remote != null && matchers.any { it.matches(remote) }) apply else strip
        filter.doFilter(request, response, chain)
    }

    // Forwarded headers come on every request from the BFF, including async and error dispatches.
    override fun shouldNotFilterAsyncDispatch() = false

    override fun shouldNotFilterErrorDispatch() = false

    companion object {
        private val IPV4 = Regex("""^\d{1,3}(\.\d{1,3}){3}(/\d{1,2})?$""")
        private val IPV6 = Regex("""^[0-9a-f.]*:[0-9a-f:.]*(/\d{1,3})?$""")

        private val KEYWORDS =
            mapOf(
                "loopback" to listOf("127.0.0.0/8", "::1/128"),
                "linklocal" to listOf("169.254.0.0/16", "fe80::/10"),
                "uniquelocal" to listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "fc00::/7"),
            )

        /** [entry] as CIDRs; rejects anything that isn't an IP literal, a CIDR or a keyword (no DNS lookups). */
        fun expand(entry: String): List<String> {
            val value = entry.trim().lowercase()
            KEYWORDS[value]?.let { return it }
            require(
                IPV4.matches(value) || IPV6.matches(value),
            ) { "audionekt.proxy.trusted: '$entry' is not an IP, CIDR or one of ${KEYWORDS.keys}" }
            return listOf(value)
        }
    }
}

/** Registers [TrustedForwardedHeaderFilter] ahead of Spring Security, as Boot's own forwarded-header filter would be. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ProxyProperties::class)
class ForwardedHeadersConfig {
    @Bean
    fun trustedForwardedHeaderFilter(properties: ProxyProperties): FilterRegistrationBean<TrustedForwardedHeaderFilter> =
        FilterRegistrationBean(TrustedForwardedHeaderFilter(properties.trusted.filter { it.isNotBlank() })).apply {
            order = Ordered.HIGHEST_PRECEDENCE
        }
}
