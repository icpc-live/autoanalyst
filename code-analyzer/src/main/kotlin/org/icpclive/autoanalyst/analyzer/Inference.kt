package org.icpclive.autoanalyst.analyzer

import kotlinx.serialization.json.Json
import java.security.MessageDigest

internal fun identity(value: String) = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()).toHexString()
internal data class Guess(val problemId: String?, val method: String)
internal const val ALGORITHM = "filename-v1"

internal class Inference(private val settings: Settings, private val labels: Map<String, String>) {
    private val keywords = settings.keywords.filterKeys { it in labels }.flatMap { (id, words) -> words.map { id to it.lowercase() } }
    val configHash = identity(
        Json.encodeToString(
            listOf(
                Json.encodeToString(labels),
                Json.encodeToString(settings.extensions),
                Json.encodeToString(settings.keywords),
                Json.encodeToString(settings.decorations),
                Json.encodeToString(settings.teamDecorations),
            ),
        ),
    )

    fun guess(team: String, path: String): Guess {
        val dirs = path.lowercase().split('/')
        val file = dirs.last()
        if (file.substringAfterLast('.', "") !in settings.extensions) return Guess(null, "unsupported")
        val strips = (settings.decorations + settings.teamDecorations[team].orEmpty()).map { it.lowercase() }
        fun strip(value: String): String {
            var name = value
            do {
                val size = name.length
                for (part in strips) {
                    name = name.replace(part, "")
                }
            } while (name.length != size)
            return name
        }
        val raw = file.substringBeforeLast('.')
        val name = strip(raw)
        val folders = dirs.dropLast(1).map(::strip)
        fun exact(text: String, prefix: String): Guess? {
            for ((id, word) in keywords) {
                if (text == word) return Guess(id, prefix + "keyword")
            }
            for ((id, label) in labels) {
                val pattern = label.lowercase()
                if (pattern.isNotEmpty() && text.length >= pattern.length && text.indices.all { text[it] == pattern[it % pattern.length] }) return Guess(id, prefix + "label")
            }
            return null
        }
        exact(name, "")?.let { return it }
        for (dir in folders) {
            exact(dir, "directory-")?.let { return it }
        }
        for ((id, word) in keywords) {
            if (word in raw) return Guess(id, "partial-keyword")
        }
        for ((id, label) in labels) {
            val pattern = label.lowercase()
            if (pattern.isEmpty() || raw.length <= pattern.length) continue
            val prefix = raw.startsWith(pattern) && !raw[pattern.length].isLetter()
            val suffix = raw.endsWith(pattern) && !raw[raw.lastIndex - pattern.length].isLetter()
            if (prefix || suffix) return Guess(id, "delimited-label")
        }
        for (dir in folders) {
            for ((id, word) in keywords) {
                if (word in dir) return Guess(id, "partial-directory")
            }
        }
        for ((id, word) in keywords) {
            if (close(word, name)) return Guess(id, "approximate")
        }
        for (dir in folders) {
            for ((id, word) in keywords) {
                if (close(word, dir)) return Guess(id, "approximate-directory")
            }
        }
        return Guess(null, "unclassified")
    }
}

// The legacy threshold allows one edit per four keyword characters.
private fun close(word: String, value: String): Boolean {
    val limit = word.length / 4
    if (limit == 0 || kotlin.math.abs(word.length - value.length) > limit) return false
    var row = IntArray(value.length + 1) { it }
    for ((i, ch) in word.withIndex()) {
        val next = IntArray(row.size)
        next[0] = i + 1
        for (j in value.indices) next[j + 1] = minOf(row[j + 1] + 1, next[j] + 1, row[j] + if (ch == value[j]) 0 else 1)
        row = next
    }
    return row.last() <= limit
}
