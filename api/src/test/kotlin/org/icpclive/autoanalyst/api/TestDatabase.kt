package org.icpclive.autoanalyst.api

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import java.util.UUID
import javax.sql.DataSource

// Zonky shuts down the shared server at test JVM exit. Each test gets its own database.
internal class TestDatabase(empty: Boolean = false) {
    val name = "test_" + UUID.randomUUID().toString().replace("-", "")
    val port = server.port
    val source: DataSource = server.getDatabase("postgres", name)

    init {
        val template = if (empty) "template0" else "template1"
        server.postgresDatabase.connection.use { connection ->
            connection.createStatement().use { it.execute("CREATE DATABASE $name TEMPLATE $template") }
        }
    }

    fun execute(sql: String) {
        source.connection.use { connection ->
            connection.createStatement().use { it.execute(sql) }
        }
    }

    fun withConnectionsDisabled(check: () -> Unit) {
        server.postgresDatabase.connection.use { admin ->
            admin.createStatement().use { statement ->
                statement.execute("ALTER DATABASE $name ALLOW_CONNECTIONS false")
                try {
                    statement.execute("SELECT pg_terminate_backend(pid, 3000) FROM pg_stat_activity WHERE datname = '$name'")
                    check()
                } finally {
                    statement.execute("ALTER DATABASE $name ALLOW_CONNECTIONS true")
                }
            }
        }
    }

    companion object {
        private val server = EmbeddedPostgres.builder()
            .setLocaleConfig("locale", "C")
            .start()
            .also { migrate(it.templateDatabase) }
    }
}
