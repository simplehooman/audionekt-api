package com.audionekt.core.users.internal

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpHeaders
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.Authentication
import org.springframework.security.core.AuthenticationException
import org.springframework.security.core.GrantedAuthority
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient
import org.springframework.security.oauth2.client.registration.ClientRegistration
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository
import org.springframework.security.oauth2.core.AuthorizationGrantType
import org.springframework.security.oauth2.core.ClientAuthenticationMethod
import org.springframework.security.oauth2.core.OAuth2AuthenticationException
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames
import org.springframework.security.oauth2.core.user.OAuth2User
import org.springframework.security.web.authentication.AuthenticationFailureHandler
import org.springframework.security.web.authentication.AuthenticationSuccessHandler
import org.springframework.security.web.context.SecurityContextRepository
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import org.springframework.web.util.UriComponentsBuilder
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.io.Serializable
import java.util.UUID

// Discord and Twitch sign-in (ADR-0006) through Spring Security's OAuth2 client:
//   GET /auth/login/{provider}     -> redirect to the provider (Spring's `state` check stays on)
//   GET /auth/callback/{provider}  -> exchange the code, sign in or link, redirect to AUTH_SUCCESS_REDIRECT
// Provider access tokens are used once to read the profile and never stored.

/** Sign-in configuration bound from `audionekt.oauth.*`. */
@ConfigurationProperties("audionekt.oauth")
data class OAuthProperties(
    /** Origin the browser uses for the `/auth` routes (the BFF, which proxies them); redirect URIs are built from it. */
    val publicBaseUrl: String = "http://localhost:4000",
    /** Where the browser lands after signing in; failures add an `auth_error` query parameter. */
    val successRedirect: String = "http://localhost:3000/",
    /** Discord OAuth2 app. */
    val discord: OAuthClientProperties = OAuthClientProperties(),
    /** Twitch OAuth2 app. */
    val twitch: OAuthClientProperties = OAuthClientProperties(),
) {
    fun client(provider: OAuthProvider): OAuthClientProperties =
        when (provider) {
            OAuthProvider.DISCORD -> discord
            OAuthProvider.TWITCH -> twitch
        }
}

/** One provider's OAuth2 app. Without both a client id and secret the provider is disabled. */
data class OAuthClientProperties(
    /** OAuth2 client id. */
    val clientId: String = "",
    /** OAuth2 client secret. */
    val clientSecret: String = "",
    /** Overrides the provider's authorization endpoint (tests point it at a mock provider). */
    val authorizationUri: String = "",
    /** Overrides the provider's token endpoint. */
    val tokenUri: String = "",
    /** Overrides the provider's user-info endpoint. */
    val userInfoUri: String = "",
) {
    val enabled: Boolean get() = clientId.isNotBlank() && clientSecret.isNotBlank()
}

/** The supported sign-in providers and their OAuth2 endpoints. */
enum class OAuthProvider(
    /** Registration id, used in `/auth/login/{id}` and as `identities.provider`. */
    val id: String,
    val clientName: String,
    val authorizationUri: String,
    val tokenUri: String,
    val userInfoUri: String,
    val scopes: List<String>,
    val clientAuthenticationMethod: ClientAuthenticationMethod,
) {
    /** `identify` for the profile, `connections` for linked accounts on other platforms. No email. */
    DISCORD(
        "discord",
        "Discord",
        "https://discord.com/oauth2/authorize",
        "https://discord.com/api/oauth2/token",
        "https://discord.com/api/users/@me",
        listOf("identify", "connections"),
        ClientAuthenticationMethod.CLIENT_SECRET_BASIC,
    ),

    /** No scope: the Helix users endpoint returns the public profile without one (and no email). */
    TWITCH(
        "twitch",
        "Twitch",
        "https://id.twitch.tv/oauth2/authorize",
        "https://id.twitch.tv/oauth2/token",
        "https://api.twitch.tv/helix/users",
        emptyList(),
        ClientAuthenticationMethod.CLIENT_SECRET_POST,
    ),
    ;

    companion object {
        fun of(id: String): OAuthProvider = entries.first { it.id == id }
    }
}

