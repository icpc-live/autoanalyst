package org.icpclive.autoanalyst.katalyzer

import kotlinx.coroutines.runBlocking
import org.icpclive.autoanalyst.model.v1.ContestUpdate
import org.icpclive.autoanalyst.model.v1.Result
import org.icpclive.autoanalyst.model.v1.RuleAssignment
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.SequenceRange
import org.icpclive.autoanalyst.model.v1.SourceArchive
import org.icpclive.autoanalyst.model.v1.SourceFile
import org.icpclive.autoanalyst.model.v1.SourceStatus
import org.icpclive.autoanalyst.model.v1.SubmissionFiles
import org.icpclive.autoanalyst.model.v1.Verdict
import org.icpclive.autoanalyst.model.v1.WorkerFrame
import org.icpclive.autoanalyst.model.v1.WorkerProgress
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmallFixTest {
    private val pending = fixture("run") as Run
    private val wrong = pending.copy(id = "a", contestTimeMs = 10, result = Result.Icpc(Verdict("WA", true, false), false, false))
    private val accepted = pending.copy(id = "b", contestTimeMs = 30, result = Result.Icpc(Verdict("AC", false, true), false, false))
    private val task = FixTask(3, accepted, wrong, listOf(1, 2, 3))
    private val rule = RuleAssignment("SmallFixAfterAccepted", "v1", "0".repeat(64))

    @Test
    fun changesToEarlierAttemptsReselectTheLastVisibleIncorrectRun() {
        val index = FixIndex()
        val jobs = mutableMapOf<String, FixTask?>()
        var seq = 0L
        fun send(input: ContestUpdate): FixTask? {
            index.apply(WorkerFrame.Update(++seq, input)) { id, job -> jobs[id] = job }
            return jobs[accepted.id]
        }
        send(fixture("contest"))
        assertNull(send(accepted)?.previous)
        send(wrong.copy(id = "later", contestTimeMs = 31))
        assertNull(send(wrong.copy(id = "tie", contestTimeMs = 30))?.previous)
        assertEquals(wrong, send(wrong)?.previous)
        val closer = wrong.copy(id = "c", contestTimeMs = 20)
        val updated = checkNotNull(send(closer))
        assertEquals(closer, updated.previous)
        assertEquals(listOf(1L, 2L, 6L), updated.dependencies)
        assertEquals(wrong, send(closer.copy(result = accepted.result))?.previous)
        assertEquals(closer, send(closer)?.previous)
        assertEquals(wrong, send(closer.copy(isHidden = true))?.previous)
        assertNull(send(pending.copy(id = accepted.id)))
        assertEquals(wrong, send(accepted)?.previous)
        assertNull(checkNotNull(send(accepted.copy(result = wrong.result))).previous)
    }

    @Test
    fun newestFirstAndCompletedRangesExcludeEverySubjectStillWaiting() {
        val queue = FixQueue()
        val next = task.copy(sequence = 6, current = accepted.copy(id = "new"))
        queue.replace("b", task)
        queue.replace("new", next)
        assertEquals(listOf(next, task), queue.ready(0))
        queue.replace("b", task, 1000)
        queue.replace("new", null)
        assertTrue(queue.ready(999).isEmpty())
        assertEquals(listOf(task), queue.ready(1000))
        assertEquals(listOf(SequenceRange(1, 2), SequenceRange(4, 6)), queue.completed(6, null))
        val progress = WorkerProgress(1, 6, 2, 4, listOf(SequenceRange(3, 3)))
        assertEquals(listOf(SequenceRange(7, 8)), queue.completed(8, progress))
        queue.replace("b", null)
        assertEquals(listOf(SequenceRange(3, 3)), queue.completed(6, progress))
    }

    private fun zip(id: String, text: String): Pair<SubmissionFiles, ByteArray> {
        fun ByteArray.sha() = MessageDigest.getInstance("SHA-256").digest(this).toHexString()
        val bytes = text.encodeToByteArray()
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use {
            it.putNextEntry(ZipEntry("main.cpp"))
            it.write(bytes)
        }
        val archive = out.toByteArray()
        val file = SourceFile("main.cpp", bytes.sha(), bytes.size)
        return SubmissionFiles(id, SourceStatus.AVAILABLE, listOf(SourceArchive(archive.sha(), archive.size, listOf(file)))) to archive
    }

    @Test
    fun bothPositiveAndNegativeResultsCanSkipTheArchivesOnlyForMatchingInputs() = runBlocking {
        val before = zip("a", "one\ntwo\nthree")
        val keys = mutableSetOf<String>()
        for ((text, small) in listOf("one\n2\n3" to true, "1\n2\n3" to false)) {
            val after = zip("b", text)
            val files = mapOf("a" to before, "b" to after)
            val outcome = checkNotNull(
                SmallFixAfterAccepted.evaluate(
                    task,
                    rule,
                    4,
                    emptyMap(),
                    { files.getValue(it).first },
                    { id, _ -> files.getValue(id).second },
                ),
            )
            assertEquals(small, outcome.candidates.isNotEmpty())
            if (small) {
                val message = outcome.candidates.single()
                assertEquals("submission:b", message.logicalKey)
                assertEquals(listOf("b"), message.submissionIds)
                assertEquals("{team:${accepted.teamId}} fixed their solution for problem {problem:${accepted.problemId}} with a very short change", message.message)
            }
            val key = checkNotNull(outcome.inputKey)
            assertTrue(keys.add(key))
            val cached = mapOf((task.subject to key) to outcome.candidates)
            val reused = SmallFixAfterAccepted.evaluate(task, rule, 6, cached, { id ->
                val manifest = files.getValue(id).first
                manifest.copy(archives = manifest.archives.map { it.copy(sha256 = "0".repeat(64)) })
            }, { _, _ -> error("reopened ZIP") })
            assertEquals(outcome.copy(evaluatedThrough = 6), reused)
            fun changed(work: FixTask = task, assignment: RuleAssignment = rule) = SmallFixAfterAccepted.inputKey(work, assignment, before.first.copy(submissionId = work.previous!!.id), after.first)
            assertNotEquals(key, changed(task.copy(previous = wrong.copy(id = "new"))))
            assertNotEquals(key, changed(task.copy(previous = wrong.copy(result = Result.Icpc(Verdict("TLE", true, false), false, false)))))
            assertNotEquals(key, changed(task.copy(current = accepted.copy(result = Result.Icpc(Verdict("OK", false, true), false, false)))))
            assertNotEquals(key, changed(assignment = rule.copy(version = "v2")))
            assertNotEquals(key, changed(assignment = rule.copy(configHash = "1".repeat(64))))
            assertNotEquals(key, SmallFixAfterAccepted.inputKey(task, rule, zip("a", "other").first, after.first))
        }
    }

    @Test
    fun mismatchedBytesCannotCompleteAnEvaluation() = runBlocking {
        val files = mapOf("a" to zip("a", "before"), "b" to zip("b", "after"))
        assertFailsWith<java.util.zip.ZipException> {
            SmallFixAfterAccepted.evaluate(
                task,
                rule,
                3,
                emptyMap(),
                { files.getValue(it).first },
                { _, _ -> files.getValue("a").second },
            )
        }
        Unit
    }

    @Test
    fun missingSourcesDeferButLossOfPredecessorIsExplicitlyNegative() = runBlocking {
        for (status in SourceStatus.entries - SourceStatus.AVAILABLE) {
            for (missing in listOf("a", "b")) {
                assertNull(
                    SmallFixAfterAccepted.evaluate(
                        task,
                        rule,
                        3,
                        emptyMap(),
                        { if (it == missing) SubmissionFiles(it, status) else zip(it, "ok").first },
                        { _, _ -> error("unexpected read") },
                    ),
                )
            }
        }
        val removed = SmallFixAfterAccepted.evaluate(task.copy(previous = null), rule, 3, emptyMap(), { error("manifest") }, { _, _ -> error("archive") })
        assertTrue(checkNotNull(removed).candidates.isEmpty())
    }

    @Test
    fun twoLineThresholdIncludesInsertionsDeletionsAndSubstitutions() {
        val original = "abcdefgh".map { it.toString() }
        for (text in listOf("cdefgh", "01abcdefgh", "azbcdefg", "abcdXXgh", "abcdefgh")) {
            assertTrue(SmallFixAfterAccepted.smallChange(original, text.map { it.toString() }))
        }
        for (text in listOf("defgh", "012abcdefgh", "azbcdefX", "abcXXXgh")) {
            assertTrue(!SmallFixAfterAccepted.smallChange(original, text.map { it.toString() }))
        }
    }
}
