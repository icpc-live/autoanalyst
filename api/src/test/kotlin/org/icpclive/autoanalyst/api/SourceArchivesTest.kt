package org.icpclive.autoanalyst.api

import kotlinx.coroutines.runBlocking
import org.icpclive.autoanalyst.model.v1.Result
import org.icpclive.autoanalyst.model.v1.Run
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipException
import kotlin.io.path.createDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SourceArchivesTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun manifestPreservesEntryBoundariesAndHashesRawBytes() {
        val a = "a.cpp" to "abc".toByteArray()
        val b = "dir/raw" to byteArrayOf(-1, 0, -2)
        val bytes = sourceZip(a, b)
        val archive = inspectArchive(bytes)
        assertEquals(bytes.size, archive.sizeBytes)
        assertEquals(listOf(a.first, b.first), archive.files.map { it.name })
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", archive.files.first().sha256)
        val reversed = inspectArchive(sourceZip(b, a))
        assertNotEquals(archive.sha256, reversed.sha256)
        assertEquals(archive.files, reversed.files.reversed())
        assertFailsWith<ZipException> { inspectArchive(bytes.copyOf(bytes.size - 20)) }
        assertFailsWith<IllegalArgumentException> { inspectArchive(sourceZip()) }
    }

    @Test
    fun localReplayDiscoversSourcesAndConfinesPathsToTheFeedDirectory() = runBlocking {
        val root = directory.resolve("input").createDirectory()
        referenceSource(root)
        val feed = root.resolve("contest.ndjson")
        val file = """{"href":"local.zip","mime":"application/zip"}"""
        feed.writeText(feed.readText().lines().take(11).joinToString("\n").replaceFirst("\"language_id\"", """"files":[$file],"language_id""""))
        val input = IngestionConfig(root.resolve("settings.json")).load(root.resolve("api.yaml"), collectSources = true)
        val run = input.replay().map { it.data }.filterIsInstance<Run>().single()
        assertTrue(run.result is Result.Pending)
        val queue = requireNotNull(input.sources)
        val job = queue.pending.tryReceive().getOrThrow()
        assertEquals("101", job.id)
        val bytes = sourceZip("main.cpp" to "int main() {}".toByteArray())
        root.resolve("local.zip").writeBytes(bytes)
        val outside = directory.resolve("other.zip")
        outside.writeBytes(bytes)
        Files.createSymbolicLink(root.resolve("link.zip"), outside)
        ArchiveFetcher(input.settings, SourceConfig(enabled = true)).use { fetcher ->
            assertContentEquals(bytes, fetcher.fetch(job.urls.single()))
            assertFailsWith<IllegalArgumentException> { fetcher.fetch("../other.zip") }
            assertFailsWith<IllegalArgumentException> { fetcher.fetch("link.zip") }
            assertFailsWith<IllegalArgumentException> { fetcher.fetch("https://example.invalid/files") }
        }
        assertTrue(queue.pending.tryReceive().isFailure)
    }

    @Test
    fun httpFetchRequiresAnAllowedOriginAndDoesNotFollowRedirects() = runBlocking {
        val settings = referenceSource(directory).settings
        ClicsFixture().use { server ->
            val origin = server.url.removeSuffix("/api")
            val target = "$origin/archives/a.zip"
            server.serveArchives { exchange ->
                exchange.use {
                    assertTrue(it.requestHeaders["Authorization"].isNullOrEmpty())
                    it.responseHeaders.set("Location", "$origin/archives/b.zip")
                    it.sendResponseHeaders(302, -1)
                }
            }
            ArchiveFetcher(settings, SourceConfig(enabled = true, allowedOrigins = listOf(origin))).use { fetcher ->
                val error = assertFailsWith<SourceHttpError> { fetcher.fetch(target) }
                assertEquals(302, error.status)
            }
        }
    }
}