/** The profile a provider reports at sign-in. */
data class ProviderProfile(
    /** Provider id (`discord`, `twitch`). */
    val provider: String,
    /** Stable account id at the provider. */
    val providerUserId: String,
    /** Provider username, the seed for a new user's handle. */
    val username: String,
    /** Provider display name, if any. */
    val displayName: String?,
    /** Provider avatar URL, if any. */
    val avatarUrl: String?,
    /** Verified linked accounts (Discord only); null when the provider has none to report. */
    val connections: List<ProviderConnection>?,
)

/** A provider identity already linked to a different user; never merged. */
class IdentityInUseException(
    provider: String,
) : RuntimeException("This $provider account is already linked to another user")

/** Principal for the moment between the OAuth2 callback and [SessionSignIn]; holds no provider data. */
data class OAuthLoginUser(
    /** Signed-in user. */
    val userId: UUID,
    /** Whether that user is an admin. */
    val isAdmin: Boolean,
) : OAuth2User,
    Serializable {
    override fun getName(): String = userId.toString()

    override fun getAttributes(): Map<String, Any> = mapOf("id" to userId.toString())

    override fun getAuthorities(): Collection<GrantedAuthority> = SessionSignIn.authorities(isAdmin)

    companion object {
        private const val serialVersionUID: Long = 1L
    }
}

/** Only providers with credentials are registered; the rest are disabled. */
class EnabledProviders(
    properties: OAuthProperties,
) : ClientRegistrationRepository {
    private val registrations: Map<String, ClientRegistration> =
        OAuthProvider.entries
            .filter { properties.client(it).enabled }
            .associate { it.id to registration(it, properties) }

    override fun findByRegistrationId(registrationId: String): ClientRegistration? = registrations[registrationId]

    private fun registration(
        provider: OAuthProvider,
        properties: OAuthProperties,
    ): ClientRegistration {
        val client = properties.client(provider)
        return ClientRegistration
            .withRegistrationId(provider.id)
            .clientName(provider.clientName)
            .clientId(client.clientId)
            .clientSecret(client.clientSecret)
            .clientAuthenticationMethod(provider.clientAuthenticationMethod)
            .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .redirectUri("${properties.publicBaseUrl.trimEnd('/')}$CALLBACK_BASE_URI/{registrationId}")
            .scope(provider.scopes)
            .authorizationUri(client.authorizationUri.ifBlank { provider.authorizationUri })
            .tokenUri(client.tokenUri.ifBlank { provider.tokenUri })
            .userInfoUri(client.userInfoUri.ifBlank { provider.userInfoUri })
            .userNameAttributeName("id")
            .build()
    }

    companion object {
        const val LOGIN_BASE_URI = "/auth/login"
        const val CALLBACK_BASE_URI = "/auth/callback"
    }
}

/**
 * Resolves `/auth/login/{provider}` for enabled providers only, so a disabled one falls through to
 * [AuthController.login]'s 404 instead of failing inside Spring Security.
 */
class EnabledProvidersAuthorizationRequestResolver(
    private val providers: ClientRegistrationRepository,
) : OAuth2AuthorizationRequestResolver {
    private val matcher = PathPatternRequestMatcher.withDefaults().matcher("${EnabledProviders.LOGIN_BASE_URI}/{registrationId}")
    private val delegate =
        DefaultOAuth2AuthorizationRequestResolver(providers, EnabledProviders.LOGIN_BASE_URI).apply {
            setAuthorizationRequestCustomizer(::requireScopeParameter)
        }

    override fun resolve(request: HttpServletRequest): OAuth2AuthorizationRequest? {
        val registrationId = matcher.matcher(request).variables["registrationId"] ?: return null
        return resolve(request, registrationId)
    }

    override fun resolve(
        request: HttpServletRequest,
        clientRegistrationId: String,
    ): OAuth2AuthorizationRequest? =
        if (providers.findByRegistrationId(clientRegistrationId) == null) null else delegate.resolve(request, clientRegistrationId)

    /** Twitch requires a `scope` parameter even when no scope is requested. */
    private fun requireScopeParameter(builder: OAuth2AuthorizationRequest.Builder) {
        builder.parameters { params -> params.putIfAbsent(OAuth2ParameterNames.SCOPE, "") }
    }
}

