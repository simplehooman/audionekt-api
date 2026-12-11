package com.audionekt.core.users.internal

import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.core.userdetails.UserDetailsService
import org.springframework.security.core.userdetails.UsernameNotFoundException
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.HttpStatusEntryPoint
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter
import org.springframework.security.web.context.HttpSessionSecurityContextRepository
import org.springframework.security.web.context.SecurityContextRepository
import org.springframework.session.web.http.CookieSerializer
import org.springframework.session.web.http.DefaultCookieSerializer
import tools.jackson.databind.ObjectMapper

/** Spring Security and Spring Session configuration for opaque cookie sessions and CSRF enforcement. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AuthProperties::class)
class SecurityConfig {
    @Bean
    fun securityContextRepository(): SecurityContextRepository = HttpSessionSecurityContextRepository()

    @Bean
    fun cookieSerializer(authProperties: AuthProperties): CookieSerializer =
        DefaultCookieSerializer().apply {
            setCookieName("AUDIONEKT_SESSION")
            setUseHttpOnlyCookie(true)
            setSameSite("Lax")
            setUseSecureCookie(authProperties.cookieSecure)
            setCookiePath("/")
        }

    /** No password-based users (ADR-0006); prevents Spring Boot from generating a default dev password. */
    @Bean
    fun userDetailsService(): UserDetailsService = UserDetailsService { throw UsernameNotFoundException(it) }

    @Bean
    fun securityFilterChain(
        http: HttpSecurity,
        securityContextRepository: SecurityContextRepository,
        objectMapper: ObjectMapper,
        clientRegistrationRepository: ClientRegistrationRepository,
        oauthUserService: OAuthLoginUserService,
        sessionSignIn: SessionSignIn,
        oauthProperties: OAuthProperties,
    ): SecurityFilterChain =
        http
            // No CORS headers: browsers talk only to the BFF (ADR-0006).
            .cors { it.disable() }
            // State-changing requests are guarded by X-Audionekt-Client: bff (ADR-0006).
            .csrf { it.disable() }
            .httpBasic { it.disable() }
            .formLogin { it.disable() }
            .logout { it.disable() }
            .requestCache { it.disable() }
            .securityContext { it.securityContextRepository(securityContextRepository) }
            .oauth2Login { login ->
                login
                    .clientRegistrationRepository(clientRegistrationRepository)
                    .authorizedClientRepository(NoAuthorizedClients)
                    // A custom login page turns off Spring's generated one; nothing serves it.
                    .loginPage(EnabledProviders.LOGIN_BASE_URI)
                    .authorizationEndpoint {
                        it
                            .baseUri(EnabledProviders.LOGIN_BASE_URI)
                            .authorizationRequestResolver(EnabledProvidersAuthorizationRequestResolver(clientRegistrationRepository))
                    }.redirectionEndpoint { it.baseUri("${EnabledProviders.CALLBACK_BASE_URI}/*") }
                    .userInfoEndpoint { it.userService(oauthUserService) }
                    .successHandler(OAuthLoginSuccessHandler(sessionSignIn, oauthProperties))
                    .failureHandler(OAuthLoginFailureHandler(oauthProperties))
            }.exceptionHandling {
                it.authenticationEntryPoint(HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED))
            }.addFilterBefore(
                BffClientHeaderFilter(objectMapper),
                UsernamePasswordAuthenticationFilter::class.java,
            ).authorizeHttpRequests { auth ->
                auth
                    .requestMatchers("/actuator/**", "/v3/api-docs", "/v3/api-docs/**")
                    .permitAll()
                    .requestMatchers(HttpMethod.GET, "/places/**", "/metros/**", "/venues/**", "/shows/**", "/users", "/users/**")
                    .permitAll()
                    .requestMatchers(HttpMethod.GET, "/auth/login/*", "/auth/callback/*")
                    .permitAll()
                    .requestMatchers(HttpMethod.POST, "/auth/dev-login", "/auth/logout")
                    .permitAll()
                    .requestMatchers("/me", "/me/**")
                    .authenticated()
                    .anyRequest()
                    .authenticated()
            }.build()
}
