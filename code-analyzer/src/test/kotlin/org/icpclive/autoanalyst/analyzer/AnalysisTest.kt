package org.icpclive.autoanalyst.analyzer

import kotlinx.coroutines.runBlocking
import org.icpclive.autoanalyst.config.CommonConfig
import org.icpclive.autoanalyst.model.v1.EditBatch
import org.icpclive.autoanalyst.model.v1.EditReceipt
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnalysisTest {
    @TempDir lateinit var root: Path

    @Test fun compareImmutableCommitsAndResumeAfterLostAcknowledgement() = runBlocking {
        val history = History(root.resolve("git"))
        val inputs = root.resolve("input")
        val config = Configuration(CommonConfig("demo", "http://localhost", "UTC"), Settings("teams", history.directory, mapOf("cpp" to "cpp"), localDirectory = inputs))
        val collector = Collector(config, history)
        val file = inputs.resolve("team2").createDirectories().resolve("A.cpp")
        file.writeText("first\nlast")
        val first = collector.capture()!!
        val batches = linkedMapOf<String, EditBatch>()
        suspend fun send(id: String, batch: EditBatch): EditReceipt {
            batches.putIfAbsent(id, batch)?.let { assertEquals(it, batch) }
            return EditReceipt("teams", id, batch.edits.size)
        }
        assertFailsWith<IOException> {
            history.drain(config, Mode.RESUME) { id, batch ->
                send(id, batch)
                throw IOException()
            }
        }
        assertNull(history.ack())
        file.writeText("first\nsecond\nthird\n")
        val next = collector.capture()!!
        file.resolveSibling("#A.cpp#").writeText("autosave")
        val save = collector.capture()!!
        Files.delete(file)
        val removed = collector.capture()!!
        History(history.directory).drain(config, Mode.RESUME, ::send)
        assertEquals(removed, history.ack())
        history.drain(config, Mode.RESUME) { _, _ -> error("Already drained") }
        history.drain(config, Mode.SCAN, ::send)
        assertEquals(listOf(first, next, save, removed), batches.keys.toList())
        val edits = batches.values.map { it.edits.single() }
        assertEquals(listOf(2, 2, 0, 0), edits.map { it.linesAdded })
        assertEquals(listOf(0, 1, 0, 3), edits.map { it.linesRemoved })
        assertTrue(edits[2].autosavedAt != null)
        assertTrue(edits.last().deleted)
    }
}
