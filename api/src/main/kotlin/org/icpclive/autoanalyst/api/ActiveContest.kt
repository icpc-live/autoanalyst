package org.icpclive.autoanalyst.api

import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.ContestState
import org.icpclive.autoanalyst.model.v1.ContestUpdate
import org.icpclive.autoanalyst.model.v1.Generation
import org.icpclive.autoanalyst.model.v1.GenerationState
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.Scoreboard
import org.icpclive.autoanalyst.model.v1.SubmissionRevision
import org.jdbi.v3.core.Handle

internal fun ContestMetadata.visible(): ContestMetadata {
    val hiddenGroups = groups.filter { it.isHidden }.map { it.id }.toSet()
    return copy(
        teams = teams.filterNot { it.isHidden || it.groupIds.any(hiddenGroups::contains) },
        problems = problems.filterNot { it.isHidden }.sortedBy { it.ordinal },
        groups = groups.filterNot { it.isHidden },
    )
}

internal class ActiveContest(private val database: Database, private val contest: String) {
    // Pin the generation and visible head for the entire resource read.
    suspend fun <T> read(resource: View.() -> T): T? = database.transaction { handle ->
        // Wait for an in-flight cutover before selecting the active row. At
        // READ COMMITTED a single locking read can otherwise miss both rows.
        handle.createQuery("SELECT id FROM contest WHERE id = :contest FOR SHARE")
            .bind("contest", contest).mapTo(String::class.java).findOne()
        val generation = handle.createQuery(
            "SELECT * FROM generation WHERE contest_id = :contest AND state = 'active' FOR SHARE",
        ).bind("contest", contest).map { row, _ -> row.generation() }.findOne().orElse(null) ?: return@transaction null
        View(handle, contest, generation).resource()
    }

    class View(private val handle: Handle, private val contest: String, private val generation: Generation) {
        fun commentary() = CommentaryJournal(handle, contest, generation.state == GenerationState.ACTIVE, this)

        private fun query(sql: String) = handle.createQuery(sql).bind("contest", contest).bind("id", generation.id)

        private val current by lazy {
            val metadata = query(
                "SELECT payload FROM generation_state WHERE contest_id = :contest AND generation_id = :id AND submission_id IS NULL",
            ).map { row, _ -> Json.decodeFromString<ContestUpdate>(row.getString(1)) as ContestMetadata }.one()
            ContestState(generation, metadata.visible())
        }

        fun state() = current

        fun scoreboard(): Scoreboard = query(
            "SELECT snapshot FROM scoreboard WHERE contest_id = :contest AND generation_id = :id",
        ).map { row, _ -> Json.decodeFromString<Scoreboard>(row.getString(1)) }.one()

        private fun visibleRun(): (Run) -> Boolean {
            val metadata = state().contest
            val teams = metadata.teams.map { it.id }.toSet()
            val problems = metadata.problems.map { it.id }.toSet()
            return { !it.isHidden && it.teamId in teams && it.problemId in problems }
        }

        fun submissions(ids: Set<String>? = null): List<Run> {
            val filter = if (ids == null) "submission_id IS NOT NULL" else "submission_id IN (<ids>)"
            val runs = query(
                """
                SELECT payload FROM generation_state
                WHERE contest_id = :contest AND generation_id = :id AND $filter
                ORDER BY contest_time_ms, submission_id
                """.trimIndent(),
            )
            if (ids != null) runs.bindList("ids", ids)
            return runs.map { row, _ -> Json.decodeFromString<ContestUpdate>(row.getString(1)) as Run }.list().filter(visibleRun())
        }

        fun history(id: String): List<SubmissionRevision> {
            val revisions = query(
                """
                SELECT sequence, payload FROM generation_event
                WHERE contest_id = :contest AND generation_id = :id AND submission_id = :submission AND sequence <= :head
                ORDER BY sequence
                """.trimIndent(),
            ).bind("submission", id).bind("head", generation.throughSequence)
                .map { row, _ -> SubmissionRevision(row.getLong(1), Json.decodeFromString<ContestUpdate>(row.getString(2)) as Run) }.list()
            val visible = visibleRun()
            if (revisions.isEmpty() || !visible(revisions.last().submission)) return emptyList()
            return revisions.filter { visible(it.submission) }
        }
    }
}
