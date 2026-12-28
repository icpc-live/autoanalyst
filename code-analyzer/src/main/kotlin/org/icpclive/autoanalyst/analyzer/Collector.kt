package org.icpclive.autoanalyst.analyzer

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlin.time.Clock
import kotlin.time.Instant

internal data class BackupFile(val path: String, val time: Instant, val data: ByteArray)

internal fun safePath(path: String) = path.isNotBlank() && path.none { it == '\\' || it.isISOControl() } && path.split('/').none { it.isEmpty() || it == "." || it == ".." || it.equals(".git", true) }

internal fun localFiles(root: Path): List<BackupFile> {
    require(Files.isDirectory(root, NOFOLLOW_LINKS))
    return Files.walk(root).use { paths ->
        paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.map { file ->
            val name = root.relativize(file).toString()
            val before = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            val data = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readBytes() }
            val after = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            check(before.fileKey() == after.fileKey() && before.lastModifiedTime() == after.lastModifiedTime() && before.size() == data.size.toLong())
            BackupFile(name, Instant.fromEpochMilliseconds(before.lastModifiedTime().toMillis()), data)
        }.toList()
    }
}

internal class Collector(private val config: Configuration, private val history: History) {
    private val settings = config.settings
    fun capture(now: Instant = Clock.System.now()): String? {
        val previous = history.head()
        val last = previous?.let(history::read)
        require(last == null || (last.contestId == config.common.contestId && last.source == settings.source))
        val teams = last?.teams.orEmpty().toSortedMap()
        val root = requireNotNull(settings.localDirectory)
        val inputs = Files.list(root).use { it.filter { dir -> Files.isDirectory(dir, NOFOLLOW_LINKS) }.toList() }
        for (dir in inputs) {
            val team = dir.fileName.toString().removePrefix("team")
            if (!team.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9._-]*"))) continue
            try {
                teams[team] = records(localFiles(dir))
            } catch (e: Exception) {
                log.atWarn().addKeyValue("teamId", team).addKeyValue("cause", e.javaClass.simpleName).log("capture_skipped")
            }
        }
        if (teams == last?.teams || teams.isEmpty()) return previous
        return history.commit(previous, Capture(config.common.contestId, settings.source, now, teams))
    }

    private fun records(files: List<BackupFile>): List<FileRecord> {
        val paths = files.filter { safePath(it.path) }.associateBy { it.path }
        return paths.values.filter { it.path.substringAfterLast('.', "").lowercase() in settings.extensions }.sortedBy { it.path }.map { file ->
            val name = file.path.substringAfterLast('/')
            val dir = file.path.dropLast(name.length)
            val autosave = listOfNotNull(paths["$dir#$name#"], paths["$dir.$name.swp"]).maxOfOrNull { it.time }
            FileRecord(file.path, file.data.size.toLong(), file.time, history.blob(file.data), autosave)
        }
    }
}
