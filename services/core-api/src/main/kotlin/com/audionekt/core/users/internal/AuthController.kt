package com.audionekt.core.users.internal

import com.audionekt.core.users.api.UserLink
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.context.SecurityContextRepository
import org.springframework.web.ErrorResponseException
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import java.time.OffsetDateTime
import java.util.UUID

data class MeResponse(
    val id: UUID,
    val handle: String,
    val displayName: String,
    val bio: String?,
    val avatarUrl: String?,
    val genres: List<String>,
    val roles: List<String>,
    val links: List<UserLink>,
    val homeMetroId: UUID?,
    val isAdmin: Boolean,
    val createdAt: OffsetDateTime,
)

data class DevLoginRequest(
    val handle: String,
)

@RestController
@Tag(name = "auth")
class AuthController(
    private val users: UsersService,
    private val authProperties: AuthProperties,
    private val securityContextRepository: SecurityContextRepository,
) {
    @GetMapping("/me")
    @Operation(summary = "The currently signed-in user")
    fun me(): MeResponse = users.requireCurrentUserRecord().toMeResponse()

    @PostMapping("/auth/logout")
    @Operation(summary = "Invalidate the current session")
    fun logout(request: HttpServletRequest): ResponseEntity<Void> {
        request.getSession(false)?.invalidate()
        SecurityContextHolder.clearContext()
        return ResponseEntity.noContent().build()
    }

    @PostMapping("/auth/dev-login")
    @Operation(summary = "Local-only development login; creates or reuses a user and starts a session")
    fun devLogin(
        @RequestBody body: DevLoginRequest,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): MeResponse {
        if (!authProperties.devLogin) {
            throw ErrorResponseException(
                HttpStatus.NOT_FOUND,
                ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "Dev login is disabled"),
                null,
            )
        }
        val user = users.devLogin(body.handle)
        val authorities =
            buildList {
                add(SimpleGrantedAuthority("ROLE_USER"))
                if (user.isAdmin) add(SimpleGrantedAuthority("ROLE_ADMIN"))
            }
        val authentication =
            UsernamePasswordAuthenticationToken.authenticated(
                AuthenticatedUser(user.id),
                null,
                authorities,
            )
        val context = SecurityContextHolder.createEmptyContext().apply { this.authentication = authentication }
        SecurityContextHolder.setContext(context)
        // Force session creation before saving the SecurityContext into Spring Session JDBC.
        request.getSession(true)
        securityContextRepository.saveContext(context, request, response)
        return user.toMeResponse()
    }

    private fun UserRecord.toMeResponse(): MeResponse =
        MeResponse(
            id = id,
            handle = handle,
            displayName = displayName,
            bio = bio,
            avatarUrl = avatarUrl,
            genres = genres,
            roles = roles,
            links = links,
            homeMetroId = homeMetroId,
            isAdmin = isAdmin,
            createdAt = createdAt,
        )
}
