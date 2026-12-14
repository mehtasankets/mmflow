package com.mehtasankets.mmflow.dao

import java.sql.Connection
import java.time.Instant

class MerchantDao(private val db: Db) {
    fun topMerchants(expenseSheetName: String, limit: Int = 100): List<Pair<String, String>> =
        db.withConnection { connection ->
            connection.prepareStatement(
                """
                SELECT merchant_key, category FROM merchant_categories
                WHERE expense_sheet_name = ?
                ORDER BY hits DESC, merchant_key ASC
                LIMIT ?
                """.trimIndent()
            ).use { statement ->
                statement.setString(1, expenseSheetName)
                statement.setInt(2, limit)
                statement.executeQuery().use { rs ->
                    val merchants = mutableListOf<Pair<String, String>>()
                    while (rs.next()) {
                        merchants.add(rs.getString("merchant_key") to rs.getString("category"))
                    }
                    merchants
                }
            }
        }

    internal fun trustedCategory(
        connection: Connection,
        expenseSheetName: String,
        merchantKey: String
    ): String? {
        return connection.prepareStatement(
            """
            SELECT category, hits FROM merchant_categories
            WHERE expense_sheet_name = ? AND merchant_key = ?
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, expenseSheetName)
            statement.setString(2, merchantKey)
            statement.executeQuery().use { rs ->
                if (rs.next() && rs.getInt("hits") >= 2) rs.getString("category") else null
            }
        }
    }

    internal fun upsertCategory(
        connection: Connection,
        expenseSheetName: String,
        merchantKey: String,
        category: String,
        updatedAt: Instant
    ) {
        val existingCategory = connection.prepareStatement(
            """
            SELECT category FROM merchant_categories
            WHERE expense_sheet_name = ? AND merchant_key = ?
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, expenseSheetName)
            statement.setString(2, merchantKey)
            statement.executeQuery().use { rs ->
                if (rs.next()) rs.getString("category") else null
            }
        }

        when (existingCategory) {
            null -> connection.prepareStatement(
                """
                INSERT INTO merchant_categories
                    (expense_sheet_name, merchant_key, category, hits, updated_at)
                VALUES (?, ?, ?, 1, ?)
                """.trimIndent()
            ).use { statement ->
                statement.setString(1, expenseSheetName)
                statement.setString(2, merchantKey)
                statement.setString(3, category)
                statement.setString(4, updatedAt.toString())
                statement.executeUpdate()
            }
            category -> connection.prepareStatement(
                """
                UPDATE merchant_categories
                SET hits = hits + 1, updated_at = ?
                WHERE expense_sheet_name = ? AND merchant_key = ?
                """.trimIndent()
            ).use { statement ->
                statement.setString(1, updatedAt.toString())
                statement.setString(2, expenseSheetName)
                statement.setString(3, merchantKey)
                statement.executeUpdate()
            }
            else -> connection.prepareStatement(
                """
                UPDATE merchant_categories
                SET category = ?, hits = 1, updated_at = ?
                WHERE expense_sheet_name = ? AND merchant_key = ?
                """.trimIndent()
            ).use { statement ->
                statement.setString(1, category)
                statement.setString(2, updatedAt.toString())
                statement.setString(3, expenseSheetName)
                statement.setString(4, merchantKey)
                statement.executeUpdate()
            }
        }
    }
}
