package org.icpclive.autoanalyst.api

import kotlinx.coroutines.runBlocking
import org.flywaydb.core.api.FlywayException
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("integration")
class DatabaseTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun freshDatabaseAndRepeatedStartupPreserveCommittedData() = runBlocking {
        val db = TestDatabase(empty = true)
        val id = "contest-'a'"
        db.open().use { database ->
            assertTrue(database.available())
            database.transaction { handle ->
                handle.createUpdate("INSERT INTO contest(id) VALUES (:id)").bind("id", id).execute()
            }
        }
        db.open().use { database ->
            val stored = database.transaction { handle ->
                handle.createQuery("SELECT id FROM contest").mapTo(String::class.java).one()
            }
            assertEquals(id, stored)
        }
        assertEquals(1, db.count("flyway_schema_history"))
    }

    @Test
    fun failedTransactionRollsBackAndReleasesConnection() = runBlocking {
        val db = TestDatabase()
        val database = db.open()
        database.use {
            assertFailsWith<IllegalStateException> {
                it.transaction { handle ->
                    handle.execute("INSERT INTO contest(id) VALUES ('rollback')")
                    error("cancel this transaction")
                }
            }
            assertEquals(0, db.count("contest"))
            assertTrue(it.available())
        }
        assertFalse(database.available())
    }

    @Test
    fun refusesUnmanagedSchema() {
        val db = TestDatabase(empty = true)
        db.execute("CREATE TABLE unrelated AS SELECT 1")
        assertFailsWith<FlywayException> { db.open().close() }
        assertEquals(1, db.count("unrelated"))
        assertFalse(db.hasTable("flyway_schema_history"))
    }

    @Test
    fun refusesCorruptBaseline() {
        val db = TestDatabase()
        db.execute("UPDATE flyway_schema_history SET checksum = 42")
        assertFailsWith<FlywayException> { db.open().close() }
        assertEquals(1, db.count("flyway_schema_history"))
    }

    @Test
    fun contestUpgradeVerifiesChecksumsAndRejectsOlderRelease() {
        val db = TestDatabase()
        db.execute("INSERT INTO contest(id) VALUES ('practice')")
        val upgrade = "ALTER TABLE contest ADD COLUMN label text"
        db.upgrade(upgrade)
        db.upgrade(upgrade)
        assertEquals(2, db.count("flyway_schema_history"))
        assertFailsWith<FlywayException> { db.upgrade("ALTER TABLE contest ADD COLUMN changed text") }
        assertFailsWith<FlywayException> { db.open().close() }
        assertEquals(1, db.count("contest"))
    }

    @Test
    fun brokenUpgradeRollsBackDDLAndCanBeRetried() {
        val db = TestDatabase()
        val create = "CREATE TABLE extra (id int);"
        assertFailsWith<FlywayException> { db.upgrade("$create SELECT 1 / 0;") }
        assertFalse(db.hasTable("extra"))
        assertEquals(1, db.count("flyway_schema_history"))
        db.upgrade(create)
        assertTrue(db.hasTable("extra"))
    }

    private fun TestDatabase.upgrade(sql: String) {
        javaClass.getResourceAsStream("/db/migration/V1__schema.sql")!!.use {
            directory.resolve("V1__schema.sql").toFile().writeBytes(it.readBytes())
        }
        directory.resolve("V2__upgrade.sql").writeText(sql)
        migrate(source, "filesystem:$directory")
    }

    private fun TestDatabase.open() =
        Database.open(DatabaseConfig(name, "postgres", directory.resolve("unused"), port = port), Secret("test"))

    private fun TestDatabase.hasTable(table: String) = source.connection.use { connection ->
        connection.metaData.getTables(null, "public", table, null).use { it.next() }
    }

    private fun TestDatabase.count(table: String): Int = source.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT count(*) FROM $table").use {
                it.next()
                it.getInt(1)
            }
        }
    }
}
