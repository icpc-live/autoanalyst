package org.icpclive.autoanalyst.api

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray
import org.icpclive.autoanalyst.model.v1.SourceArchive
import org.icpclive.autoanalyst.model.v1.SourceFile
import org.icpclive.cds.ktor.setupAuth
import org.icpclive.cds.plugins.clics.ClicsSettings
import org.icpclive.cds.settings.CDSSettings
import org.icpclive.cds.settings.UrlOrLocalPath
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipFile

private const val MAX_ARCHIVE = 16 * 1024 * 1024
private const val MAX_EXPANDED = 64 * 1024 * 1024

private fun URI.origin(): String {
    require(scheme in listOf("https", "http") && host != null && userInfo == null && fragment == null)
    return "$scheme://${host.lowercase()}:" + when {
        port != -1 -> port.also { require(it in 1..65535) }
        scheme == "https" -> 443
        else -> 80
    }
}

internal fun validSourceOrigin(value: String) = runCatching {
    val uri = URI(value)
    uri.origin()
    uri.path in listOf("", "/") && uri.query == null
}.getOrDefault(false)

internal class SourceHttpError(val status: Int) : Exception()

internal class ArchiveFetcher(settings: CDSSettings, config: SourceConfig) : AutoCloseable {
    private val feed = (settings as? ClicsSettings)?.feeds?.single()?.source
    private val remote = feed as? UrlOrLocalPath.Url
    private val base = remote?.let { URI(it.value.trimEnd('/') + "/") }
    private val origins = config.allowedOrigins.map { URI(it).origin() }.toSet()
    private val http = HttpClient(CIO) {
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = 3000
            requestTimeoutMillis = 15000
        }
    }

    override fun close() = http.close()

    suspend fun fetch(reference: String): ByteArray {
        val uri = base?.resolve(reference) ?: URI(reference)
        if (feed is UrlOrLocalPath.Local && (uri.scheme == null || uri.scheme == "file")) {
            val source = feed.value.toRealPath()
            val root = if (Files.isDirectory(source)) source else source.parent
            require(uri.authority == null)
            // live-v3 prefixes relative hrefs with the configured feed path,
            // even for a single NDJSON file, and drops its leading slash.
            val prefix = feed.value.toAbsolutePath().normalize().toString().trimStart('/') + "/"
            val path = root.resolve(uri.path.removePrefix(prefix)).toRealPath()
            require(path.startsWith(root) && Files.isRegularFile(path))
            return Files.newInputStream(path).use { it.readNBytes(MAX_ARCHIVE + 1) }.also { require(it.size <= MAX_ARCHIVE) }
        }
        val sameOrigin = uri.origin() == base?.origin()
        require(sameOrigin || uri.origin() in origins)
        return http.prepareGet(uri.toASCIIString()) {
            if (sameOrigin) setupAuth(requireNotNull(remote).auth)
        }.execute { response ->
            if (response.status.value != 200) throw SourceHttpError(response.status.value)
            response.bodyAsChannel().readBuffer(MAX_ARCHIVE + 1L).readByteArray().also { require(it.size <= MAX_ARCHIVE) }
        }
    }
}

// Read entries without extracting paths. Preserve entry order and original bytes,
// including binary files. Check both the central directory and each entry's CRC.
internal fun inspectArchive(bytes: ByteArray): SourceArchive {
    val path = Files.createTempFile("autoanalyst-source-", ".zip")
    try {
        Files.write(path, bytes)
        val sha = MessageDigest.getInstance("SHA-256")
        val files = mutableListOf<SourceFile>()
        var remaining = MAX_EXPANDED
        ZipFile(path.toFile()).use { zip ->
            require(zip.size() in 1..1024)
            for (entry in zip.entries()) {
                if (entry.isDirectory) continue
                require(entry.name.isNotEmpty() && '\u0000' !in entry.name && entry.size in 0..remaining.toLong())
                val crc = CRC32()
                var size = 0
                zip.getInputStream(entry).use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        remaining -= count
                        require(remaining >= 0)
                        size += count
                        crc.update(buffer, 0, count)
                        sha.update(buffer, 0, count)
                    }
                }
                require(size.toLong() == entry.size && crc.value == entry.crc)
                files.add(SourceFile(entry.name, sha.digest().toHexString(), size))
            }
        }
        require(files.isNotEmpty())
        return SourceArchive(sha.digest(bytes).toHexString(), bytes.size, files)
    } finally {
        Files.deleteIfExists(path)
    }
}
