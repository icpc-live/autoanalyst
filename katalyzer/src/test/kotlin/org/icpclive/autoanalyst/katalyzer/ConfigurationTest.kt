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
        val first = read("{type: sample, version: v1, settings: {x: abc, y: def}}")
        assertEquals(first, read("{type: sample, version: v1, settings: {y: def, x: abc}}"))
        assertNotEquals(first, read("{type: sample, version: v1, settings: {x: abc}}"))
        assertFailsWith<ConfigError> { read("{type: sample, version: v1}, {type: sample, version: v2}") }
        assertFailsWith<ConfigError> { read("{type: sample, version: v1, typo: x}") }
        assertFailsWith<ConfigError> { loadConfiguration(directory, "../api", null) }
    }
}
