package com.mehtasankets.mmflow.dao

import com.mehtasankets.mmflow.domain.CandidateWithSms
import com.mehtasankets.mmflow.domain.ExpenseCandidate
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant

data class CandidateMatch(val id: Long, val date: Instant)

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
        findById(connection, id)
    }

    internal fun findById(connection: Connection, id: Long): ExpenseCandidate? {
        return connection.prepareStatement(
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

    fun findWithSms(expenseSheetName: String, status: String, limit: Int): List<CandidateWithSms> =
        db.withConnection { connection ->
            connection.prepareStatement(
                """
                SELECT c.id, c.raw_sms_id, c.expense_sheet_name, c.paid_by, c.date, c.amount,
                       c.direction, c.merchant, c.merchant_key, c.description, c.category,
                       c.instrument, c.txn_ref, c.confidence, c.note, c.suggestion,
                       c.related_candidate_id, c.status, c.expense_id, c.created_at,
                       c.reviewed_at, c.reviewed_by,
                       r.sender AS sms_sender, r.body AS sms_body, r.received_at AS sms_received_at
                FROM expense_candidates c
                JOIN raw_sms r ON r.id = c.raw_sms_id
                WHERE c.expense_sheet_name = ? AND c.status = ?
                ORDER BY c.date DESC, c.id DESC
                LIMIT ?
                """.trimIndent()
            ).use { statement ->
                statement.setString(1, expenseSheetName)
                statement.setString(2, status)
                statement.setInt(3, limit)
                statement.executeQuery().use { rs ->
                    val rows = mutableListOf<CandidateWithSms>()
                    while (rs.next()) {
                        rows.add(
                            CandidateWithSms(
                                candidate = readCandidate(rs),
                                sender = rs.getString("sms_sender"),
                                body = rs.getString("sms_body"),
                                receivedAt = Instant.parse(rs.getString("sms_received_at"))
                            )
                        )
                    }
                    rows
                }
            }
        }

    fun countPendingByPaidBy(expenseSheetName: String): Map<String, Int> = db.withConnection { connection ->
        connection.prepareStatement(
            """
            SELECT paid_by, COUNT(*) AS candidate_count FROM expense_candidates
            WHERE expense_sheet_name = ? AND status = 'PENDING'
            GROUP BY paid_by
            ORDER BY paid_by
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, expenseSheetName)
            statement.executeQuery().use { rs ->
                val counts = linkedMapOf<String, Int>()
                while (rs.next()) {
                    counts[rs.getString("paid_by")] = rs.getInt("candidate_count")
                }
                counts
            }
        }
    }

    internal fun markApproved(
        connection: Connection,
        id: Long,
        date: Instant,
        description: String,
        category: String?,
        amount: Double,
        paidBy: String,
        reviewedAt: Instant,
        reviewedBy: String
    ): Boolean {
        return connection.prepareStatement(
            """
            UPDATE expense_candidates
            SET status = 'APPROVED', date = ?, description = ?, category = ?,
                amount = ?, paid_by = ?, reviewed_at = ?, reviewed_by = ?
            WHERE id = ? AND status = 'PENDING'
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, date.toString())
            statement.setString(2, description)
            statement.setString(3, category)
            statement.setDouble(4, amount)
            statement.setString(5, paidBy)
            statement.setString(6, reviewedAt.toString())
            statement.setString(7, reviewedBy)
            statement.setLong(8, id)
            statement.executeUpdate() > 0
        }
    }

    internal fun markExpenseId(connection: Connection, id: Long, expenseId: Long): Boolean {
        return connection.prepareStatement(
            "UPDATE expense_candidates SET expense_id = ? WHERE id = ?"
        ).use { statement ->
            statement.setLong(1, expenseId)
            statement.setLong(2, id)
            statement.executeUpdate() > 0
        }
    }

    internal fun markIgnored(
        connection: Connection,
        id: Long,
        reviewedAt: Instant,
        reviewedBy: String
    ): Boolean {
        return connection.prepareStatement(
            """
            UPDATE expense_candidates
            SET status = 'IGNORED', reviewed_at = ?, reviewed_by = ?
            WHERE id = ?
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, reviewedAt.toString())
            statement.setString(2, reviewedBy)
            statement.setLong(3, id)
            statement.executeUpdate() > 0
        }
    }

    internal fun findByTxnRef(
        connection: Connection,
        expenseSheetName: String,
        txnRef: String,
        direction: String,
        paidBy: String
    ): CandidateMatch? {
        return connection.prepareStatement(
            """
            SELECT id, date FROM expense_candidates
            WHERE expense_sheet_name = ? AND status <> 'IGNORED' AND txn_ref = ?
              AND direction = ? AND paid_by = ?
            ORDER BY id ASC
            LIMIT 1
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, expenseSheetName)
            statement.setString(2, txnRef)
            statement.setString(3, direction)
            statement.setString(4, paidBy)
            statement.executeQuery().use { rs ->
                if (rs.next()) CandidateMatch(rs.getLong("id"), Instant.parse(rs.getString("date"))) else null
            }
        }
    }

    internal fun findAmountMatches(
        connection: Connection,
        expenseSheetName: String,
        amount: Double,
        direction: String,
        paidBy: String
    ): List<CandidateMatch> {
        return connection.prepareStatement(
            """
            SELECT id, date FROM expense_candidates
            WHERE expense_sheet_name = ? AND status <> 'IGNORED'
              AND ROUND(amount * 100) = ROUND(? * 100) AND direction = ? AND paid_by = ?
            ORDER BY id ASC
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, expenseSheetName)
            statement.setDouble(2, amount)
            statement.setString(3, direction)
            statement.setString(4, paidBy)
            statement.executeQuery().use { rs ->
                val matches = mutableListOf<CandidateMatch>()
                while (rs.next()) {
                    matches.add(CandidateMatch(rs.getLong("id"), Instant.parse(rs.getString("date"))))
                }
                matches
            }
        }
    }

    internal fun findTransferCounterparts(
        connection: Connection,
        expenseSheetName: String,
        amount: Double,
        direction: String,
        deviceId: String
    ): List<CandidateMatch> {
        return connection.prepareStatement(
            """
            SELECT c.id, c.date FROM expense_candidates c
            JOIN raw_sms r ON r.id = c.raw_sms_id
            WHERE c.expense_sheet_name = ? AND c.status = 'PENDING'
              AND c.related_candidate_id IS NULL
              AND ROUND(c.amount * 100) = ROUND(? * 100) AND c.direction <> ? AND r.device_id <> ?
            ORDER BY c.id ASC
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, expenseSheetName)
            statement.setDouble(2, amount)
            statement.setString(3, direction)
            statement.setString(4, deviceId)
            statement.executeQuery().use { rs ->
                val matches = mutableListOf<CandidateMatch>()
                while (rs.next()) {
                    matches.add(CandidateMatch(rs.getLong("id"), Instant.parse(rs.getString("date"))))
                }
                matches
            }
        }
    }

    internal fun applyPostProcessing(
        connection: Connection,
        id: Long,
        category: String?,
        suggestion: String,
        relatedCandidateId: Long?,
        note: String?
    ) {
        connection.prepareStatement(
            """
            UPDATE expense_candidates
            SET category = ?, suggestion = ?, related_candidate_id = ?, note = ?
            WHERE id = ?
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, category)
            statement.setString(2, suggestion)
            if (relatedCandidateId == null) {
                statement.setNull(3, Types.INTEGER)
            } else {
                statement.setLong(3, relatedCandidateId)
            }
            statement.setString(4, note)
            statement.setLong(5, id)
            statement.executeUpdate()
        }
    }

    internal fun markTransferCounterpart(
        connection: Connection,
        counterpartId: Long,
        currentCandidateId: Long
    ): Boolean {
        return connection.prepareStatement(
            """
            UPDATE expense_candidates
            SET suggestion = 'IGNORE_TRANSFER', related_candidate_id = ?
            WHERE id = ? AND status = 'PENDING'
              AND (suggestion = 'ADD'
                OR (suggestion = 'IGNORE_TRANSFER' AND related_candidate_id IS NULL))
            """.trimIndent()
        ).use { statement ->
            statement.setLong(1, currentCandidateId)
            statement.setLong(2, counterpartId)
            statement.executeUpdate() > 0
        }
    }

    internal fun markRawSmsParsed(connection: Connection, rawSmsId: Long) {
        connection.prepareStatement(
            "UPDATE raw_sms SET status = 'PARSED' WHERE id = ?"
        ).use { statement ->
            statement.setLong(1, rawSmsId)
            statement.executeUpdate()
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

    internal fun insertCandidate(connection: Connection, candidate: ExpenseCandidate): Long {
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
