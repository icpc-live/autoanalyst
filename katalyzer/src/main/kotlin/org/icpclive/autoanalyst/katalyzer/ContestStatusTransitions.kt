package org.icpclive.autoanalyst.katalyzer

import org.icpclive.autoanalyst.model.v1.AnalysisCandidate
import org.icpclive.autoanalyst.model.v1.CommentaryPriority
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.Phase

internal object ContestStatusTransitions : MetadataRule {
    private fun Phase?.finished() = this is Phase.Over || this is Phase.Finalized

    override fun evaluate(previous: ContestMetadata?, current: ContestMetadata): List<Evaluation> = buildList {
        fun announce(key: String, time: Long, text: String) {
            val candidate = AnalysisCandidate(key, time, text, priority = CommentaryPriority.BREAKING)
            add(Evaluation(key, listOf(candidate)))
        }

        val old = previous?.phase
        val phase = current.phase
        if ((old == null || old is Phase.Before) && phase !is Phase.Before) {
            announce("contest:start", 0, "Contest has started")
        }
        // A scheduled freeze alone says nothing about the observed contest state.
        val running = phase as? Phase.Running
        val frozen = running?.frozenAt
        if (frozen != null && (old as? Phase.Running)?.frozenAt == null) {
            val time = current.freezeTimeMs ?: (frozen - running.startedAt).inWholeMilliseconds
            announce("contest:freeze", time, "Scoreboard is now frozen until the end of the contest")
        }
        if (!old.finished() && phase.finished()) {
            announce("contest:finish", current.durationMs, "Contest is now over")
        }
    }
}
