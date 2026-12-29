package org.icpclive.autoanalyst.analyzer

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlin.time.Clock
import kotlin.time.Instant

internal data class BackupFile(val path: String, val time: Instant, val data: ByteArray)

internal fun safePath(path: String) = path.isNotBlank() && path.none { it == '\\' || it.isISOControl() } && path.split('/').none { it.isEmpty() || it == "." || it == ".." || it.equals(".git", true) }

internal const val MAX_BYTES = 64 * 1024 * 1024
internal fun localFiles(root: Path, extensions: Set<String>): List<BackupFile> {
    require(Files.isDirectory(root, NOFOLLOW_LINKS))
    var remaining = MAX_BYTES
    return Files.walk(root).use { paths ->
        paths.filter {
            val name = root.relativize(it).toString()
            safePath(name) && Files.isRegularFile(it, NOFOLLOW_LINKS) && (name.substringAfterLast('.', "").lowercase() in extensions || name.endsWith("#") || name.endsWith(".swp"))
        }.map { file ->
            val name = root.relativize(file).toString()
            val before = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            val data = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(remaining + 1) }
            remaining -= data.size
            require(remaining >= 0)
            val after = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            check(before.fileKey() == after.fileKey() && before.lastModifiedTime() == after.lastModifiedTime() && before.size() == data.size.toLong())
            BackupFile(name, Instant.fromEpochMilliseconds(before.lastModifiedTime().toMillis()), data)
        }.toList()
    }
}

internal class Collector(private val config: Configuration, private val history: History) {
    private val settings = config.settings
    private fun local(): Map<String, suspend () -> List<BackupFile>> {
        val root = requireNotNull(settings.localDirectory)
        val inputs = Files.list(root).use { it.filter { dir -> Files.isDirectory(dir, NOFOLLOW_LINKS) && dir.fileName.toString().startsWith("team") }.toList() }
        return inputs.associate { dir -> dir.fileName.toString().removePrefix("team") to suspend { localFiles(dir, settings.extensions.keys) } }
    }
    suspend fun capture(now: Instant = Clock.System.now()): String? {
        val previous = history.head()
        val last = previous?.let(history::read)
        require(last == null || (last.contestId == config.common.contestId && last.source == settings.source))
        val teams = last?.teams.orEmpty().toSortedMap()
        val backups = settings.cds?.let { Downloader(it) }
        try {
            val inputs = backups?.teams(config.common.contestId) ?: local()
            val captured = mutableListOf<String>()
            for ((team, fetch) in inputs) {
                if (!team.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9._-]*"))) continue
                try {
                    teams[team] = records(fetch(), teams[team].orEmpty())
                    captured.add(team)
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (e: Exception) {
                    log.atWarn().addKeyValue("teamId", team).addKeyValue("cause", e.javaClass.simpleName).log("capture_skipped")
                }
            }
            log.atInfo().addKeyValue("teams", captured).log("backups_read")
        } finally {
            backups?.close()
        }
        if (teams == last?.teams || teams.isEmpty()) return previous
        return history.commit(previous, Capture(config.common.contestId, settings.source, now, teams))
    }

    private fun records(files: List<BackupFile>, previous: List<FileRecord>): List<FileRecord> {
        val last = previous.associateBy { it.path }
        val paths = files.filter { safePath(it.path) }.associateBy { it.path }
        return paths.values.filter { it.path.substringAfterLast('.', "").lowercase() in settings.extensions }.sortedBy { it.path }.map { file ->
            val name = file.path.substringAfterLast('/')
            val dir = file.path.dropLast(name.length)
            val autosave = listOfNotNull(paths["$dir#$name#"], paths["$dir.$name.swp"]).maxOfOrNull { it.time }
            val language = settings.extensions.getValue(file.path.substringAfterLast('.').lowercase())
            val lines = file.data.count { it == 10.toByte() } + if (file.data.isNotEmpty() && file.data.last() != 10.toByte()) 1 else 0
            FileRecord(file.path, file.data.size.toLong(), file.time, history.sourceBlob(file.data, last[file.path]?.blob), language, lines, autosave)
        }
    }
}
