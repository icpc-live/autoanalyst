package org.icpclive.autoanalyst.api

import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal fun sourceZip(vararg entries: Pair<String, ByteArray>): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
        for ((name, bytes) in entries) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(bytes)
            zip.closeEntry()
        }
    }
    return out.toByteArray()
}

internal class SourceFixture(private val upstream: ClicsFixture) {
    val bytes = sourceZip("src/a.cpp" to "int main() {}".toByteArray(), "binary" to byteArrayOf(0, -1, 1))
    val first = AtomicInteger()
    val failed = AtomicInteger()
    val retry = AtomicInteger()
    val releaseFirst = CountDownLatch(1)
    val releaseRetry = CountDownLatch(1)
    private val concurrent = AtomicInteger()
    val peak = AtomicInteger()

    init {
        upstream.serveArchives { exchange ->
            exchange.use {
                peak.accumulateAndGet(concurrent.incrementAndGet(), ::maxOf)
                try {
                    when (it.requestURI.path.removePrefix("/archives/")) {
                        "missing" -> {
                            failed.incrementAndGet()
                            it.sendResponseHeaders(503, -1)
                            return@use
                        }

                        "fixed" -> {
                            retry.incrementAndGet()
                            releaseRetry.await(30, TimeUnit.SECONDS)
                        }

                        else -> {
                            first.incrementAndGet()
                            releaseFirst.await(30, TimeUnit.SECONDS)
                        }
                    }
                    it.sendResponseHeaders(200, bytes.size.toLong())
                    it.responseBody.write(bytes)
                } finally {
                    concurrent.decrementAndGet()
                }
            }
        }
    }

    fun replay(fixed: Boolean = false) {
        fun file(name: String) = """{"href":"${upstream.url.removeSuffix("/api")}/archives/$name?token=SENSITIVE_VALUE","mime":"application/zip"}"""
        val lines = upstream.lines.toMutableList()
        val extra = if (fixed) "fixed" else "missing"
        lines[10] = lines[10].replace("\"language_id\"", """"files":[${file("first")},${file(extra)}],"language_id"""")
        lines[12] = lines[12].replace("\"language_id\"", """"files":[${file(if (fixed) "changed" else "second")}],"language_id"""")
        upstream.rest = lines
        upstream.feed.clear()
        upstream.feed.addAll(lines)
    }
}
