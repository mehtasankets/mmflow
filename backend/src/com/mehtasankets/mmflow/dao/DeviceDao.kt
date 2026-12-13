package com.mehtasankets.mmflow.dao

import com.mehtasankets.mmflow.domain.Device
import java.sql.ResultSet

class DeviceDao(private val db: Db) {
    fun findById(id: String): Device? = db.withConnection { connection ->
        connection.prepareStatement(
            """
            SELECT id, token_hash, user_identity, paid_by, expense_sheet_name, enabled, created_at
            FROM devices WHERE id = ?
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, id)
            statement.executeQuery().use { rs ->
                if (rs.next()) readDevice(rs) else null
            }
        }
    }

    fun findEnabledByTokenHash(tokenHash: String): Device? = db.withConnection { connection ->
        connection.prepareStatement(
            """
            SELECT id, token_hash, user_identity, paid_by, expense_sheet_name, enabled, created_at
            FROM devices WHERE token_hash = ? AND enabled = 1
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, tokenHash)
            statement.executeQuery().use { rs ->
                if (rs.next()) readDevice(rs) else null
            }
        }
    }

    fun insert(device: Device): Boolean = db.withTransaction { connection ->
        connection.prepareStatement(
            """
            INSERT OR IGNORE INTO devices (id, token_hash, user_identity, paid_by, expense_sheet_name, enabled, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, device.id)
            statement.setString(2, device.tokenHash)
            statement.setString(3, device.userIdentity)
            statement.setString(4, device.paidBy)
            statement.setString(5, device.expenseSheetName)
            statement.setInt(6, if (device.enabled) 1 else 0)
            statement.setString(7, device.createdAt)
            statement.executeUpdate() > 0
        }
    }

    fun updateTokenHash(id: String, tokenHash: String): Boolean = db.withTransaction { connection ->
        connection.prepareStatement(
            "UPDATE devices SET token_hash = ? WHERE id = ?"
        ).use { statement ->
            statement.setString(1, tokenHash)
            statement.setString(2, id)
            statement.executeUpdate() > 0
        }
    }

    fun setEnabled(id: String, enabled: Boolean): Boolean = db.withTransaction { connection ->
        connection.prepareStatement(
            "UPDATE devices SET enabled = ? WHERE id = ?"
        ).use { statement ->
            statement.setInt(1, if (enabled) 1 else 0)
            statement.setString(2, id)
            statement.executeUpdate() > 0
        }
    }

    private fun readDevice(rs: ResultSet): Device {
        return Device(
            rs.getString("id"),
            rs.getString("token_hash"),
            rs.getString("user_identity"),
            rs.getString("paid_by"),
            rs.getString("expense_sheet_name"),
            rs.getInt("enabled") == 1,
            rs.getString("created_at")
        )
    }
}
