package com.audionekt.core.social.internal

import com.audionekt.core.places.api.InvalidParameterException
import com.audionekt.core.places.api.Limit
import com.audionekt.core.places.api.Page
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** Body of `POST /friends/requests` and `POST /blocks`. */
data class TargetUser(
    /** The user to send a request to, or to block. */
    val userId: UUID,
)

@RestController
@Tag(name = "social")
class SocialController(
    private val social: SocialService,
) {
    @PostMapping("/friends/requests")
    @Operation(
        summary = "Send a friend request",
        description =
            "201 with the new request. If that user already sent you one, this accepts it instead: 200 with the " +
                "friendship. 404 for unknown users and users who blocked you; 409 if you blocked them, are already " +
                "friends or already sent a request.",
        responses = [
            ApiResponse(responseCode = "201", description = "Request sent"),
            ApiResponse(responseCode = "200", description = "Their pending request accepted"),
        ],
    )
    fun request(
        @RequestBody body: TargetUser,
    ): ResponseEntity<FriendshipView> {
        val outcome = social.request(body.userId)
        return ResponseEntity.status(if (outcome.created) HttpStatus.CREATED else HttpStatus.OK).body(outcome.friendship)
    }

    @PostMapping("/friends/requests/{id}/accept")
    @Operation(summary = "Accept a friend request you received")
    fun accept(
        @PathVariable id: UUID,
    ): FriendshipView = social.accept(id)

    @PostMapping("/friends/requests/{id}/decline")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Decline a friend request you received")
    fun decline(
        @PathVariable id: UUID,
    ) = social.decline(id)

    @DeleteMapping("/friends/requests/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Cancel a friend request you sent")
    fun cancel(
        @PathVariable id: UUID,
    ) = social.cancel(id)

    @DeleteMapping("/friends/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Unfriend a user")
    fun unfriend(
        @PathVariable userId: UUID,
    ) = social.unfriend(userId)

    @GetMapping("/friends")
    @Operation(summary = "Your friends, most recent first")
    fun friends(
        @RequestParam(required = false) limit: Int?,
        @RequestParam(required = false) cursor: String?,
    ): Page<Friend> = social.friends(Limit.of(limit), cursor)

    @GetMapping("/friends/requests")
    @Operation(summary = "Your pending friend requests, newest first")
    fun requests(
        @Parameter(schema = Schema(allowableValues = ["incoming", "outgoing"], defaultValue = "incoming"))
        @RequestParam(required = false) direction: String?,
        @RequestParam(required = false) limit: Int?,
        @RequestParam(required = false) cursor: String?,
    ): Page<FriendRequest> {
        val incoming =
            when (direction ?: "incoming") {
                "incoming" -> true
                "outgoing" -> false
                else -> throw InvalidParameterException("direction", "direction must be incoming or outgoing")
            }
        return social.requests(incoming, Limit.of(limit), cursor)
    }

    @PostMapping("/blocks")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(
        summary = "Block a user",
        description =
            "Ends any friendship or pending request between you, either way, and stops new ones. To them, you " +
                "become invisible. Blocking an already-blocked user is a no-op.",
    )
    fun block(
        @RequestBody body: TargetUser,
    ) = social.block(body.userId)

    @DeleteMapping("/blocks/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Unblock a user")
    fun unblock(
        @PathVariable userId: UUID,
    ) = social.unblock(userId)

    @GetMapping("/blocks")
    @Operation(summary = "Users you blocked, most recent first")
    fun blocks(
        @RequestParam(required = false) limit: Int?,
        @RequestParam(required = false) cursor: String?,
    ): Page<BlockedUser> = social.blocks(Limit.of(limit), cursor)
}
