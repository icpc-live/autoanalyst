package org.icpclive.autoanalyst.analyzer

import kotlinx.coroutines.delay
import org.icpclive.autoanalyst.model.v1.Edit
import org.icpclive.autoanalyst.model.v1.EditBatch
import org.icpclive.autoanalyst.model.v1.EditReceipt

internal fun History.extract(previous: Capture?, commit: String, capture: Capture): EditBatch {
    val edits = mutableListOf<Edit>()
    for ((team, files) in capture.teams) {
        val before = previous?.teams?.get(team).orEmpty().associateBy { it.path }
        val after = files.associateBy { it.path }
        for (path in (before.keys + after.keys).sorted()) {
            val old = before[path]
            val file = after[path]
            if (old == file) continue
            val save = file?.autosavedAt?.takeIf { old?.autosavedAt != it }
            if (old != null && file != null && file.blob == old.blob && file.modifiedAt == old.modifiedAt && save == null) continue
            val (added, removed) = when {
                file == null -> 0 to requireNotNull(old).lineCount

                old == null -> file.lineCount to 0

                file.blob == old.blob -> 0 to 0

                else -> {
                    val counts = git("diff", "--no-ext-diff", "--no-textconv", "--text", "--numstat", old.blob, file.blob).split('\t')
                    counts[0].toInt() to counts[1].toInt()
                }
            }
            val time = if (file == null) capture.capturedAt else maxOf(file.modifiedAt, save ?: file.modifiedAt)
            edits.add(Edit(team, path, time, file?.size ?: 0, file?.lineCount ?: 0, added, removed, file?.languageId ?: old?.languageId, blobId = file?.blob, autosavedAt = save, deleted = file == null))
        }
    }
    return EditBatch(capture.source, capture.capturedAt, edits, "capture-$commit")
}

internal enum class Mode { RESUME, SCAN, SIMULATE }

internal suspend fun History.drain(config: Configuration, mode: Mode, submit: suspend (String, EditBatch) -> EditReceipt) {
    var cursor = if (mode == Mode.RESUME) ack() else null
    var previous = cursor?.let(::read)
    suspend fun process(commit: String, current: Capture) {
        require(current.contestId == config.common.contestId && current.source == config.settings.source)
        val batch = extract(previous, commit, current)
        if (batch.edits.isNotEmpty()) {
            val receipt = submit(commit, batch)
            check(receipt == EditReceipt(batch.source, commit, batch.edits.size))
        }
        if (mode == Mode.RESUME) acknowledge(commit, cursor)
        previous = current
        cursor = commit
    }
    if (mode == Mode.SIMULATE) {
        replay(config.settings.simulationRate, { delay(it) }, ::process)
    } else {
        for (commit in commits(cursor))process(commit, read(commit))
    }
}
