package org.icpclive.autoanalyst.katalyzer

import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.Result
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.Scoring
import org.icpclive.autoanalyst.model.v1.WorkerFrame

internal data class FixTask(val sequence: Long, val current: Run, val previous: Run?, val dependencies: List<Long>) {
    val subject = "submission:${current.id}"
}

// Rebuild this index from zero, including inputs already checkpointed. An
// earlier attempt can arrive or be rejudged after the acceptance it explains.
internal class FixIndex {
    private data class Cell(val team: String, val problem: String)
    private data class Attempt(val run: Run, val sequence: Long) {
        val cell = Cell(run.teamId, run.problemId)
    }

    private val runs = mutableMapOf<String, Attempt>()
    private val cells = mutableMapOf<Cell, MutableMap<String, Attempt>>()
    private val judged = mutableSetOf<String>()
    private val pairs = mutableMapOf<String, Attempt>()
    private var metadataAt = 0L
    private var teams = emptySet<String>()
    private var problems = emptySet<String>()

    // A null task supersedes unsubmitted work without declaring a negative.
    fun apply(frame: WorkerFrame.Update, schedule: (String, FixTask?) -> Unit) {
        val changed = when (val input = frame.data) {
            is ContestMetadata -> {
                metadataAt = frame.sequence
                val hidden = input.groups.filter { it.isHidden }.map { it.id }.toSet()
                teams = input.teams.filter { !it.isHidden && it.groupIds.none(hidden::contains) }.map { it.id }.toSet()
                problems = input.problems.filter { !it.isHidden && input.scoring == Scoring.ICPC }.map { it.id }.toSet()
                cells.keys
            }

            is Run -> {
                val attempt = Attempt(input, frame.sequence)
                val prior = runs.put(input.id, attempt)
                if (prior != null) cells.getValue(prior.cell).remove(input.id)
                cells.getOrPut(attempt.cell) { mutableMapOf() }[input.id] = attempt
                setOfNotNull(prior?.cell, attempt.cell)
            }
        }
        for (cell in changed) {
            var incorrect: Attempt? = null
            val visible = cell.team in teams && cell.problem in problems
            val ordered = cells.getValue(cell).values.sortedWith(compareBy({ it.run.contestTimeMs }, { it.run.id }))
            // Attempts at the same contest time cannot precede each other.
            for (group in ordered.groupBy { it.run.contestTimeMs }.values) {
                for (attempt in group) {
                    val run = attempt.run
                    val verdict = (run.result as? Result.Icpc)?.verdict
                    val old = pairs.remove(run.id)
                    if (!visible || run.isHidden || verdict == null) {
                        if (judged.remove(run.id)) schedule(run.id, null)
                        continue
                    }
                    val previous = incorrect.takeIf { verdict.accepted }
                    if (previous != null) pairs[run.id] = previous
                    if (!judged.add(run.id) && old == previous && attempt.sequence != frame.sequence) continue
                    val dependencies = listOfNotNull(metadataAt, attempt.sequence, previous?.sequence, frame.sequence).distinct().sorted()
                    schedule(run.id, FixTask(frame.sequence, run, previous?.run, dependencies))
                }
                group.lastOrNull { visible && !it.run.isHidden && (it.run.result as? Result.Icpc)?.verdict?.accepted == false }
                    ?.let { incorrect = it }
            }
        }
    }
}
