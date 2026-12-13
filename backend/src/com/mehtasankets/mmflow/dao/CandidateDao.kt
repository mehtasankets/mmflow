package com.mehtasankets.mmflow.dao

import com.mehtasankets.mmflow.domain.ExpenseCandidate
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant

class CandidateDao(private val db: Db) {
    fun insert(candidate: ExpenseCandidate): Long = db.withTransaction { connection ->
        insertCandidate(connection, candidate)
    }

    fun insertAndMarkRawParsed(candidate: ExpenseCandidate): Long = db.withTransaction { connection ->
        val id = insertCandidate(connection, candidate)
        connection.prepareStatement(
            "UPDATE raw_sms SET status = 'PARSED' WHERE id = ?"
        ).use { statement ->
            statement.setLong(1, candidate.rawSmsId)
            statement.executeUpdate()
        }
        id
    }

    fun findById(id: Long): ExpenseCandidate? = db.withConnection { connection ->
        connection.prepareStatement(
            """
            SELECT id, raw_sms_id, expense_sheet_name, paid_by, date, amount, direction,
                   merchant, merchant_key, description, category, instrument, txn_ref,
                   confidence, note, suggestion, related_candidate_id, status, expense_id,
                   created_at, reviewed_at, reviewed_by
            FROM expense_candidates WHERE id = ?
            """.trimIndent()
        ).use { statement ->
            statement.setLong(1, id)
            statement.executeQuery().use { rs ->
                if (rs.next()) readCandidate(rs) else null
            }
        }
    }

    fun findByRawSmsId(rawSmsId: Long): ExpenseCandidate? = db.withConnection { connection ->
        connection.prepareStatement(
            """
            SELECT id, raw_sms_id, expense_sheet_name, paid_by, date, amount, direction,
                   merchant, merchant_key, description, category, instrument, txn_ref,
                   confidence, note, suggestion, related_candidate_id, status, expense_id,
                   created_at, reviewed_at, reviewed_by
            FROM expense_candidates WHERE raw_sms_id = ?
            """.trimIndent()
        ).use { statement ->
            statement.setLong(1, rawSmsId)
            statement.executeQuery().use { rs ->
                if (rs.next()) readCandidate(rs) else null
            }
        }
    }

    fun findAll(): List<ExpenseCandidate> = db.withConnection { connection ->
        connection.prepareStatement(
            """
            SELECT id, raw_sms_id, expense_sheet_name, paid_by, date, amount, direction,
                   merchant, merchant_key, description, category, instrument, txn_ref,
                   confidence, note, suggestion, related_candidate_id, status, expense_id,
                   created_at, reviewed_at, reviewed_by
            FROM expense_candidates ORDER BY id
            """.trimIndent()
        ).use { statement ->
            statement.executeQuery().use { rs ->
                val rows = mutableListOf<ExpenseCandidate>()
                while (rs.next()) {
                    rows.add(readCandidate(rs))
                }
                rows
            }
        }
    }

    fun findCategories(expenseSheetName: String): List<String> = db.withConnection { connection ->
        connection.prepareStatement(
            """
            SELECT DISTINCT category FROM expenses
            WHERE expense_sheet_name = ? AND category IS NOT NULL AND category <> ''
            ORDER BY category
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, expenseSheetName)
            statement.executeQuery().use { rs ->
                val categories = mutableListOf<String>()
                while (rs.next()) {
                    categories.add(rs.getString("category"))
                }
                categories
            }
        }
    }

    private fun insertCandidate(connection: Connection, candidate: ExpenseCandidate): Long {
        connection.prepareStatement(
            """
            INSERT INTO expense_candidates
                (raw_sms_id, expense_sheet_name, paid_by, date, amount, direction, merchant,
                 merchant_key, description, category, instrument, txn_ref, confidence, note,
                 suggestion, related_candidate_id, status, expense_id, created_at, reviewed_at,
                 reviewed_by)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
        ).use { statement ->
            statement.setLong(1, candidate.rawSmsId)
            statement.setString(2, candidate.expenseSheetName)
            statement.setString(3, candidate.paidBy)
            statement.setString(4, candidate.date.toString())
            statement.setDouble(5, candidate.amount)
            statement.setString(6, candidate.direction)
            statement.setString(7, candidate.merchant)
            statement.setString(8, candidate.merchantKey)
            statement.setString(9, candidate.description)
            statement.setString(10, candidate.category)
            statement.setString(11, candidate.instrument)
            statement.setString(12, candidate.txnRef)
            if (candidate.confidence == null) {
                statement.setNull(13, Types.REAL)
            } else {
                statement.setDouble(13, candidate.confidence)
            }
            statement.setString(14, candidate.note)
            statement.setString(15, candidate.suggestion)
            if (candidate.relatedCandidateId == null) {
                statement.setNull(16, Types.INTEGER)
            } else {
                statement.setLong(16, candidate.relatedCandidateId)
            }
            statement.setString(17, candidate.status)
            if (candidate.expenseId == null) {
                statement.setNull(18, Types.INTEGER)
            } else {
                statement.setLong(18, candidate.expenseId)
            }
            statement.setString(19, candidate.createdAt.toString())
            statement.setString(20, candidate.reviewedAt?.toString())
            statement.setString(21, candidate.reviewedBy)
            statement.executeUpdate()
        }
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT last_insert_rowid()").use { rs ->
                rs.next()
                return rs.getLong(1)
            }
        }
    }

    private fun readCandidate(rs: ResultSet): ExpenseCandidate {
        return ExpenseCandidate(
            id = rs.getLong("id"),
            rawSmsId = rs.getLong("raw_sms_id"),
            expenseSheetName = rs.getString("expense_sheet_name"),
            paidBy = rs.getString("paid_by"),
            date = Instant.parse(rs.getString("date")),
            amount = rs.getDouble("amount"),
            direction = rs.getString("direction"),
            merchant = rs.getString("merchant"),
            merchantKey = rs.getString("merchant_key"),
            description = rs.getString("description"),
            category = rs.getString("category"),
            instrument = rs.getString("instrument"),
            txnRef = rs.getString("txn_ref"),
            confidence = rs.getDouble("confidence").takeUnless { rs.wasNull() },
            note = rs.getString("note"),
            suggestion = rs.getString("suggestion"),
            relatedCandidateId = rs.getLong("related_candidate_id").takeUnless { rs.wasNull() },
            status = rs.getString("status"),
            expenseId = rs.getLong("expense_id").takeUnless { rs.wasNull() },
            createdAt = Instant.parse(rs.getString("created_at")),
            reviewedAt = rs.getString("reviewed_at")?.let { Instant.parse(it) },
            reviewedBy = rs.getString("reviewed_by")
        )
    }
}
