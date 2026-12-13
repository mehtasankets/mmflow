package com.mehtasankets.mmflow.ingest

import com.mehtasankets.mmflow.dao.DeviceDao
import com.mehtasankets.mmflow.domain.Device
import io.ktor.application.ApplicationCall
import io.ktor.http.HttpHeaders
import io.ktor.request.header
import java.security.MessageDigest

fun sha256Hex(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

class DeviceAuth(private val deviceDao: DeviceDao) {
    private val bearerToken = Regex("^Bearer\\s+(.+)$", RegexOption.IGNORE_CASE)

    fun authenticate(call: ApplicationCall): Device? {
        return authenticateHeader(call.request.header(HttpHeaders.Authorization))
    }

    fun authenticateHeader(authorizationHeader: String?): Device? {
        if (authorizationHeader == null) {
            return null
        }
        val token = bearerToken.matchEntire(authorizationHeader.trim())
            ?.groupValues
            ?.get(1)
            ?.trim()
            ?: return null
        if (token.isEmpty()) {
            return null
        }

        val tokenHash = sha256Hex(token)
        val device = deviceDao.findEnabledByTokenHash(tokenHash) ?: return null
        return if (MessageDigest.isEqual(
                tokenHash.toByteArray(Charsets.UTF_8),
                device.tokenHash.toByteArray(Charsets.UTF_8)
            )
        ) {
            device
        } else {
            null
        }
    }
}
