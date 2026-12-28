package org.icpclive.autoanalyst.analyzer

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.time.Instant

class CaptureTest {
    @TempDir lateinit var root: Path

    @Test fun localCaptureIsIsolatedAndRetainsTimes() = runBlocking {
        root.resolve("common.yaml").writeText("contestId: practice\ntimeZone: UTC\napiUrl: http://localhost:8100")
        root.resolve("code-analyzer").createDirectories().resolve("analyzer.yaml").writeText("source: local\nrepository: ../captures.git\nlocalDirectory: ../teams\nextensions: {cpp: cpp}")
        val config = configuration(root)
        val history = History(config.settings.repository)
        val collector = Collector(config, history)
        val dir = root.resolve("teams/team2/sub dir").createDirectories()
        val file = dir.resolve("-A.cpp")
        file.writeText("int main(){}\n")
        Files.setLastModifiedTime(file, FileTime.fromMillis(1000))
        Files.createSymbolicLink(dir.resolve("link.cpp"), file)
        dir.resolve(".git").createDirectories().resolve("secret.cpp").writeText("excluded")
        val first = requireNotNull(collector.capture())
        val record = history.read(first).teams.getValue("2").single()
        assertEquals(Instant.fromEpochMilliseconds(1000), record.modifiedAt)
        assertEquals("int main(){}", history.git("show", "$first:teams/2/sub dir/-A.cpp"))
        assertEquals(first, collector.capture())
        Files.setLastModifiedTime(file, FileTime.fromMillis(2000))
        val next = requireNotNull(collector.capture())
        assertNotEquals(first, next)
        assertEquals(first, history.git("rev-parse", "$next^"))
        assertEquals(next, history.git("rev-parse", "refs/tags/capture-$next"))
        assertFalse(safePath("../team1/B.cpp"))
    }
}
