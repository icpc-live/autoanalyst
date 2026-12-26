package org.icpclive.autoanalyst.api

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class ConfigurationTest {
    @TempDir
    lateinit var directory: Path

    private val common get() = directory.resolve("common.yaml")
    private val api get() = directory.resolve("api.yaml")
    private val database = "database: {name: example, user: test, passwordFile: password}"

    @BeforeEach
    fun configure() {
        common.writeText("contestId: 007\napiUrl: http://localhost:8100\ntimeZone: UTC\n")
        directory.resolve("password").writeText("test-password")
        api.writeText(database)
    }

    @Test
    fun defaultsAndExplicitFilesOnly() {
        val previous = System.setProperty("internal.port", "9999")
        try {
            val config = loadConfiguration(directory)
            assertEquals("007", config.common.contestId)
            assertEquals(Listener(8100), config.api.internal)
            assertEquals(Listener(8099), config.api.external)
            assertEquals(Duration.ofSeconds(30), config.api.shutdownGracePeriod)
        } finally {
            if (previous == null) System.clearProperty("internal.port") else System.setProperty("internal.port", previous)
        }
    }

    @Test
    fun configurationDoesNotExpandEnvironmentVariables() {
        common.writeText("contestId: '${'$'}{HOME}'\napiUrl: http://localhost\ntimeZone: UTC")
        rejected("common.yaml", "contestId does not support substitutions")
    }

    @Test
    fun relativeAndAbsoluteMountedSecrets() {
        val secret = directory.resolve("password")
        for (path in listOf(secret.fileName, secret)) {
            api.writeText("database: {name: example, user: test, passwordFile: '$path'}")
            secret.writeText(" keep spaces \r\n")
            val config = loadConfiguration(directory)
            assertEquals(secret, config.api.database.passwordFile)
            assertEquals(" keep spaces ", config.databasePassword.value)
            assertFalse(config.databasePassword.toString().contains("keep spaces"))
            secret.writeText("\n")
            rejected("api.yaml", "database.passwordFile")
        }
    }

    @Test
    fun invalidApiSettingsIdentifyTheField() {
        for ((yaml, field) in listOf(
            "external: {port: 8100}" to "external.port",
            "external: {port: 65536}" to "external.port",
            "internal: {port: 0}" to "internal.port",
            "internal: {port: BAD_VALUE}" to "internal.port",
            "internal: {host: ' ' , port: 8100}" to "internal.host",
            "internal: {port: 8100, port: 8111}" to "internal.port",
            "internal: {port: 8100, typo: BAD_VALUE}" to "internal.typo",
            "database: {user: test, name: practice, password: BAD_VALUE}" to "database.passwordFile",
            "database: {user: test, name: practice, passwordFile: missing}" to "database.passwordFile",
            "shutdownGracePeriod: 0s" to "shutdownGracePeriod",
            "shutdownGracePeriod: BAD_VALUE" to "shutdownGracePeriod",
            "typo: BAD_VALUE" to "typo",
            "bad: [BAD_VALUE" to "line",
            "external: {port: 9090}\n---\nignored: BAD_VALUE" to "line",
        )) {
            api.writeText(if (yaml.startsWith("database:")) yaml else "$database\n$yaml")
            rejected("api.yaml", field)
        }
        api.writeText("{}")
        rejected("api.yaml", "database")
    }

    @Test
    fun invalidCommonSettings() {
        common.writeText("contestId: example\ntimeZone: UTC")
        rejected("common.yaml", "apiUrl")
        common.writeText("contestId: example\ntimeZone: UTC\napiUrl: http://user:BAD_VALUE@localhost")
        rejected("common.yaml", "apiUrl")
        common.writeText("contestId: example\ntimeZone: BAD_VALUE\napiUrl: http://localhost")
        rejected("common.yaml", "timeZone")
        common.toFile().delete()
        rejected("common.yaml", "cannot read")
    }

    private fun rejected(file: String, field: String) {
        val error = assertFailsWith<ConfigError>("Expected failure for $field") { loadConfiguration(directory) }
        val message = error.message.orEmpty()
        assertContains(message, file)
        assertContains(message, field)
        assertFalse("BAD_VALUE" in message)
    }
}