/** Reads the provider profile with the one-time access token, then signs in or links the user. */
@Component
class OAuthLoginUserService(
    private val users: UsersService,
    private val objectMapper: ObjectMapper,
) : OAuth2UserService<OAuth2UserRequest, OAuth2User> {
    private val http = RestClient.create()

    override fun loadUser(request: OAuth2UserRequest): OAuth2User {
        val provider = OAuthProvider.of(request.clientRegistration.registrationId)
        val profile =
            try {
                when (provider) {
                    OAuthProvider.DISCORD -> discordProfile(request)
                    OAuthProvider.TWITCH -> twitchProfile(request)
                }
            } catch (e: RestClientException) {
                throw OAuth2AuthenticationException(
                    OAuth2Error(PROVIDER_ERROR, "Could not read the ${provider.clientName} profile", null),
                    e,
                )
            }
        val signedIn = (SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedUser)?.userId
        val user =
            try {
                users.oauthLogin(profile, signedIn)
            } catch (e: IdentityInUseException) {
                throw OAuth2AuthenticationException(OAuth2Error(IDENTITY_IN_USE, e.message, null), e)
            }
        return OAuthLoginUser(user.id, user.isAdmin)
    }

    private fun discordProfile(request: OAuth2UserRequest): ProviderProfile {
        val userInfoUri = checkNotNull(request.clientRegistration.providerDetails.userInfoEndpoint.uri)
        val me = fetch(userInfoUri, request)
        val id = me.requiredString("id")
        val connections =
            fetch("$userInfoUri/connections", request)
                .filter { it.path("verified").asBoolean(false) }
                .mapNotNull { connection ->
                    val type = connection.string("type") ?: return@mapNotNull null
                    val name = connection.string("name") ?: return@mapNotNull null
                    // Discord: visibility 1 = shown to everyone, 0 = only the user.
                    ProviderConnection(type, name, if (connection.path("visibility").asInt(0) == 1) "public" else "private")
                }
        return ProviderProfile(
            provider = OAuthProvider.DISCORD.id,
            providerUserId = id,
            username = me.requiredString("username"),
            displayName = me.string("global_name"),
            avatarUrl = me.string("avatar")?.let { "$DISCORD_CDN/avatars/$id/$it.png" },
            connections = connections,
        )
    }

    private fun twitchProfile(request: OAuth2UserRequest): ProviderProfile {
        val user =
            fetch(checkNotNull(request.clientRegistration.providerDetails.userInfoEndpoint.uri), request) {
                it.set(TWITCH_CLIENT_ID_HEADER, request.clientRegistration.clientId)
            }.path("data")
                .firstOrNull()
                ?: throw OAuth2AuthenticationException(OAuth2Error(PROVIDER_ERROR, "Twitch returned no user", null))
        return ProviderProfile(
            provider = OAuthProvider.TWITCH.id,
            providerUserId = user.requiredString("id"),
            username = user.requiredString("login"),
            displayName = user.string("display_name"),
            avatarUrl = user.string("profile_image_url"),
            connections = null,
        )
    }

    private fun fetch(
        uri: String,
        request: OAuth2UserRequest,
        headers: (HttpHeaders) -> Unit = {},
    ): JsonNode {
        val body =
            http
                .get()
                .uri(uri)
                .headers {
                    it.setBearerAuth(request.accessToken.tokenValue)
                    headers(it)
                }.retrieve()
                .body(String::class.java)
                .orEmpty()
        return objectMapper.readTree(body)
    }

    private fun JsonNode.string(field: String): String? = get(field)?.takeUnless { it.isNull }?.asString()?.takeIf { it.isNotBlank() }

    private fun JsonNode.requiredString(field: String): String =
        string(field) ?: throw OAuth2AuthenticationException(OAuth2Error(PROVIDER_ERROR, "Provider profile has no '$field'", null))

    companion object {
        const val IDENTITY_IN_USE = "identity_in_use"
        const val PROVIDER_ERROR = "provider_error"
        private const val DISCORD_CDN = "https://cdn.discordapp.com"
        private const val TWITCH_CLIENT_ID_HEADER = "Client-Id"
    }
}

