package com.mehtasankets.mmflow.dao

import org.slf4j.LoggerFactory
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant

private val logger = LoggerFactory.getLogger("com.mehtasankets.mmflow.dao.Migrations")

/**
 * Fixed list of migration files, in order. Append new files here; do not scan the classpath.
 */
val migrationFiles = listOf("v0.sql", "v1.sql", "v2.sql", "v3.sql")

/**
 * Versions that already exist in a pre-schema_version production database.
 * These are recorded, not executed, when such a database is first seen.
 */
private val legacyMigrationVersions = listOf(0, 1, 2)

fun migrate(dbPath: String) {
    val dbFile = File(dbPath)
    dbFile.parentFile?.mkdirs()

    DriverManager.getConnection("jdbc:sqlite:$dbPath").use { connection ->
        connection.createStatement().use { statement ->
            statement.execute("PRAGMA foreign_keys = ON")
            statement.execute("PRAGMA busy_timeout = 5000")
        }

        val hadSchemaVersion = tableExists(connection, "schema_version")
        val hadExpensesTable = tableExists(connection, "expenses")
        val backupBeforeMigrations = hadSchemaVersion || hadExpensesTable

        if (!hadSchemaVersion) {
            if (hadExpensesTable) {
                // Existing production-style database. Its tables already contain v0..v2.
                connection.autoCommit = false
                try {
                    createSchemaVersionTable(connection)
                    legacyMigrationVersions.forEach { version ->
                        recordVersion(connection, version)
                    }
                    connection.commit()
                    logger.info(
                        "Existing database detected; recorded schema versions {} through {}",
                        legacyMigrationVersions.first(),
                        legacyMigrationVersions.last()
                    )
                } catch (e: Exception) {
                    connection.rollback()
                    throw e
                } finally {
                    connection.autoCommit = true
                }
            } else {
                createSchemaVersionTable(connection)
            }
        }

        val appliedVersions = fetchAppliedVersions(connection)
        migrationFiles.forEachIndexed { version, resourceName ->
            if (version !in appliedVersions) {
                applyMigration(connection, dbPath, backupBeforeMigrations, version, resourceName)
            }
        }

        warnAboutMalformedSharedWith(connection)
    }
}

private fun applyMigration(
    connection: Connection,
    dbPath: String,
    backup: Boolean,
    version: Int,
    resourceName: String
) {
    if (backup) {
        backupDatabase(connection, dbPath, version)
    }
    connection.autoCommit = false
    try {
        executeSqlStatements(connection, loadResource(resourceName))
        recordVersion(connection, version)
        connection.commit()
        logger.info("Applied migration {} (version {})", resourceName, version)
    } catch (e: Exception) {
        connection.rollback()
        throw e
    } finally {
        connection.autoCommit = true
    }
}

private fun backupDatabase(connection: Connection, dbPath: String, version: Int) {
    val dbFile = File(dbPath)
    if (version == 0 || !dbFile.exists() || dbFile.length() == 0L) {
        return
    }
    val backup = File(dbFile.parentFile, "${dbFile.name}.bak-$version-${System.currentTimeMillis()}")
    val backupPath = backup.absolutePath.replace("'", "''")
    connection.createStatement().use { statement ->
        statement.execute("VACUUM INTO '$backupPath'")
    }
    logger.info("Backed up database to {}", backup.absolutePath)
}

private fun createSchemaVersionTable(connection: Connection) {
    connection.createStatement().use { statement ->
        statement.executeUpdate(
            """
            CREATE TABLE IF NOT EXISTS schema_version (
                version INTEGER PRIMARY KEY,
                applied_at TEXT NOT NULL
            )
            """.trimIndent()
        )
    }
}

private fun fetchAppliedVersions(connection: Connection): Set<Int> {
    val versions = mutableSetOf<Int>()
    connection.prepareStatement("SELECT version FROM schema_version").use { statement ->
        statement.executeQuery().use { rs ->
            while (rs.next()) {
                versions.add(rs.getInt("version"))
            }
        }
    }
    return versions
}

private fun recordVersion(connection: Connection, version: Int) {
    connection.prepareStatement(
        "INSERT INTO schema_version (version, applied_at) VALUES (?, ?)"
    ).use { statement ->
        statement.setInt(1, version)
        statement.setString(2, Instant.now().toString())
        statement.executeUpdate()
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

private fun warnAboutMalformedSharedWith(connection: Connection) {
    if (!tableExists(connection, "expense_sheets")) {
        return
    }
    connection.prepareStatement(
        "SELECT name, shared_with FROM expense_sheets WHERE shared_with IS NOT NULL AND shared_with <> ''"
    ).use { statement ->
        statement.executeQuery().use { rs ->
            while (rs.next()) {
                val sharedWith = rs.getString("shared_with")
                if (sharedWith != null && sharedWith.isNotBlank() &&
                    sharedWith.all { it == '#' || it == ',' || it == ' ' }
                ) {
                    logger.warn(
                        "Sheet '{}' has a malformed shared_with value; the owner should share it again",
                        rs.getString("name")
                    )
                }
            }
        }
    }
}

private fun loadResource(resourceName: String): String {
    val resource = Thread.currentThread().contextClassLoader.getResourceAsStream(resourceName)
        ?: error("Missing resource: $resourceName")
    return resource.bufferedReader().use { it.readText() }
}

private fun executeSqlStatements(connection: Connection, sql: String) {
    sql.split(";")
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .forEach { statement ->
            connection.createStatement().use { stmt ->
                stmt.executeUpdate(statement)
            }
        }
}
