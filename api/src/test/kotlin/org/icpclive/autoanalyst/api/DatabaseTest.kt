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
    fun contestUpgradeMatchesAFoldedFreshSchema() {
        val upgraded = TestDatabase()
        upgraded.execute("INSERT INTO contest(id) VALUES ('practice')")
        val column = "label text NOT NULL DEFAULT 'Practice'"
        val index = "CREATE INDEX contest_label ON public.contest(label);"
        upgraded.upgrade("ALTER TABLE public.contest ADD COLUMN $column; $index")
        val fresh = TestDatabase(empty = true)
        val folded = directory.resolve("folded").toFile()
        assertTrue(folded.mkdir())
        val baseline = directory.resolve("V1__schema.sql").toFile().readText()
        folded.resolve("V1__schema.sql").writeText(
            baseline.replaceFirst("\n);", ",\n    $column\n);\n$index"),
        )
        migrate(fresh.source, "filesystem:$folded")
        assertEquals(2, upgraded.count("flyway_schema_history"))
        assertEquals(1, fresh.count("flyway_schema_history"))
        assertEquals(1, upgraded.count("contest WHERE label = 'Practice'"))
        assertEquals(fresh.catalog(), upgraded.catalog())
    }

    // Compare definitions, including defaults and generated expressions. OIDs,
    // sequence positions, Flyway records and the existing contest rows differ.
    private fun TestDatabase.catalog() = source.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(
                """
                WITH relations AS (
                    SELECT oid, relname, relkind FROM pg_class WHERE relnamespace='public'::regnamespace
                    AND relkind IN ('r','v','S')
                )
                SELECT definition FROM (
                    SELECT concat_ws('|', c.relname, c.relkind, a.attnum, a.attname, format_type(a.atttypid,a.atttypmod),
                        a.attnotnull, a.attidentity, a.attgenerated, pg_get_expr(d.adbin,d.adrelid)) definition
                    FROM relations c JOIN pg_attribute a ON a.attrelid=c.oid
                    LEFT JOIN pg_attrdef d ON d.adrelid=c.oid AND d.adnum=a.attnum
                    WHERE a.attnum>0 AND NOT a.attisdropped
                    UNION ALL SELECT concat_ws('|', relname, conname, pg_get_constraintdef(p.oid))
                        FROM relations c JOIN pg_constraint p ON p.conrelid=c.oid
                    UNION ALL SELECT indexdef FROM pg_indexes WHERE schemaname='public'
                    UNION ALL SELECT pg_get_viewdef(oid) FROM relations WHERE relkind='v'
                    UNION ALL SELECT concat_ws('|', relname, seqstart, seqincrement, seqmax, seqmin, seqcache, seqcycle)
                        FROM relations c JOIN pg_sequence s ON s.seqrelid=c.oid
                ) definitions ORDER BY definition
                """.trimIndent(),
            ).use { result -> buildList { while (result.next()) add(result.getString(1)) } }
        }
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

    private fun TestDatabase.open() = Database.open(DatabaseConfig(name, "postgres", directory.resolve("unused"), port = port), Secret("test"))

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
