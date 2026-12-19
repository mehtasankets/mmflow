package com.mehtasankets.mmflow.dao

import com.mehtasankets.mmflow.domain.RawSms
import com.mehtasankets.mmflow.domain.RawSmsAudit
import com.mehtasankets.mmflow.domain.ReprocessTarget
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant

class SmsDao(private val db: Db) {
    fun insertRawSms(
        deviceId: String,
        sender: String?,
        body: String,
        receivedAt: Instant,
        dedupeKey: String,
        status: String,
        filterReason: String? = null,
        createdAt: Instant = Instant.now()
    ): Boolean = db.withTransaction { connection ->
        connection.prepareStatement(
            """
            INSERT OR IGNORE INTO raw_sms
                (device_id, sender, body, received_at, dedupe_key, status, filter_reason,
                 attempts, last_error, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, 0, NULL, ?)
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, deviceId)
            statement.setString(2, sender)
            statement.setString(3, body)
            statement.setString(4, receivedAt.toString())
            statement.setString(5, dedupeKey)
            statement.setString(6, status)
            statement.setString(7, filterReason)
            statement.setString(8, createdAt.toString())
            statement.executeUpdate() > 0
        }
    }

    fun findById(id: Long): RawSms? = db.withConnection { connection ->
        connection.prepareStatement(
            """
            SELECT id, device_id, sender, body, received_at, dedupe_key, status,
                   filter_reason, attempts, last_error, created_at
            FROM raw_sms WHERE id = ?
            """.trimIndent()
        ).use { statement ->
            statement.setLong(1, id)
            statement.executeQuery().use { rs ->
                if (rs.next()) readRawSms(rs) else null
            }
        }
    }

    fun countByStatus(status: String): Int = db.withConnection { connection ->
        connection.prepareStatement(
            "SELECT COUNT(*) FROM raw_sms WHERE status = ?"
        ).use { statement ->
            statement.setString(1, status)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

    fun findAll(): List<RawSms> = db.withConnection { connection ->
        connection.prepareStatement(
            """
            SELECT id, device_id, sender, body, received_at, dedupe_key, status,
                   filter_reason, attempts, last_error, created_at
            FROM raw_sms ORDER BY id
            """.trimIndent()
        ).use { statement ->
            statement.executeQuery().use { rs ->
                val rows = mutableListOf<RawSms>()
                while (rs.next()) {
                    rows.add(readRawSms(rs))
                }
                rows
            }
        }
    }

    fun findNewForProcessing(limit: Int = 20): List<RawSms> = db.withConnection { connection ->
        connection.prepareStatement(
            """
            SELECT id, device_id, sender, body, received_at, dedupe_key, status,
                   filter_reason, attempts, last_error, created_at
            FROM raw_sms
            WHERE status = 'NEW' AND attempts < 3
            ORDER BY received_at ASC, id ASC
            LIMIT ?
            """.trimIndent()
        ).use { statement ->
            statement.setInt(1, limit)
            statement.executeQuery().use { rs ->
                val rows = mutableListOf<RawSms>()
                while (rs.next()) {
                    rows.add(readRawSms(rs))
                }
                rows
            }
        }
    }

    fun markStatus(id: Long, status: String): Boolean = db.withTransaction { connection ->
        connection.prepareStatement(
            "UPDATE raw_sms SET status = ? WHERE id = ?"
        ).use { statement ->
            statement.setString(1, status)
            statement.setLong(2, id)
            statement.executeUpdate() > 0
        }
    }

    fun recordFailure(id: Long, error: String, maxAttempts: Int = 3): Boolean = db.withTransaction { connection ->
        connection.prepareStatement(
            """
            UPDATE raw_sms
            SET attempts = attempts + 1,
                last_error = ?,
                status = CASE WHEN attempts + 1 >= ? THEN 'FAILED' ELSE 'NEW' END
            WHERE id = ?
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, error)
            statement.setInt(2, maxAttempts)
            statement.setLong(3, id)
            statement.executeUpdate() > 0
        }
    }

    fun findAuditForSheet(expenseSheetName: String, since: Instant, limit: Int = 500): List<RawSmsAudit> {
        return db.withConnection { connection ->
            connection.prepareStatement(
                """
                SELECT r.id, r.sender, r.body, r.received_at, r.status, r.filter_reason
                FROM raw_sms r
                JOIN devices d ON d.id = r.device_id
                WHERE d.expense_sheet_name = ?
                  AND r.status IN ('FILTERED', 'NOT_TRANSACTION', 'FAILED')
                  AND r.received_at >= ?
                ORDER BY r.received_at DESC, r.id DESC
                LIMIT ?
                """.trimIndent()
            ).use { statement ->
                statement.setString(1, expenseSheetName)
                statement.setString(2, since.toString())
                statement.setInt(3, limit)
                statement.executeQuery().use { rs ->
                    val audits = mutableListOf<RawSmsAudit>()
                    while (rs.next()) {
                        audits.add(
                            RawSmsAudit(
                                id = rs.getLong("id"),
                                sender = rs.getString("sender"),
                                body = rs.getString("body"),
                                receivedAt = Instant.parse(rs.getString("received_at")),
                                status = rs.getString("status"),
                                filterReason = rs.getString("filter_reason")
                            )
                        )
                    }
                    audits
                }
            }
        }
    }

    internal fun findReprocessTarget(connection: Connection, id: Long): ReprocessTarget? {
        return connection.prepareStatement(
            """
            SELECT r.id, r.status, d.expense_sheet_name,
                   EXISTS(SELECT 1 FROM expense_candidates c WHERE c.raw_sms_id = r.id) AS has_candidate
            FROM raw_sms r
            JOIN devices d ON d.id = r.device_id
            WHERE r.id = ?
            """.trimIndent()
        ).use { statement ->
            statement.setLong(1, id)
            statement.executeQuery().use { rs ->
                if (rs.next()) {
                    ReprocessTarget(
                        id = rs.getLong("id"),
                        expenseSheetName = rs.getString("expense_sheet_name"),
                        status = rs.getString("status"),
                        hasCandidate = rs.getInt("has_candidate") == 1
                    )
                } else {
                    null
                }
            }
        }
    }

    internal fun requeue(connection: Connection, id: Long): Boolean {
        return connection.prepareStatement(
            """
            UPDATE raw_sms
            SET status = 'NEW', attempts = 0, filter_reason = NULL, last_error = NULL
            WHERE id = ?
              AND status IN ('FILTERED', 'NOT_TRANSACTION', 'FAILED')
              AND NOT EXISTS (SELECT 1 FROM expense_candidates c WHERE c.raw_sms_id = raw_sms.id)
            """.trimIndent()
        ).use { statement ->
            statement.setLong(1, id)
            statement.executeUpdate() > 0
        }
    }

    private fun readRawSms(rs: ResultSet): RawSms {
        return RawSms(
            rs.getLong("id"),
            rs.getString("device_id"),
            rs.getString("sender"),
            rs.getString("body"),
            Instant.parse(rs.getString("received_at")),
            rs.getString("dedupe_key"),
            rs.getString("status"),
            rs.getString("filter_reason"),
            rs.getInt("attempts"),
            rs.getString("last_error"),
            Instant.parse(rs.getString("created_at"))
        )
    }
}
