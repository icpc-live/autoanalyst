package org.icpclive.autoanalyst.analyzer

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.icpclive.autoanalyst.config.CommonConfig
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class DownloadTest {
    @TempDir lateinit var root: Path
    private fun zip(vararg paths: String) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            for (path in paths) {
                zip.putNextEntry(ZipEntry(path).apply { time = 1700000000000 })
                zip.write("contents".encodeToByteArray())
                zip.closeEntry()
            }
        }
    }.toByteArray()

    @Test fun failedTeamsKeepTheirSnapshotsAndHistoryReplaysInOrder() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val responses = mutableMapOf("/contests/demo/teams" to """[{"id":"1","backup":[{"href":"a"},{"href":"b"}]},{"id":"2","backup":[{"href":"c"}]}]""".encodeToByteArray(), "/a" to zip("A.cpp"), "/b" to zip("B.cpp"), "/c" to zip("C.cpp"))
        server.createContext("/") { exchange ->
            val bytes = responses[exchange.requestURI.path]
            exchange.sendResponseHeaders(if (bytes == null) 503 else 200, bytes?.size?.toLong() ?: -1)
            exchange.responseBody.use { if (bytes != null) it.write(bytes) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            val history = History(root.resolve("repo"))
            val collector = Collector(Configuration(CommonConfig("demo", url, "UTC"), Settings("teams", history.directory, mapOf("cpp" to "cpp"), cds = Cds(url))), history)
            val first = collector.capture(Instant.fromEpochSeconds(1))!!
            responses.remove("/a")
            responses["/c"] = zip("C.cpp", ".C.cpp.swp")
            val second = collector.capture(Instant.fromEpochSeconds(3))!!
            val teams = history.read(second).teams
            assertEquals(listOf("backup_1/A.cpp", "backup_2/B.cpp"), teams.getValue("1").map { it.path })
            assertEquals(Instant.fromEpochMilliseconds(1700000000000), teams.getValue("2").single().autosavedAt)
            responses["/a"] = zip("../team2/A.cpp")
            responses["/c"] = byteArrayOf(1)
            assertEquals(second, collector.capture())
            val seen = mutableListOf<String>()
            history.replay(2.0, { assertEquals(1000L, it) }) { id, _ -> seen.add(id) }
            assertEquals(listOf(first, second), seen)
        } finally {
            server.stop(0)
        }
    }
}
