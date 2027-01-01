package org.icpclive.autoanalyst.api

import org.icpclive.autoanalyst.model.v1.AnalysisCandidate
import org.icpclive.autoanalyst.model.v1.AnalystNote
import org.icpclive.autoanalyst.model.v1.CommentaryContent
import org.icpclive.autoanalyst.model.v1.ContestMetadata

private val canonical = Regex("""\{(team|problem):([^{}\r\n]+)}""")
private val reference = Regex("""\{(team|problem):([^{}\r\n]+)}|(?<![\p{L}\p{N}_])#([tp])([\p{L}\p{N}_-]+)""")
private val shortName = Regex("""[\p{L}\p{N}_-]+""")

internal class CommentaryReferences(metadata: ContestMetadata) {
    private val teams = metadata.teams.map { it.id }.toSet()
    private val problems = metadata.problems.associateBy { it.id }
    private val labels = metadata.problems.groupBy { it.label }

    // Fall back to the canonical token if the short form would be ambiguous.
    private fun display(message: String) = canonical.replace(message) { match ->
        val before = message.getOrNull(match.range.first - 1)
        val after = message.getOrNull(match.range.last + 1)
        if (before?.isLetterOrDigit() == true || before == '_' ||
            after?.isLetterOrDigit() == true || after == '_' || after == '-'
        ) {
            return@replace match.value
        }
        val id = match.groupValues[2]
        if (match.groupValues[1] == "team") {
            if (id in teams && shortName.matches(id)) "#t$id" else match.value
        } else {
            val label = problems[id]?.label
            if (label != null && labels[label]?.size == 1 && shortName.matches(label)) "#p$label" else match.value
        }
    }

    fun human(note: AnalystNote): CommentaryContent {
        val teamIds = linkedSetOf<String>()
        val problemIds = linkedSetOf<String>()
        val message = reference.replace(note.message) { match ->
            val (kind, id, prefix, short) = match.destructured
            if (kind == "team" || prefix == "t") {
                val team = id.ifEmpty { short }
                if (team !in teams) throw InvalidNote()
                teamIds.add(team)
                "{team:$team}"
            } else {
                val problem = if (prefix == "p") labels[short]?.singleOrNull()?.id else id
                if (problem == null || problem !in problems) throw InvalidNote()
                problemIds.add(problem)
                "{problem:$problem}"
            }
        }
        return CommentaryContent(
            message,
            display(message),
            note.contestTimeMs,
            teamIds.toList(),
            problemIds.toList(),
            note.submissionIds,
            note.priority,
            listOf("human"),
        )
    }

    fun automatic(candidate: AnalysisCandidate) = with(candidate) {
        CommentaryContent(message, display(message), contestTimeMs, teamIds, problemIds, submissionIds, priority, tags)
    }
}

internal fun CommentaryContent.withdrawn(): CommentaryContent {
    val correction = "Correction. This commentary has been withdrawn."
    return copy(message = correction, analystMessage = correction, retracted = true)
}
