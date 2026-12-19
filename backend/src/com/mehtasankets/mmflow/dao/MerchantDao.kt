package com.mehtasankets.mmflow.dao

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
}
