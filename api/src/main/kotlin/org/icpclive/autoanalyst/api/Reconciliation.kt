package org.icpclive.autoanalyst.api

import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.v1.AnalysisOutcome
import org.icpclive.autoanalyst.model.v1.Generation
import org.icpclive.autoanalyst.model.v1.RecomputeAction
import org.icpclive.autoanalyst.model.v1.RecomputeChange
import org.icpclive.autoanalyst.model.v1.RuleAssignment
import org.jdbi.v3.core.Handle

// A delayed receipt or worker restart must not undo a manual correction.
// A genuinely newer input remains eligible for normal live reconciliation.
private const val RECOMPUTED = """
    SELECT 1 FROM recomputation_result r JOIN recomputation_job j USING (contest_id, job_id)
    WHERE r.contest_id = :contest AND j.generation_id = :id AND r.rule_id = :rule AND r.applied
"""

// Only a successful evaluation can replace the candidates for its own subject.
// Missing input and absent rules have no effect on existing observations.
internal class Reconciliation(private val handle: Handle, private val contest: String, private val generation: Generation) {
    private val view = ActiveContest.View(handle, contest, generation)
    private val journal = view.commentary()
    private val references by lazy { CommentaryReferences(view.state().contest) }

    // Collapse the entire prefix before creating any visible identities. A
    // lagging worker can finish after activation, even after newer live results.
    fun boundary(rules: List<RuleAssignment>, replacement: Boolean = false, partial: List<RuleAssignment> = emptyList()) {
        if (rules.isEmpty() && partial.isEmpty() && !replacement) return
        journal.lock()
        // A source worker can finish one subject at the sealed head while
        // another subject still lacks files. Only final snapshots qualify.
        val final = (rules + partial).flatMap { rule ->
            handle.createQuery(
                """
                SELECT outcome FROM (
                    SELECT DISTINCT ON (subject) sequence, subject, outcome FROM analysis_result
                    WHERE contest_id = :contest AND generation_id = :id AND rule_id = :rule
                    AND rule_version = :version AND config_hash = :hash
                    ORDER BY subject, sequence DESC
                ) latest WHERE sequence <= :boundary
                    AND NOT EXISTS ($RECOMPUTED AND r.subject = latest.subject AND j.through_sequence >= latest.sequence)
                    AND (NOT :snapshotsOnly OR (outcome->>'evaluatedThrough')::bigint = :boundary)
                """.trimIndent(),
            ).bind("contest", contest).bind("id", generation.id).bind("rule", rule.ruleId)
                .bind("version", rule.version).bind("hash", rule.configHash).bind("boundary", generation.boundarySequence)
                .bind("snapshotsOnly", rule in partial)
                .map { row, _ -> Json.decodeFromString<AnalysisOutcome>(row.getString(1)) }.list()
        }
        final.sortedWith(compareBy(AnalysisOutcome::sequence, { it.rule.ruleId }, AnalysisOutcome::subject)).forEach(::apply)
        if (replacement) {
            // Explicit negatives were withdrawn by apply. Remaining automatic
            // items without confirming evidence may depend on a lost observation
            // or an optional worker that has not yet crossed this boundary.
            val confirmed = final.flatMapTo(hashSetOf()) { result ->
                result.candidates.map { result.rule.ruleId to it.logicalKey }
            }
            for (item in journal.list(includeRetracted = false)) {
                if (item.ruleId != null && (item.ruleId to item.logicalKey) !in confirmed) {
                    journal.revise(item, item.content, null, unverified = true)
                }
            }
        }
    }

    fun live(result: AnalysisOutcome) {
        journal.lock()
        val newer = handle.createQuery(
            """
            SELECT EXISTS (
                SELECT 1 FROM analysis_result WHERE contest_id = :contest AND generation_id = :id
                AND rule_id = :rule AND rule_version = :version AND config_hash = :hash
                AND subject = :subject AND sequence > :sequence
                UNION ALL
                $RECOMPUTED AND r.subject = :subject AND j.through_sequence >= :sequence
            )
            """.trimIndent(),
        ).bind("contest", contest).bind("id", generation.id).bind("rule", result.rule.ruleId)
            .bind("version", result.rule.version).bind("hash", result.rule.configHash)
            .bind("subject", result.subject).bind("sequence", result.sequence).mapTo(Boolean::class.java).one()
        if (!newer) apply(result)
    }

    private fun apply(result: AnalysisOutcome) {
        reconcile(result, dryRun = false)
    }

    // Caller holds the journal lock. Preview uses the same comparison but
    // never allocates identities, revisions or feed positions.
    fun reconcile(result: AnalysisOutcome, dryRun: Boolean): List<RecomputeChange> = buildList {
        val rule = result.rule.ruleId
        val previous = journal.subject(rule, result.subject).associateBy { it.logicalKey }.toMutableMap()
        for (candidate in result.candidates) {
            val content = references.automatic(candidate)
            val old = previous.remove(candidate.logicalKey)
            if (old == null) {
                add(RecomputeChange(rule, candidate.logicalKey, RecomputeAction.CREATE, content))
                if (!dryRun) journal.create(content, null, rule, candidate.logicalKey, result.subject)
            } else if (old.content != content || old.unverified) {
                val action = when {
                    old.content.retracted -> RecomputeAction.RESTORE
                    old.content == content -> RecomputeAction.CONFIRM
                    else -> RecomputeAction.UPDATE
                }
                add(RecomputeChange(rule, candidate.logicalKey, action, content, old.content))
                if (!dryRun) journal.revise(old, content, null)
            }
        }
        for (old in previous.values) {
            if (!old.content.retracted) {
                val withdrawn = old.content.withdrawn()
                add(RecomputeChange(rule, checkNotNull(old.logicalKey), RecomputeAction.RETRACT, withdrawn, old.content))
                if (!dryRun) journal.revise(old, withdrawn, null)
            }
        }
    }
}
