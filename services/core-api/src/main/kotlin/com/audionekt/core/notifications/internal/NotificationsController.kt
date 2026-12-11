package com.audionekt.core.notifications.internal

import com.audionekt.core.places.api.Limit
import com.audionekt.core.places.api.Page
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@Tag(name = "notifications")
class NotificationsController(
    private val notifications: NotificationsService,
) {
    @GetMapping("/me/notifications")
    @Operation(summary = "My notifications, newest first")
    fun list(
        @Parameter(description = "1 to 200, default 50") @RequestParam(required = false) limit: Int?,
        @Parameter(description = "next_cursor of the previous page") @RequestParam(required = false) cursor: String?,
    ): Page<Notification> = notifications.list(cursor, Limit.of(limit))

    @GetMapping("/me/notifications/unread-count")
    @Operation(summary = "How many of my notifications are unread")
    fun unreadCount(): UnreadCount = notifications.unreadCount()

    @PostMapping("/me/notifications/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Mark one of my notifications read (idempotent); 404 if it isn't mine")
    fun markRead(
        @PathVariable id: UUID,
    ) = notifications.markRead(id)

    @PostMapping("/me/notifications/read-all")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Mark all my notifications read")
    fun markAllRead() = notifications.markAllRead()
}
