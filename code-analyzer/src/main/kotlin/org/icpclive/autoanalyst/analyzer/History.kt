package org.icpclive.autoanalyst.analyzer

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.time.Instant

@Serializable
internal data class FileRecord(val path: String, val size: Long, val modifiedAt: Instant, val blob: String, val languageId: String, val lineCount: Int, val autosavedAt: Instant? = null)

@Serializable
internal data class Capture(val contestId: String, val source: String, val capturedAt: Instant, val teams: Map<String, List<FileRecord>>)

internal class History(val directory: Path) {
    init {
        if (!Files.exists(directory.resolve("HEAD"))) {
            Files.createDirectories(directory)
            require(Files.list(directory).use { it.findAny().isEmpty })
            git("init", "--bare", "--initial-branch=captures", ".")
        }
        require(git("rev-parse", "--is-bare-repository") == "true")
    }

    // Only Git object data crosses stdin/stdout. Never check out team-controlled paths.
    private fun bytes(vararg args: String, input: ByteArray = byteArrayOf(), index: Path? = null): ByteArray {
        val builder = ProcessBuilder(listOf("git", "--no-replace-objects") + args).directory(directory.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD)
        with(builder.environment()) {
            keys.removeIf { it.startsWith("GIT_") }
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_CONFIG_GLOBAL", "/dev/null")
            for (role in listOf("AUTHOR", "COMMITTER")) {
                put("GIT_${role}_NAME", "AutoAnalyst")
                put("GIT_${role}_EMAIL", "capture@localhost")
            }
            if (index != null) put("GIT_INDEX_FILE", index.toString())
        }
        val process = builder.start()
        try {
            process.outputStream.use { it.write(input) }
            val output = process.inputStream.use { it.readBytes() }
            check(process.waitFor() == 0) { "Git ${args.first()} failed" }
            return output
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    fun git(vararg args: String, input: ByteArray = byteArrayOf(), index: Path? = null) = bytes(*args, input = input, index = index).decodeToString().trim()
    fun blob(data: ByteArray) = git("hash-object", "-w", "--stdin", input = data)

    // Avoid launching Git for every unchanged file on each poll.
    fun sourceBlob(data: ByteArray, previous: String?): String {
        if (previous != null) {
            val digest = MessageDigest.getInstance(if (previous.length == 40) "SHA-1" else "SHA-256")
            digest.update("blob ${data.size}\u0000".encodeToByteArray())
            if (digest.digest(data).toHexString() == previous) return previous
        }
        return blob(data)
    }
    fun ack() = git("for-each-ref", "--format=%(objectname)", "refs/analyzer/ack").ifEmpty { null }
    fun acknowledge(commit: String, previous: String?) {
        git("update-ref", "refs/analyzer/ack", commit, previous ?: "0".repeat(commit.length))
    }

    fun commits(after: String? = null): List<String> {
        val end = head() ?: return emptyList()
        if (after != null) {
            require(after.matches(Regex("[0-9a-f]{40,64}")))
            if (after == end) return emptyList()
            git("merge-base", "--is-ancestor", after, end)
        }
        return git("rev-list", "--first-parent", "--reverse", if (after == null) end else "$after..$end").lines().filter(String::isNotEmpty)
    }
    suspend fun replay(rate: Double, wait: suspend (Long) -> Unit, visit: suspend (String, Capture) -> Unit) {
        var previous: Instant? = null
        for (commit in commits()) {
            val capture = read(commit)
            previous?.let { wait(((capture.capturedAt - it).inWholeMilliseconds / rate).toLong().coerceAtLeast(0)) }
            visit(commit, capture)
            previous = capture.capturedAt
        }
    }
    fun head() = git("for-each-ref", "--format=%(objectname)", "refs/heads/captures").ifEmpty { null }
    fun read(commit: String): Capture = Json.decodeFromString(git("show", "$commit:manifest.json"))

    fun commit(previous: String?, capture: Capture): String {
        val manifest = blob(Json.encodeToString(capture).encodeToByteArray())
        val entries = buildString {
            append("100644 $manifest\tmanifest.json\u0000")
            for ((team, files) in capture.teams) {
                for (file in files) append("100644 ${file.blob}\tteams/$team/${file.path}\u0000")
            }
        }
        val temp = Files.createTempDirectory(directory, "capture-")
        val index = temp.resolve("index").toAbsolutePath()
        try {
            git("update-index", "-z", "--index-info", input = entries.encodeToByteArray(), index = index)
            val tree = git("write-tree", index = index)
            val parent = if (previous == null) emptyArray() else arrayOf("-p", previous)
            val commit = git("commit-tree", tree, *parent, "-m", "Capture ${capture.capturedAt}")
            val command = "update refs/heads/captures $commit ${previous ?: "0".repeat(commit.length)}\ncreate refs/tags/capture-$commit $commit\n"
            git("update-ref", "--stdin", input = command.encodeToByteArray())
            return commit
        } finally {
            Files.deleteIfExists(index)
            Files.deleteIfExists(temp)
        }
    }
}
