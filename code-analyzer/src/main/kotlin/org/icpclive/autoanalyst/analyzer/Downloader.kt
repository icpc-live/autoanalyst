package org.icpclive.autoanalyst.analyzer

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.basicAuth
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.encodeURLPathPart
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipFile
import kotlin.time.Instant

internal class Downloader(private val cds: Cds) : AutoCloseable {
    private val base = URI(cds.baseUrl.trimEnd('/') + "/")
    private val password = cds.passwordFile?.let { Files.readString(it).trimEnd('\r', '\n') }
    private val http = HttpClient(CIO) {
        followRedirects = false
        install(HttpTimeout) {
            requestTimeoutMillis = 20000
            connectTimeoutMillis = 3000
        }
    }
    override fun close() = http.close()

    private suspend fun get(path: String): ByteArray {
        val url = base.resolve(path)
        require(url.scheme == base.scheme && url.rawAuthority == base.rawAuthority)
        return http.prepareGet(url.toString()) {
            if (cds.user != null && password != null) basicAuth(cds.user, password)
        }.execute { response ->
            check(response.status.value == 200)
            response.bodyAsChannel().readBuffer(MAX_BYTES + 1L).readByteArray().also { require(it.size <= MAX_BYTES) }
        }
    }

    suspend fun teams(contest: String): Map<String, suspend () -> List<BackupFile>> {
        val result = mutableMapOf<String, suspend () -> List<BackupFile>>()
        val data = get("contests/${contest.encodeURLPathPart()}/teams")
        for (team in Json.parseToJsonElement(data.decodeToString()).jsonArray) {
            val id = team.jsonObject.getValue("id").jsonPrimitive.content
            require(id !in result)
            result[id] = {
                val backups = team.jsonObject.getValue("backup").jsonArray
                require(backups.isNotEmpty())
                val files = mutableListOf<BackupFile>()
                var remaining = MAX_BYTES
                for ((i, entry) in backups.withIndex()) {
                    val href = entry.jsonObject.getValue("href").jsonPrimitive.content
                    val prefix = if (backups.size == 1) "" else "backup_${i + 1}/"
                    val temp = Files.createTempFile("team-backup-", ".zip")
                    try {
                        Files.write(temp, get(href))
                        ZipFile(temp.toFile()).use { zip ->
                            for (member in zip.entries()) {
                                if (member.isDirectory) continue
                                if (member.name.split('/').any { it.equals(".git", true) }) continue
                                require(safePath(member.name) && member.size in 0L..remaining.toLong() && member.time >= 0)
                                val bytes = zip.getInputStream(member).use { it.readNBytes(member.size.toInt() + 1) }
                                require(bytes.size.toLong() == member.size && CRC32().apply { update(bytes) }.value == member.crc)
                                files.add(BackupFile(prefix + member.name, Instant.fromEpochMilliseconds(member.time), bytes))
                                remaining -= bytes.size
                            }
                        }
                    } finally {
                        Files.deleteIfExists(temp)
                    }
                }
                require(files.distinctBy { it.path }.size == files.size)
                files
            }
        }
        return result
    }
}
