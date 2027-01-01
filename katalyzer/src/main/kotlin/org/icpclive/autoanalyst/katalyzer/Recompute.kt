package org.icpclive.autoanalyst.katalyzer

import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.adapter.withContestState
import org.icpclive.autoanalyst.client.ApiException
import org.icpclive.autoanalyst.client.AutoAnalystClient
import org.icpclive.autoanalyst.config.CommonConfig
import org.icpclive.autoanalyst.config.ConfigError
import org.icpclive.autoanalyst.config.loadCommon
import org.icpclive.autoanalyst.config.readYaml
import org.icpclive.autoanalyst.config.runWithShutdown
import org.icpclive.autoanalyst.model.v1.AnalysisOutcome
import org.icpclive.autoanalyst.model.v1.RecomputeBatch
import org.icpclive.autoanalyst.model.v1.RecomputeFinish
import org.icpclive.autoanalyst.model.v1.RecomputeReport
import org.icpclive.autoanalyst.model.v1.RecomputeRequest
import org.icpclive.autoanalyst.model.v1.RecomputeScope
import org.icpclive.autoanalyst.model.v1.RecomputeSubject
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.WorkerFrame
import org.icpclive.autoanalyst.model.v1.target
import java.nio.file.Path

internal data class JobConfig(
    val common: CommonConfig,
    val request: RecomputeRequest,
    val rules: List<ConfiguredRule>,
)

internal data class JobFile(val configDirectory: String = ".", val recomputation: Options, val rules: List<RuleConfig>) {
    data class Options(
        val jobId: String,
        val from: String? = null,
        val to: String? = null,
        val teams: List<String> = emptyList(),
        val problems: List<String> = emptyList(),
        val dryRun: Boolean = true,
    )
}

internal fun readJob(file: Path): JobConfig {
    val config = readYaml<JobFile>(file)
    val options = config.recomputation
    fun time(field: String, value: String): Long {
        if (!Regex("[0-9]{1,6}:[0-5][0-9]:[0-5][0-9]").matches(value)) {
            throw ConfigError("$file: recomputation.$field must use H:MM:SS")
        }
        return value.split(':').fold(0L) { total, part -> total * 60 + part.toLong() } * 1000
    }
    val scope = RecomputeScope(options.from?.let { time("from", it) } ?: 0, options.to?.let { time("to", it) }, options.teams, options.problems)
    val rules = config.rules.mapIndexed { index, rule -> rule.configure("$file: rules[$index]") }
    val request = RecomputeRequest(options.jobId, rules.map { it.assignment }, scope, options.dryRun)
    if (!request.valid()) throw ConfigError("$file: check recomputation.jobId, interval, team and problem IDs and unique rules. Contest-wide rules require an unfiltered job")
    val common = loadCommon(file.toAbsolutePath().parent.resolve(config.configDirectory).normalize())
    return JobConfig(common, request, rules)
}

internal fun recomputeCommand(file: Path, validateOnly: Boolean): Int = try {
    val config = readJob(file)
    if (validateOnly) {
        log.info("configuration_valid")
        0
    } else {
        val report = config.common.runWithShutdown { AutoAnalystClient(config.common.apiUrl).use { client -> recompute(client, config) } }
        println(Json.encodeToString(report))
        if (report.conflicts.isEmpty() && report.deferred.isEmpty()) 0 else 3
    }
} catch (e: ConfigError) {
    log.atError().addKeyValue("error", e.message).log("configuration_invalid")
    2
} catch (e: Exception) {
    val failure = log.atError().addKeyValue("cause", e.javaClass.simpleName)
    if (e is ApiException) failure.addKeyValue("status", e.status).addKeyValue("error", e.error?.code)
    failure.log("recomputation_failed")
    1
}

private suspend fun recompute(client: AutoAnalystClient, config: JobConfig): RecomputeReport {
    val contest = config.common.contestId
    val request = config.request
    val job = client.recompute(contest, request)
    job.report?.let { return it }
    val source = config.rules.singleOrNull { it.rule == SmallFixAfterAccepted }
    val engine = RuleEngine(config.rules)
    val index = FixIndex()
    val tasks = mutableMapOf<String, FixTask>()
    val runs = mutableMapOf<String, Run>()
    val latest = mutableMapOf<RecomputeSubject, AnalysisOutcome>()
    // Filter the final subjects only. Earlier submissions and other teams
    // still determine predecessors, rankings and historical predictions.
    withContestState { apply ->
        client.eventFeed(contest, job.generationId, through = job.throughSequence).collect { frame ->
            if (frame is WorkerFrame.Update) {
                val input = frame.data
                if (input is Run) runs[input.id] = input
                for (outcome in engine.apply(frame, apply(input))) latest[outcome.target()] = outcome
                if (source != null) {
                    index.apply(frame) { id, task ->
                        if (task == null) tasks.remove(id) else tasks[id] = task
                    }
                }
            }
        }
    }
    val recovered = job.staged.toHashSet()
    val staged = mutableSetOf<RecomputeSubject>()
    val deferred = mutableListOf<RecomputeSubject>()
    val batch = mutableListOf<AnalysisOutcome>()
    suspend fun flush() {
        if (batch.isEmpty()) return
        val receipt = client.stageRecomputation(contest, request.jobId, RecomputeBatch(batch.toList()))
        check(receipt.count == batch.size)
        batch.clear()
    }
    for ((key, result) in latest) {
        val id = key.submissionId()
        if (id != null && !request.scope.includes(runs.getValue(id))) continue
        staged.add(key)
        if (key in recovered) continue
        batch.add(result.copy(evaluatedThrough = job.throughSequence))
        if (batch.size == 100) flush()
    }
    flush()
    if (source != null) {
        for (task in tasks.values) {
            val key = RecomputeSubject(source.assignment.ruleId, task.subject)
            if (!request.scope.includes(task.current)) continue
            if (key in recovered) {
                staged.add(key)
                continue
            }
            val outcome = SmallFixAfterAccepted.evaluate(
                task,
                source.assignment,
                job.throughSequence,
                emptyMap(),
                manifest = { client.submissionFiles(contest, it, job.generationId) },
                archive = { id, ordinal -> client.submissionArchive(contest, id, ordinal, job.generationId) },
            )
            if (outcome == null) {
                deferred.add(key)
            } else {
                staged.add(key)
                batch.add(outcome)
                // Preserve completed expensive comparisons even if a later ZIP fails.
                if (task.previous != null || batch.size == 100) flush()
            }
        }
    }
    flush()
    val subjects = staged.sortedWith(compareBy(RecomputeSubject::ruleId, RecomputeSubject::subject))
    return client.finishRecomputation(contest, request.jobId, RecomputeFinish(job.throughSequence, subjects, deferred))
}