/** Provider tokens are not kept after sign-in, so authorized clients are never stored. */
object NoAuthorizedClients : OAuth2AuthorizedClientRepository {
    override fun <T : OAuth2AuthorizedClient> loadAuthorizedClient(
        clientRegistrationId: String,
        principal: Authentication,
        request: HttpServletRequest,
    ): T? = null

    override fun saveAuthorizedClient(
        authorizedClient: OAuth2AuthorizedClient,
        principal: Authentication,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) = Unit

    override fun removeAuthorizedClient(
        clientRegistrationId: String,
        principal: Authentication,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) = Unit
}

/** Replaces the OAuth2 authentication with the app's session principal, then redirects to the app. */
class OAuthLoginSuccessHandler(
    private val signIn: SessionSignIn,
    private val properties: OAuthProperties,
) : AuthenticationSuccessHandler {
    override fun onAuthenticationSuccess(
        request: HttpServletRequest,
        response: HttpServletResponse,
        authentication: Authentication,
    ) {
        val user = authentication.principal as OAuthLoginUser
        signIn.signIn(user.userId, user.isAdmin, request, response)
        response.sendRedirect(properties.successRedirect)
    }
}

/**
 * Sends the browser back to the app with `auth_error`: `identity_in_use` (already linked to another
 * user), `access_denied` (cancelled at the provider) or `login_failed`.
 */
class OAuthLoginFailureHandler(
    private val properties: OAuthProperties,
) : AuthenticationFailureHandler {
    override fun onAuthenticationFailure(
        request: HttpServletRequest,
        response: HttpServletResponse,
        exception: AuthenticationException,
    ) {
        val code =
            when ((exception as? OAuth2AuthenticationException)?.error?.errorCode) {
                OAuthLoginUserService.IDENTITY_IN_USE -> OAuthLoginUserService.IDENTITY_IN_USE
                "access_denied" -> "access_denied"
                else -> "login_failed"
            }
        val target =
            UriComponentsBuilder
                .fromUriString(properties.successRedirect)
                .replaceQueryParam("auth_error", code)
                .build()
                .toUriString()
        response.sendRedirect(target)
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(OAuthProperties::class)
class OAuthConfig {
    @Bean
    fun clientRegistrationRepository(properties: OAuthProperties): ClientRegistrationRepository = EnabledProviders(properties)
}

/** Stores the signed-in user as the session's security context (Spring Session JDBC). */
@Component
class SessionSignIn(
    private val securityContextRepository: SecurityContextRepository,
) {
    fun signIn(
        userId: UUID,
        isAdmin: Boolean,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val authentication =
            UsernamePasswordAuthenticationToken
                .authenticated(AuthenticatedUser(userId), null, authorities(isAdmin))
        val context = SecurityContextHolder.createEmptyContext().apply { this.authentication = authentication }
        SecurityContextHolder.setContext(context)
        // Force session creation before saving the SecurityContext into Spring Session JDBC.
        request.getSession(true)
        securityContextRepository.saveContext(context, request, response)
    }

    companion object {
        fun authorities(isAdmin: Boolean): List<GrantedAuthority> =
            buildList {
                add(SimpleGrantedAuthority("ROLE_USER"))
                if (isAdmin) add(SimpleGrantedAuthority("ROLE_ADMIN"))
            }
    }
}
