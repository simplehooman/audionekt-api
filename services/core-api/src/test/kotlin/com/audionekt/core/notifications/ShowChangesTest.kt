package com.audionekt.core.notifications

import com.audionekt.core.EventSchemas
import com.audionekt.core.notifications.api.NotificationKind
import com.audionekt.core.notifications.internal.InvalidEventException
import com.audionekt.core.notifications.internal.ShowChanges
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ShowChangesTest {
    private val dir = Path.of(requireNotNull(System.getProperty("audionekt.events.schema-dir")))
    private val json = JsonMapper()
    private val updated = (dir / "examples/show.updated.v1.json").readText()
    private val cancelled = (dir / "examples/show.cancelled.v1.json").readText()

    private operator fun Path.div(other: String): Path = resolve(other)

    private fun edit(
        body: String,
        fn: (ObjectNode) -> Unit,
    ): String = (json.readTree(body) as ObjectNode).also(fn).toString()

    private fun ObjectNode.data() = this["data"] as ObjectNode

    private fun changes(
        body: String,
        changes: String,
    ) = edit(body) { it.data().set("changes", json.readTree(changes)) }

    private val status = """"status":{"from":"scheduled","to":"postponed"}"""
    private val startsAt = """"starts_at":{"from":"2026-12-20T02:00:00Z","to":"2026-12-21T02:00:00-06:00"}"""

    private fun cases(): Map<String, String> {
        val files =
            Files.list(dir / "invalid").use { s -> s.toList() }.filter { it.name.startsWith("show.") || it.name.startsWith("envelope.") } +
                Files.list(dir / "examples").use { s -> s.toList() }.filter { it.name.startsWith("show.") }
        return files.associate { "${it.parent.name}/${it.name}" to it.readText() } +
            mapOf(
                "status only" to changes(updated, "{$status}"),
                "start time only" to changes(updated, "{$startsAt}"),
                "status and start time" to changes(updated, "{$status,$startsAt}"),
                "cancelled with start time" to changes(cancelled, """{"status":{"from":"postponed","to":"cancelled"},$startsAt}"""),
                "user show, null venue" to edit(updated) { it.data().put("source", "user").putNull("venue_id") },
                "not JSON" to "{\"id\":",
                "array" to "[]",
                "no changes" to changes(updated, "{}"),
                "updated to cancelled" to changes(updated, """{"status":{"from":"scheduled","to":"cancelled"}}"""),
                "cancelled without status" to changes(cancelled, "{$startsAt}"),
                "cancelled to scheduled" to changes(cancelled, """{"status":{"from":"cancelled","to":"scheduled"}}"""),
                "unknown status" to changes(updated, """{"status":{"from":"scheduled","to":"soldout"}}"""),
                "status missing from" to changes(updated, """{"status":{"to":"postponed"}}"""),
                "extra change field" to changes(updated, """{"name":{"from":"a","to":"b"}}"""),
                "extra field in a change" to changes(updated, """{"status":{"from":"scheduled","to":"postponed","at":"x"}}"""),
                "bad start time" to changes(updated, """{"starts_at":{"from":"yesterday","to":"2026-12-21T02:00:00Z"}}"""),
                "location in data" to edit(updated) { it.data().put("lat", 41.9) },
                "no venue_id" to edit(updated) { it.data().remove("venue_id") },
                "no source" to edit(updated) { it.data().remove("source") },
                "bad source" to edit(updated) { it.data().put("source", "osm") },
                "bad show id" to edit(updated) { it.data().put("show_id", "42") },
                "no data" to edit(updated) { it.remove("data") },
                "version 2" to edit(updated) { it.put("version", 2) },
                "string version" to edit(updated) { it.put("version", "1") },
                "bad producer" to edit(updated) { it.put("producer", "bff") },
                "bad event id" to edit(updated) { it.put("id", "x") },
                "no occurred_at" to edit(updated) { it.remove("occurred_at") },
                "bad occurred_at" to edit(updated) { it.put("occurred_at", "2026-12-12") },
                "show.created" to (dir / "examples/show.created.v1.json").readText(),
            )
    }

    /** Valid means: type is show.updated or show.cancelled and the schema accepts it. */
    private fun schemaValid(body: String): Boolean {
        val type = runCatching { json.readTree(body)["type"]?.asString() }.getOrNull()
        return type in setOf("show.updated", "show.cancelled") && EventSchemas.errors(type!!, 1, body).isEmpty()
    }

    @TestFactory
    fun `parse accepts exactly what the show updated and show cancelled schemas accept`() =
        cases().map { (name, body) ->
            DynamicTest.dynamicTest(name) {
                val parsed = runCatching { ShowChanges.parse(body.toByteArray()) }
                parsed.exceptionOrNull()?.let { assert(it is InvalidEventException) { "unexpected $it" } }
                assertEquals(schemaValid(body), parsed.isSuccess, "$name: ${parsed.exceptionOrNull()?.message}\n$body")
            }
        }

    @Test
    fun `cancellation wins over a reschedule and a status-only update notifies nobody`() {
        assertEquals(NotificationKind.SHOW_CANCELLED, ShowChanges.parse(cases().getValue("cancelled with start time").toByteArray()).kind)
        assertEquals(NotificationKind.SHOW_RESCHEDULED, ShowChanges.parse(cases().getValue("status and start time").toByteArray()).kind)
        assertNull(ShowChanges.parse(cases().getValue("status only").toByteArray()).kind)
        val change = ShowChanges.parse(cancelled.toByteArray())
        val envelope = json.readTree(cancelled)
        assertEquals(UUID.fromString(envelope["id"].asString()), change.eventId)
        assertEquals(UUID.fromString(envelope["data"]["show_id"].asString()), change.showId)
    }

    @Test
    fun `errors name every problem`() {
        val e =
            assertThrows<InvalidEventException> {
                ShowChanges.parse(
                    edit(updated) { it.put("version", 2).put("producer", "bff") }.toByteArray(),
                )
            }
        assert("version" in e.message!! && "producer" in e.message!!) { e.message!! }
    }
}
