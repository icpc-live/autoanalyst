package org.icpclive.autoanalyst.api

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.flywaydb.core.Flyway
import org.jdbi.v3.core.Handle
import org.jdbi.v3.core.Jdbi
import org.postgresql.ds.PGSimpleDataSource
import java.sql.SQLException
import javax.sql.DataSource

internal class Database private constructor(private val pool: HikariDataSource) : AutoCloseable {
    private val jdbi = Jdbi.create(pool)

    suspend fun <T> transaction(block: (Handle) -> T): T = withContext(Dispatchers.IO) {
        jdbi.inTransaction<T, Exception> { block(it) }
    }

    suspend fun available(): Boolean = withContext(Dispatchers.IO) {
        try {
            pool.connection.use { connection ->
                val valid = connection.isValid(1)
                if (!valid) pool.evictConnection(connection)
                valid
            }
        } catch (_: SQLException) {
            false
        }
    }

    override fun close() = pool.close()

    companion object {
        fun open(config: DatabaseConfig, password: Secret): Database {
            val postgres = PGSimpleDataSource().apply {
                serverNames = arrayOf(config.host)
                portNumbers = intArrayOf(config.port)
                databaseName = config.name
                currentSchema = "public"
                user = config.user
                this.password = password.value
                connectTimeout = 5
                applicationName = "autoanalyst-api"
            }
            val pool = HikariDataSource(
                HikariConfig().apply {
                    dataSource = postgres
                    poolName = "autoanalyst"
                    minimumIdle = 1
                    connectionTimeout = 3000
                    validationTimeout = 1000
                },
            )
            try {
                migrate(pool)
                return Database(pool)
            } catch (failure: Throwable) {
                pool.close()
                throw failure
            }
        }
    }
}

internal fun migrate(source: DataSource, location: String = "classpath:db/migration") {
    Flyway.configure()
        .dataSource(source)
        .defaultSchema("public")
        .locations(location)
        .failOnMissingLocations(true)
        .validateMigrationNaming(true)
        .ignoreMigrationPatterns(*emptyArray<String>()) // Reject a database ahead of this release.
        .baselineOnMigrate(false)
        .cleanDisabled(true)
        .placeholderReplacement(false)
        .load()
        .migrate()
}
