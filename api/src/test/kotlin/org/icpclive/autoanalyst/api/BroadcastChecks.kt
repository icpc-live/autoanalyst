package org.icpclive.autoanalyst.api

import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.icpclive.autoanalyst.client.AutoAnalystClient
import org.icpclive.autoanalyst.model.v1.CommentaryPriority
import org.icpclive.autoanalyst.model.v1.NoteWrite
import org.icpclive.cds.CommentaryMessagesUpdate
import org.icpclive.cds.settings.CDSSettings
import org.icpclive.cds.settings.fromFile
import org.icpclive.cds.settings.toFlow
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

// Start, finish, first solve, two rank changes, two milestones and a rejection.
internal const val REFERENCE_COMMENTARY_COUNT = 8

internal class BroadcastChecks(port: Int, private val directory: Path) {
    private val base = "http://127.0.0.1:$port/api"
    private val events = mutableListOf<JsonObject>()
    private val request = Json.decodeFromJsonElement<NoteWrite>(fixture("note-write"))

    private fun connection(path: String, method: String = "GET") = (URI("$base/contests/contest$path").toURL().openConnection() as HttpURLConnection).apply {
        connectTimeout = 2000
        readTimeout = 5000
        requestMethod = method
    }

    private fun read(path: String) = connection(path).inputStream.bufferedReader().use { Json.parseToJsonElement(it.readText()) }

    private fun stream(query: String = ""): BufferedReader {
        val response = connection("/event-feed$query")
        assertEquals(200, response.responseCode)
        assertEquals("application/x-ndjson", response.contentType.substringBefore(';'))
        return response.inputStream.bufferedReader()
    }

    private val JsonObject.token get() = getValue("token").jsonPrimitive.content
    private val JsonObject.data get() = getValue("data").jsonObject

    private fun BufferedReader.nextEvent() = parseEvent(generateSequence { readLine() }.first { it.isNotBlank() })

    private fun parseEvent(line: String): JsonObject {
        val event = Json.parseToJsonElement(line).jsonObject
        assertEquals(setOf("type", "id", "data", "token"), event.keys)
        assertEquals(JsonPrimitive("commentary"), event["type"])
        assertEquals(event["id"], event.data["id"])
        assertTrue(event.token.isNotBlank())
        val allowed = setOf("id", "time", "contest_time", "message", "tags", "source_id", "team_ids", "problem_ids", "submission_ids")
        assertEquals(JsonNull, event.data["source_id"])
        assertTrue(event.data.keys.all { it in allowed }, line)
        return event
    }

    fun replayedMessages(): Map<Long, List<String>> = stream().use { reader ->
        // The local server ends the committed prefix with a blank line.
        reader.lineSequence().takeWhile { it.isNotBlank() }.map(::parseEvent).groupBy(
            { it.data.getValue("id").jsonPrimitive.content.toLong() },
            { it.data.getValue("message").jsonPrimitive.content },
        )
    }

    fun replay(after: String? = null): List<JsonObject> = stream(after?.let { "?since_token=$it" }.orEmpty()).use { reader ->
        reader.lineSequence().takeWhile { it.isNotBlank() }.map(::parseEvent).toList()
    }

