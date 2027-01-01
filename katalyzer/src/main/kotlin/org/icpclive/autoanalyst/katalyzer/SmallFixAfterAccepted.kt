package org.icpclive.autoanalyst.katalyzer

import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.v1.AnalysisCandidate
import org.icpclive.autoanalyst.model.v1.AnalysisOutcome
import org.icpclive.autoanalyst.model.v1.CommentaryPriority
import org.icpclive.autoanalyst.model.v1.RuleAssignment
import org.icpclive.autoanalyst.model.v1.SourceArchive
import org.icpclive.autoanalyst.model.v1.SourceStatus
import org.icpclive.autoanalyst.model.v1.SubmissionFiles
import java.security.MessageDigest
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

internal object SmallFixAfterAccepted : Rule {
    // The caller has already selected the latest qualifying predecessor.
    // Exclude ZIP compression metadata, but keep file names, order and boundaries.
    fun inputKey(task: FixTask, rule: RuleAssignment, before: SubmissionFiles, after: SubmissionFiles): String {
        require(before.submissionId == task.previous?.id && after.submissionId == task.current.id)
        require(listOf(before, after).all { it.status == SourceStatus.AVAILABLE && it.archives.isNotEmpty() })
        val context = listOf(
            Json.encodeToString(rule),
            Json.encodeToString(task.previous),
            Json.encodeToString(task.current),
            Json.encodeToString(before.archives.map { it.files }),
            Json.encodeToString(after.archives.map { it.files }),
        )
        return MessageDigest.getInstance("SHA-256").digest(Json.encodeToString(context).encodeToByteArray()).toHexString()
    }

    fun candidates(task: FixTask, small: Boolean): List<AnalysisCandidate> {
        if (!small) return emptyList()
        val run = task.current
        return listOf(
            AnalysisCandidate(
                task.subject,
                run.testedTimeMs ?: run.contestTimeMs,
                "{team:${run.teamId}} fixed their solution for problem {problem:${run.problemId}} with a very short change",
                listOf(run.teamId),
                listOf(run.problemId),
                listOf(run.id),
                CommentaryPriority.NORMAL,
                listOf("small-fix"),
            ),
        )
    }

    suspend fun evaluate(
        task: FixTask,
        rule: RuleAssignment,
        head: Long,
        cache: Map<Pair<String, String>, List<AnalysisCandidate>>,
        manifest: suspend (String) -> SubmissionFiles,
        archive: suspend (String, Int) -> ByteArray,
    ): AnalysisOutcome? {
        fun outcome(candidates: List<AnalysisCandidate>, key: String? = null) = AnalysisOutcome(task.sequence, rule, task.subject, task.dependencies, candidates, head, key)
        val previous = task.previous ?: return outcome(emptyList())
        val before = manifest(previous.id)
        if (before.status != SourceStatus.AVAILABLE) return null
        val after = manifest(task.current.id)
        if (after.status != SourceStatus.AVAILABLE) return null
        val key = inputKey(task, rule, before, after)
        cache[task.subject to key]?.let {
            log.atInfo().addKeyValue("subject", task.subject).log("source_result_reused")
            return outcome(it, key)
        }
        suspend fun lines(files: SubmissionFiles) = buildList {
            for ((index, expected) in files.archives.withIndex()) {
                val bytes = archive(files.submissionId, index)
                addArchive(expected, bytes)
            }
        }
        return outcome(candidates(task, smallChange(lines(before), lines(after))), key)
    }

    private fun verify(valid: Boolean) {
        if (!valid) throw ZipException("Source archive differs from its manifest")
    }

    private fun MutableList<String>.addArchive(expected: SourceArchive, bytes: ByteArray) {
        val sha = MessageDigest.getInstance("SHA-256")
        verify(sha.digest(bytes).toHexString() == expected.sha256)
        var index = 0
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                verify(index < expected.files.size)
                val file = expected.files[index++]
                verify(entry.name == file.name)
                val content = zip.readNBytes(file.sizeBytes + 1)
                verify(content.size == file.sizeBytes && sha.digest(content).toHexString() == file.sha256)
                add("== File: ${file.name} ==")
                addAll(content.decodeToString().lineSequence())
            }
        }
        verify(index == expected.files.size)
    }

    // Only cells within two edits of the diagonal can reach the legacy
    // threshold. Two rolling rows avoid allocating a quadratic matrix.
    fun smallChange(a: List<String>, b: List<String>): Boolean {
        if (kotlin.math.abs(a.size - b.size) > 2) return false
        var previous = IntArray(b.size + 1) { it }
        var current = IntArray(b.size + 1)
        for (i in 1..a.size) {
            current[0] = i
            val start = maxOf(1, i - 2)
            val end = minOf(b.size, i + 2)
            if (start > 1) current[start - 1] = 3
            if (end < b.size) current[end + 1] = 3
            for (j in start..end) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[b.size] <= 2
    }
}
