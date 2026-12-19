package com.mehtasankets.mmflow.tools

import com.mehtasankets.mmflow.dao.Db
import com.mehtasankets.mmflow.dao.DeviceDao
import com.mehtasankets.mmflow.dao.migrate
import com.mehtasankets.mmflow.domain.Device
import com.mehtasankets.mmflow.domain.User
import com.mehtasankets.mmflow.ingest.sha256Hex
import java.security.SecureRandom
import java.time.Instant
import kotlin.system.exitProcess

object DeviceProvisioner {
    data class ProvisionedDevice(val id: String, val token: String)

    fun create(
        db: Db,
        deviceId: String,
        userIdentity: String,
        paidBy: String,
        sheetName: String
    ): ProvisionedDevice {
        require(deviceId.isNotBlank()) { "Device id is required" }
        require(userIdentity.isNotBlank()) { "User identity is required" }
        require(paidBy.isNotBlank()) { "Paid-by value is required" }
        require(sheetName.isNotBlank()) { "Sheet name is required" }

        val user = User(identity = userIdentity)
        if (!db.canAccessSheet(user, sheetName)) {
            throw IllegalArgumentException("Sheet '$sheetName' does not exist or is not accessible to this user")
        }

        val token = generateToken()
        val device = Device(
            deviceId,
            sha256Hex(token),
            userIdentity,
            paidBy,
            sheetName,
            true,
            Instant.now().toString()
        )
        if (!DeviceDao(db).insert(device)) {
            throw IllegalStateException("Device '$deviceId' already exists; use --rotate to replace its token")
        }
        return ProvisionedDevice(deviceId, token)
    }

    fun rotate(db: Db, deviceId: String): ProvisionedDevice {
        val dao = DeviceDao(db)
        if (dao.findById(deviceId) == null) {
            throw IllegalArgumentException("Device '$deviceId' does not exist")
        }
        val token = generateToken()
        dao.updateTokenHash(deviceId, sha256Hex(token))
        return ProvisionedDevice(deviceId, token)
    }

    fun disable(db: Db, deviceId: String): Boolean {
        val dao = DeviceDao(db)
        if (dao.findById(deviceId) == null) {
            throw IllegalArgumentException("Device '$deviceId' does not exist")
        }
        return dao.setEnabled(deviceId, false)
    }

    private fun generateToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}

fun main(args: Array<String>) {
    try {
        val dbPath = System.getenv("MMFLOW_DB_PATH") ?: error("MMFLOW_DB_PATH must be set")
        migrate(dbPath)
        val db = Db(dbPath)
        val options = parseArgs(args)

        when {
            options.disable -> {
                val id = options.id
                    ?: throw IllegalArgumentException("--id is required with --disable")
                DeviceProvisioner.disable(db, id)
                println("Disabled device $id")
            }
            options.rotate -> {
                val id = options.id
                    ?: throw IllegalArgumentException("--id is required with --rotate")
                val provisioned = DeviceProvisioner.rotate(db, id)
                println(provisioned.token)
            }
            else -> {
                val id = options.id ?: throw IllegalArgumentException("--id is required")
                val user = options.user ?: throw IllegalArgumentException("--user is required")
                val paidBy = options.paidBy ?: throw IllegalArgumentException("--paid-by is required")
                val sheet = options.sheet ?: throw IllegalArgumentException("--sheet is required")
                val provisioned = DeviceProvisioner.create(db, id, user, paidBy, sheet)
                println(provisioned.token)
            }
        }
    } catch (e: Exception) {
        System.err.println("Error: ${e.message}")
        exitProcess(1)
    }
}

private data class Options(
    val id: String? = null,
    val user: String? = null,
    val paidBy: String? = null,
    val sheet: String? = null,
    val rotate: Boolean = false,
    val disable: Boolean = false
)

private fun parseArgs(args: Array<String>): Options {
    var id: String? = null
    var user: String? = null
    var paidBy: String? = null
    var sheet: String? = null
    var rotate = false
    var disable = false

    var index = 0
    while (index < args.size) {
        when (val arg = args[index]) {
            "--id" -> {
                id = args.getOrNull(++index) ?: throw IllegalArgumentException("--id requires a value")
            }
            "--user" -> {
                user = args.getOrNull(++index) ?: throw IllegalArgumentException("--user requires a value")
            }
            "--paid-by" -> {
                paidBy = args.getOrNull(++index) ?: throw IllegalArgumentException("--paid-by requires a value")
            }
            "--sheet" -> {
                sheet = args.getOrNull(++index) ?: throw IllegalArgumentException("--sheet requires a value")
            }
            "--rotate" -> rotate = true
            "--disable" -> disable = true
            else -> throw IllegalArgumentException("Unknown argument: $arg")
        }
        index++
    }

    return Options(id, user, paidBy, sheet, rotate, disable)
}
