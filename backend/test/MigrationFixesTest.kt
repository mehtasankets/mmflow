package com.mehtasankets.mmflow

import com.mehtasankets.mmflow.dao.migrate
import java.io.File
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import kotlin.test.*

class MigrationFixesTest {
    private lateinit var tempDirectory: File
    private lateinit var dbFile: File

    @BeforeTest
    fun setUp() {
        tempDirectory = Files.createTempDirectory("mmflow-migration-test").toFile()
        dbFile = File(tempDirectory, "mmflow.db")
    }

    @AfterTest
    fun tearDown() {
        tempDirectory.deleteRecursively()
    }

    @Test
    fun `fresh database ends with v0 to v3 tables and recorded versions`() {
        migrate(dbFile.path)

        connect().use { connection ->
            assertTrue(tableExists(connection, "expenses"))
            assertTrue(tableExists(connection, "expense_sheets"))
            assertTrue(tableExists(connection, "devices"))
            assertTrue(tableExists(connection, "raw_sms"))
            assertTrue(tableExists(connection, "expense_candidates"))
            assertTrue(tableExists(connection, "merchant_categories"))
            assertTrue(tableExists(connection, "schema_version"))
            assertEquals(listOf(0, 1, 2, 3), versions(connection))
        }
    }

    @Test
    fun `existing v2 database records legacy versions and applies v3 without data changes`() {
        DriverManager.getConnection("jdbc:sqlite:${dbFile.path}").use { connection ->
            listOf("v0.sql", "v1.sql", "v2.sql").forEach { resource ->
                executeSql(connection, loadResource(resource))
            }
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "INSERT INTO expenses (date, description, category, paid_by, amount, expense_sheet_name) " +
                        "VALUES ('2024-01-15T00:00:00Z', 'marker', 'Groceries', 'owner', 10.0, 'Monthly Expenses')"
                )
            }
        }

        migrate(dbFile.path)

        connect().use { connection ->
            assertEquals(listOf(0, 1, 2, 3), versions(connection))
            assertEquals(1, count(connection, "expenses"))
            assertTrue(tableExists(connection, "devices"))
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT description FROM expenses").use { rs ->
                    assertTrue(rs.next())
                    assertEquals("marker", rs.getString("description"))
                }
            }
        }
        assertTrue(
            tempDirectory.listFiles().orEmpty().any { it.name.startsWith("mmflow.db.bak-3-") },
            "v3 should back up the existing database before applying"
        )
    }

    @Test
    fun `running migrate twice is a no-op`() {
        migrate(dbFile.path)
        val firstRun = connect().use { connection ->
            appliedAt(connection) to versions(connection)
        }

        migrate(dbFile.path)

        val secondRun = connect().use { connection ->
            appliedAt(connection) to versions(connection)
        }
        assertEquals(firstRun, secondRun)
        assertFalse(tempDirectory.listFiles().orEmpty().any { it.name.contains(".bak-") })
    }

    private fun connect(): Connection = DriverManager.getConnection("jdbc:sqlite:${dbFile.path}")

    private fun loadResource(resourceName: String): String {
        val resource = javaClass.classLoader.getResourceAsStream(resourceName)
            ?: error("Missing resource: $resourceName")
        return resource.bufferedReader().use { it.readText() }
    }

    private fun executeSql(connection: Connection, sql: String) {
        sql.split(";")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { statement ->
                connection.createStatement().use { stmt ->
                    stmt.executeUpdate(statement)
                }
            }
    }

    private fun tableExists(connection: Connection, tableName: String): Boolean {
        connection.prepareStatement(
            "SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?"
        ).use { statement ->
            statement.setString(1, tableName)
            statement.executeQuery().use { rs ->
                return rs.next()
            }
        }
    }

    private fun versions(connection: Connection): List<Int> {
        val result = mutableListOf<Int>()
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT version FROM schema_version ORDER BY version").use { rs ->
                while (rs.next()) {
                    result.add(rs.getInt("version"))
                }
            }
        }
        return result
    }

    private fun appliedAt(connection: Connection): List<Pair<Int, String>> {
        val result = mutableListOf<Pair<Int, String>>()
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT version, applied_at FROM schema_version ORDER BY version").use { rs ->
                while (rs.next()) {
                    result.add(rs.getInt("version") to rs.getString("applied_at"))
                }
            }
        }
        return result
    }

    private fun count(connection: Connection, table: String): Int {
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM $table").use { rs ->
                rs.next()
                return rs.getInt(1)
            }
        }
    }
}
