package org.icpclive.autoanalyst.katalyzer

import org.icpclive.autoanalyst.config.ConfigError
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class ConfigurationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun registrationUsesOnlyWorkerFilesAndHashesEffectiveSettings() {
        directory.resolve("common.yaml").writeText("contestId: practice\ntimeZone: UTC\napiUrl: http://localhost:8100")
        val file = directory.resolve("workers").createDirectories().resolve("extra.yaml")
        fun read(rules: String): String {
            file.writeText("scoreboard: false\nrules: [$rules]")
            return loadConfiguration(directory, "extra", null).registration.rules.single().configHash
        }
        file.writeText("scoreboard: true\nscoreboardMinInterval: 500ms")
        assertEquals(500, loadConfiguration(directory, "extra", null).scoreboardMinIntervalMs)
        file.writeText("scoreboard: true\nscoreboardMinInterval: -1s")
        assertFailsWith<ConfigError> { loadConfiguration(directory, "extra", null) }
        val source = "{type: SmallFixAfterAccepted, version: v1}"
        read(source)
        file.writeText("scoreboard: true\nrules: [$source]")
        assertFailsWith<ConfigError> { loadConfiguration(directory, "extra", null) }
        assertFailsWith<ConfigError> { read("$source, {type: RankingChange, version: v1}") }
        val rejected = read("{type: RejectedSubmissions, version: v1}")
        assertEquals(rejected, read("{type: RejectedSubmissions, version: v1, settings: {normalRankThreshold: 10}}"))
        assertNotEquals(rejected, read("{type: RejectedSubmissions, version: v1, settings: {normalRankThreshold: 0}}"))
        val first = read("{type: RankPredictor, version: v1}")
        assertEquals(first, read("{type: RankPredictor, version: v1, settings: {freezeRankThreshold: 10, rankThreshold: 10}}"))
        assertNotEquals(first, read("{type: RankPredictor, version: v1, settings: {rankThreshold: 2}}"))
        assertEquals(
            read("{type: RankPredictor, version: v1, settings: {rankThreshold: 2}}"),
            read("{type: RankPredictor, version: v1, settings: {rankThreshold: 2, freezeRankThreshold: 2}}"),
        )
        for (invalid in listOf(
            "{type: RejectedSubmissions, version: v1, settings: {normalRankThreshold: -1}}",
            "{type: unknown, version: v1}",
            "{type: RankingChange, version: v2}",
            "{type: RankingChange, version: v1, settings: {breakingPrioRanks: 12}}",
            "{type: RankPredictor, version: v1, settings: {rankThreshold: -1}}",
            "{type: RankPredictor, version: v1, settings: {rankThreshold: bad}}",
            "{type: ProblemFirstSolved, version: v1, settings: {typo: 1}}",
            "{type: ProblemFirstSolved, version: v1, typo: x}",
            "{type: RankingChange, version: v1}, {type: RankingChange, version: v1}",
        )) {
            assertFailsWith<ConfigError> { read(invalid) }
        }
        assertFailsWith<ConfigError> { loadConfiguration(directory, "../api", null) }
    }
}