    suspend fun verifyLive(client: AutoAnalystClient) {
        for (query in listOf("", "unknown", "%00", "1", "x&since_token=y")) {
            val response = connection("/event-feed?since_token=$query")
            assertEquals(400, response.responseCode)
            response.disconnect()
        }
        for (path in listOf("/commentary/missing", "/commentary/01", "/commentary/999", "/scoreboard", "/teams", "/analysis-feed")) {
            val response = connection(path)
            assertEquals(404, response.responseCode)
            response.disconnect()
        }
        val post = connection("/commentary", "POST")
        assertTrue(post.responseCode in listOf(404, 405))
        post.disconnect()

        val id = stream().use { reader ->
            repeat(REFERENCE_COMMENTARY_COUNT) { events.add(reader.nextEvent()) }
            assertEquals(events.map { it.data }, read("/commentary").jsonArray.toList())
            val firstSolve = events.single { "first team to solve" in it.data.getValue("message").jsonPrimitive.content }
            assertEquals(Json.parseToJsonElement("""["102"]"""), firstSolve.data["submission_ids"])
            val created = client.createNote("practice", request)
            assertEquals(created, client.createNote("practice", request))
            val note = reader.nextEvent()
            events.add(note)
            // The native serializer renders absolute time in the server's local offset.
            val time = Instant.parse(note.data.getValue("time").jsonPrimitive.content)
            val data = JsonObject(note.data + ("time" to JsonPrimitive(time.toString())))
            assertEquals(fixture("external-note"), JsonObject(note + ("token" to JsonPrimitive("example-token")) + ("data" to data)))
            assertEquals(note.data, read("/commentary/${created.id}"))
            val priority = request.copy(requestId = "priority", expectedRevision = 1, note = checkNotNull(request.note).copy(priority = CommentaryPriority.BREAKING))
            client.reviseNote("practice", created.id, priority)
            assertEquals(note.data, read("/commentary/${created.id}"))
            verifyNativeCorrection(client, created.id)
            val corrected = reader.nextEvent()
            events.add(corrected)
            assertEquals(note["id"], corrected["id"])
            assertEquals(JsonPrimitive("Correction. This commentary has been withdrawn."), corrected.data["message"])
            assertEquals(note.data["submission_ids"], corrected.data["submission_ids"])
            assertEquals(corrected.data, read("/commentary/${created.id}"))
            assertEquals(events.take(REFERENCE_COMMENTARY_COUNT).map { it.data } + corrected.data, read("/commentary").jsonArray.toList())
            created.id
        }
        // An idle connection at the current head must accept future events.
        stream("?since_token=${events.last().token}").use { reader ->
            client.reviseNote("practice", id, request.copy(requestId = "restore", expectedRevision = 3))
            val restored = reader.nextEvent()
            assertEquals(events[REFERENCE_COMMENTARY_COUNT].data, restored.data)
            events.add(restored)
        }
        assertEquals(events.size, events.map { it.token }.distinct().size)
    }

    private suspend fun verifyNativeCorrection(client: AutoAnalystClient, id: Long) {
        val settings = directory.resolve("broadcast.json")
        settings.writeText("""{"type":"clics","feeds":[{"source":"$base","contestId":"contest","feedVersion":"2023_06"}]}""")
        val consumer = CDSSettings.fromFile(settings) { error("Unexpected credentials") }
        var seen = false
        withTimeout(12000) {
            consumer.toFlow().filterIsInstance<CommentaryMessagesUpdate>().first { update ->
                val item = update.message
                if (item.id.value != id.toString()) return@first false
                assertEquals(listOf("102"), item.runIds.map { it.value })
                assertEquals(listOf("2"), item.teamIds.map { it.value })
                if (!seen) {
                    assertEquals("Watch {team:2} on {problem:bridges}", item.message)
                    seen = true
                    client.reviseNote("practice", id, NoteWrite("withdraw", "Ada", null, 2))
                    false
                } else {
                    assertEquals("Correction. This commentary has been withdrawn.", item.message)
                    true
                }
            }
        }
    }

    fun verifyAutomaticCorrection(displacedId: Long, replacementId: Long) {
        val current = read("/commentary").jsonArray.map { it.jsonObject }.associateBy { it.getValue("id").jsonPrimitive.content }
        val displaced = current.getValue(displacedId.toString())
        val replacement = current.getValue(replacementId.toString())
        assertEquals(JsonPrimitive("Correction. This commentary has been withdrawn."), displaced["message"])
        assertEquals(Json.parseToJsonElement("""["102"]"""), displaced["submission_ids"])
        assertEquals(Json.parseToJsonElement("""["101"]"""), replacement["submission_ids"])
        assertTrue("first team to solve" in replacement.getValue("message").jsonPrimitive.content)
    }

    fun verifyRestart() {
        // Retrying the same cursor can redeliver the same suffix, with stable tokens.
        repeat(2) {
            stream("?since_token=${events[REFERENCE_COMMENTARY_COUNT].token}").use { reader ->
                assertEquals(events.takeLast(2), List(2) { reader.nextEvent() })
            }
        }
        stream().use { reader ->
            assertEquals(events, List(events.size) { reader.nextEvent() })
            assertEquals("", reader.readLine())
        }
        assertEquals(events.last().data, read("/commentary/${events.last().getValue("id").jsonPrimitive.content}"))
    }
}
