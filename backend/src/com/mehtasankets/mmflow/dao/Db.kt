package com.mehtasankets.mmflow.dao

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.mehtasankets.mmflow.domain.Expense
import com.mehtasankets.mmflow.domain.ExpenseSheet
import com.mehtasankets.mmflow.domain.SummaryData
import com.mehtasankets.mmflow.domain.User
import org.slf4j.LoggerFactory
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import kotlin.math.roundToInt


class Db(
    val dbPath: String = System.getenv("MMFLOW_DB_PATH")
        ?: "${System.getProperty("java.io.tmpdir")}/mmflow.db"
) {
    private val dbUrl: String
    private val objectMapper: ObjectMapper
    private val logger = LoggerFactory.getLogger(Db::class.java)

    init {
        File(dbPath).parentFile?.mkdirs()
        dbUrl = "jdbc:sqlite:$dbPath"
        objectMapper = ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
    }

    private fun createConnection(): Connection {
        val connection = DriverManager.getConnection(dbUrl)
        try {
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA foreign_keys = ON")
                statement.execute("PRAGMA busy_timeout = 5000")
            }
        } catch (e: Exception) {
            connection.close()
            throw e
        }
        return connection
    }

    private fun <T> inTransaction(block: (Connection) -> T): T {
        createConnection().use { connection ->
            connection.autoCommit = false
            try {
                val result = block(connection)
                connection.commit()
                return result
            } catch (e: Exception) {
                connection.rollback()
                throw e
            }
        }
    }

    internal fun <T> withConnection(block: (Connection) -> T): T = createConnection().use(block)

    internal fun <T> withTransaction(block: (Connection) -> T): T = inTransaction(block)

    fun fetchExpenseSheets(user: User): List<ExpenseSheet> {
        val query = """
            SELECT user_identity, name, description, shared_with FROM expense_sheets;
        """.trimIndent()
        val expenseSheets = mutableListOf<ExpenseSheet>()
        createConnection().use { conn ->
            conn.prepareStatement(query).use { stmt ->
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val expenseSheet = readExpenseSheet(rs)
                        if (expenseSheet.userIdentity == user.identity ||
                            expenseSheet.sharedWith.contains(user.identity)
                        ) {
                            expenseSheets.add(expenseSheet)
                        }
                    }
                }
            }
        }
        return expenseSheets
    }

    fun canAccessSheet(user: User, sheetName: String): Boolean {
        val query = """
            SELECT user_identity, shared_with FROM expense_sheets WHERE name = ?;
        """.trimIndent()
        createConnection().use { conn ->
            conn.prepareStatement(query).use { stmt ->
                stmt.setString(1, sheetName)
                stmt.executeQuery().use { rs ->
                    if (!rs.next()) {
                        return false
                    }
                    val owner = rs.getString("user_identity")
                    val sharedWith = rs.getString("shared_with")
                        ?.split("###")
                        ?: emptyList()
                    return owner == user.identity || sharedWith.contains(user.identity)
                }
            }
        }
    }

    fun isSheetOwner(user: User, sheetName: String): Boolean {
        val query = "SELECT user_identity FROM expense_sheets WHERE name = ?;"
        createConnection().use { conn ->
            conn.prepareStatement(query).use { stmt ->
                stmt.setString(1, sheetName)
                stmt.executeQuery().use { rs ->
                    if (!rs.next()) {
                        return false
                    }
                    return rs.getString("user_identity") == user.identity
                }
            }
        }
    }

    fun insertExpenseSheets(expenseSheets: List<ExpenseSheet>): Int {
        val query = """
            INSERT INTO expense_sheets (user_identity, name, description, shared_with)
            VALUES (?, ?, ?, ?)
        """.trimIndent()
        return inTransaction { connection ->
            connection.prepareStatement(query).use { statement ->
                for (expenseSheet in expenseSheets) {
                    statement.setString(1, expenseSheet.userIdentity)
                    statement.setString(2, expenseSheet.name)
                    statement.setString(3, expenseSheet.description)
                    statement.setString(4, serializeSharedWith(expenseSheet.sharedWith))
                    statement.addBatch()
                }
                statement.executeBatch().sum()
            }
        }
    }

    fun insertExpenses(expenses: List<Expense>): Int {
        val query = """
            INSERT INTO expenses (${getColumnNames().filter { it != "id" }.joinToString()})
            VALUES(${getColumnNames().filter { it != "id" }.joinToString { "?" }});
        """.trimIndent()
        return inTransaction { connection ->
            connection.prepareStatement(query).use { statement ->
                for (expense in expenses) {
                    statement.setString(1, expense.expenseSheetName)
                    statement.setString(2, expense.date.toString())
                    statement.setString(3, expense.description)
                    statement.setString(4, expense.category)
                    statement.setString(5, expense.paidBy)
                    statement.setDouble(6, expense.amount)
                    statement.addBatch()
                }
                statement.executeBatch().sum()
            }
        }
    }

    internal fun insertExpense(connection: Connection, expense: Expense): Long {
        connection.prepareStatement(
            """
            INSERT INTO expenses (expense_sheet_name, date, description, category, paid_by, amount)
            VALUES (?, ?, ?, ?, ?, ?)
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, expense.expenseSheetName)
            statement.setString(2, expense.date.toString())
            statement.setString(3, expense.description)
            statement.setString(4, expense.category)
            statement.setString(5, expense.paidBy)
            statement.setDouble(6, expense.amount)
            statement.executeUpdate()
        }
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT last_insert_rowid()").use { rs ->
                rs.next()
                return rs.getLong(1)
            }
        }
    }

    internal fun canAccessSheet(connection: Connection, user: User, sheetName: String): Boolean {
        connection.prepareStatement(
            "SELECT user_identity, shared_with FROM expense_sheets WHERE name = ?"
        ).use { statement ->
            statement.setString(1, sheetName)
            statement.executeQuery().use { rs ->
                if (!rs.next()) {
                    return false
                }
                val owner = rs.getString("user_identity")
                val sharedWith = rs.getString("shared_with")?.split("###") ?: emptyList()
                return owner == user.identity || sharedWith.contains(user.identity)
            }
        }
    }

    fun updateExpenses(expenses: List<Expense>): Int {
        val query = """
            UPDATE expenses 
            SET
                date = ?,
                description = ?,
                category = ?,
                paid_by = ?,
                amount = ?
            WHERE id = ?
            AND expense_sheet_name = ?
        """.trimIndent()
        return inTransaction { connection ->
            connection.prepareStatement(query).use { statement ->
                for (expense in expenses) {
                    statement.setString(1, expense.date.toString())
                    statement.setString(2, expense.description)
                    statement.setString(3, expense.category)
                    statement.setString(4, expense.paidBy)
                    statement.setDouble(5, expense.amount)
                    statement.setLong(6, expense.id)
                    statement.setString(7, expense.expenseSheetName)
                    statement.addBatch()
                }
                statement.executeBatch().sum()
            }
        }
    }

    fun deleteExpenseSheets(user: User, expenseSheetNames: List<String>): Int {
        if (expenseSheetNames.isEmpty()) {
            return 0
        }
        val placeholders = expenseSheetNames.joinToString(",") { "?" }
        val query = """
            DELETE FROM expense_sheets 
            WHERE name in ($placeholders)
            AND user_identity = ?
        """.trimIndent()
        return createConnection().use { connection ->
            connection.prepareStatement(query).use { statement ->
                expenseSheetNames.forEachIndexed { index, name ->
                    statement.setString(index + 1, name)
                }
                statement.setString(expenseSheetNames.size + 1, user.identity)
                statement.executeUpdate()
            }
        }
    }

    fun deleteExpenses(expenseSheetName: String, expenseIds: List<Long>): Int {
        if (expenseIds.isEmpty()) {
            return 0
        }
        val placeholders = expenseIds.joinToString(",") { "?" }
        val query = """
            DELETE FROM expenses 
            WHERE id in ($placeholders)
            AND expense_sheet_name = ?
        """.trimIndent()
        return createConnection().use { connection ->
            connection.prepareStatement(query).use { statement ->
                expenseIds.forEachIndexed { index, id ->
                    statement.setLong(index + 1, id)
                }
                statement.setString(expenseIds.size + 1, expenseSheetName)
                statement.executeUpdate()
            }
        }
    }

    fun fetchExpenses(expenseSheetName: String, startDateIncluding: Instant, endDateExcluding: Instant): List<Expense> {
        val query = """
            SELECT ${getColumnNames().joinToString()} FROM expenses 
            WHERE date >= ? AND date < ?
            AND expense_sheet_name = ?
            ;
        """.trimIndent()
        val expenses = mutableListOf<Expense>()
        createConnection().use { conn ->
            conn.prepareStatement(query).use { stmt ->
                stmt.setString(1, startDateIncluding.toString())
                stmt.setString(2, endDateExcluding.toString())
                stmt.setString(3, expenseSheetName)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        expenses.add(
                            Expense(
                                rs.getString("expense_sheet_name"),
                                rs.getLong("id"),
                                Instant.parse(rs.getString("date")),
                                rs.getString("description"),
                                rs.getString("category"),
                                rs.getString("paid_by"),
                                rs.getDouble("amount")

                            )
                        )
                    }
                }
            }
        }
        return expenses
    }

    fun fetchSummary(
        expenseSheetName: String,
        startDateIncluding: Instant,
        endDateExcluding: Instant,
        prevStartDateIncluding: Instant,
        prevEndDateExcluding: Instant
    ): SummaryData {
        val expenses = fetchExpenses(expenseSheetName, startDateIncluding, endDateExcluding)
        val prevExpenses = fetchExpenses(expenseSheetName, prevStartDateIncluding, prevEndDateExcluding)
        val total = expenses.map { it.amount }.sum().times(100.0).roundToInt().div(100.0)
        val previousTotal = prevExpenses.map { it.amount }.sum().times(100.0).roundToInt().div(100.0)
        val totalByCategory = expenses.groupingBy { it.category }.aggregate { _, accumulator: Double?, element, _ ->
            when (accumulator) {
                null -> element.amount
                else -> accumulator + element.amount
            }
        }.mapValues { it.value.times(100.0).roundToInt().div(100.0) }
        logger.debug("Summary total by category: {}", totalByCategory)
        val totalByUser = expenses.groupingBy { it.paidBy }.aggregate { _, accumulator: Double?, element, first ->
            if (first) {
                element.amount
            } else {
                accumulator!! + element.amount
            }
        }.mapValues { it.value.times(100.0).roundToInt().div(100.0) }
        logger.debug("Summary total by user: {}", totalByUser)
        return SummaryData(
            total,
            previousTotal,
            totalByCategory,
            totalByUser
        )
    }

    fun shareExpenseSheets(data: List<Pair<String, String>>): Int {
        val expenseSheets = fetchExpenseSheetsByNames(data.map { it.first })
        val expenseSheetsMap = expenseSheets.associateBy { it.name }
        val enrichedSheets = data.filter { expenseSheetsMap.containsKey(it.first) }.map {
            val expenseSheet = expenseSheetsMap.getValue(it.first)
            if (!expenseSheet.sharedWith.contains(it.second)) {
                expenseSheet.sharedWith.add(it.second)
            }
            expenseSheet
        }

        val query = """
            UPDATE expense_sheets 
            SET shared_with = ?
            WHERE name = ?
        """.trimIndent()
        return inTransaction { connection ->
            connection.prepareStatement(query).use { statement ->
                for (expenseSheet in enrichedSheets) {
                    statement.setString(1, serializeSharedWith(expenseSheet.sharedWith))
                    statement.setString(2, expenseSheet.name)
                    statement.addBatch()
                }
                statement.executeBatch().sum()
            }
        }
    }

    private fun fetchExpenseSheetsByNames(names: List<String>): List<ExpenseSheet> {
        if (names.isEmpty())
            return listOf()
        val placeholders = names.joinToString(",") { "?" }
        val query = """
            SELECT user_identity, name, description, shared_with FROM expense_sheets
            WHERE name in ($placeholders);
        """.trimIndent()
        val expenseSheets = mutableListOf<ExpenseSheet>()
        createConnection().use { conn ->
            conn.prepareStatement(query).use { stmt ->
                names.forEachIndexed { index, name ->
                    stmt.setString(index + 1, name)
                }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        expenseSheets.add(readExpenseSheet(rs))
                    }
                }
            }
        }
        return expenseSheets
    }

    private fun readExpenseSheet(rs: java.sql.ResultSet): ExpenseSheet {
        return ExpenseSheet(
            rs.getString("user_identity"),
            rs.getString("name"),
            rs.getString("description"),
            rs.getString("shared_with")?.split("###")?.toMutableList() ?: mutableListOf()
        )
    }

    private fun serializeSharedWith(sharedWith: List<String>): String? {
        return sharedWith.takeIf { it.isNotEmpty() }?.joinToString("###")
    }

    private fun getColumnNames() =
        listOf("expense_sheet_name", "id", "date", "description", "category", "paid_by", "amount")
}
