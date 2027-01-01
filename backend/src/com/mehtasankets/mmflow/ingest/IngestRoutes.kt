package com.mehtasankets.mmflow.ingest

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.mehtasankets.mmflow.dao.SmsDao
import com.mehtasankets.mmflow.util.receiveUtf8Text
import io.ktor.application.ApplicationCall
import io.ktor.application.call
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.response.respond
import io.ktor.response.respondText
import io.ktor.routing.Route
import io.ktor.routing.post
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap

data class IngestSmsItem(
    val sender: String?,
    val body: String,
    val receivedAt: Instant
)

data class IngestResponse(
    val accepted: Int,
    val duplicates: Int,
    val filtered: Int,
    val dropped: Int
)

class IngestRateLimiter(
    private val limit: Int = 600,
    private val now: () -> Instant = { Instant.now() }
) {
    private data class Bucket(val hour: Instant, var count: Int)

    private val buckets = ConcurrentHashMap<String, Bucket>()

    fun tryAcquire(deviceId: String, items: Int): Boolean {
        val currentHour = now().truncatedTo(ChronoUnit.HOURS)
        val bucket = buckets.compute(deviceId) { _, existing ->
            if (existing == null || existing.hour != currentHour) {
                Bucket(currentHour, 0)
            } else {
                existing
            }
        }!!
        synchronized(bucket) {
            return if (bucket.count + items <= limit) {
                bucket.count += items
                true
            } else {
                false
            }
        }
    }

    fun reset() {
        buckets.clear()
    }
}

fun Route.ingestRoutes(
    deviceAuth: DeviceAuth,
    smsDao: SmsDao,
    objectMapper: ObjectMapper,
    rateLimiter: IngestRateLimiter = IngestRateLimiter(),
    clock: () -> Instant = { Instant.now() }
) {
    post("/ingest/sms") {
        val device = deviceAuth.authenticate(call)
        if (device == null) {
            call.respond(HttpStatusCode.Unauthorized)
            return@post
        }

        val root = try {
            objectMapper.readTree(call.receiveUtf8Text())
        } catch (e: Exception) {
            call.respondJsonError(objectMapper, HttpStatusCode.BadRequest, "malformed request")
            return@post
        }
        if (root == null || root.isNull || root.isMissingNode) {
            call.respondJsonError(objectMapper, HttpStatusCode.BadRequest, "request body is required")
            return@post
        }

        val nodes = when {
            root.isArray -> root.toList()
            root.isObject -> listOf(root)
            else -> {
                call.respondJsonError(objectMapper, HttpStatusCode.BadRequest, "request must be an object or array")
                return@post
            }
        }
        if (nodes.size > 500) {
            call.respondJsonError(objectMapper, HttpStatusCode.BadRequest, "at most 500 items are allowed")
            return@post
        }

        val items = mutableListOf<IngestSmsItem>()
        nodes.forEach { node ->
            val item = try {
                parseItem(node, clock())
            } catch (e: IllegalArgumentException) {
                call.respondJsonError(objectMapper, HttpStatusCode.BadRequest, e.message ?: "invalid request")
                return@post
            }
            items.add(item)
        }

        if (!rateLimiter.tryAcquire(device.id, items.size)) {
            call.respondJsonError(objectMapper, HttpStatusCode.TooManyRequests, "rate limit exceeded")
            return@post
        }

        var accepted = 0
        var duplicates = 0
        var filtered = 0
        var dropped = 0

        items.forEach { item ->
            val dedupeKey = dedupeKey(device.id, item)
            when (val prefilterResult = Prefilter.classify(item.sender, item.body)) {
                PrefilterResult.DropOtp -> dropped++
                is PrefilterResult.Filtered -> {
                    val inserted = smsDao.insertRawSms(
                        deviceId = device.id,
                        sender = item.sender,
                        body = item.body,
                        receivedAt = item.receivedAt,
                        dedupeKey = dedupeKey,
                        status = "FILTERED",
                        filterReason = prefilterResult.reason
                    )
                    if (inserted) filtered++ else duplicates++
                }
                PrefilterResult.Keep -> {
                    val inserted = smsDao.insertRawSms(
                        deviceId = device.id,
                        sender = item.sender,
                        body = item.body,
                        receivedAt = item.receivedAt,
                        dedupeKey = dedupeKey,
                        status = "NEW"
                    )
                    if (inserted) accepted++ else duplicates++
                }
            }
        }

        val response = IngestResponse(accepted, duplicates, filtered, dropped)
        call.respondText(
            objectMapper.writeValueAsString(response),
            ContentType.Application.Json,
            HttpStatusCode.Accepted
        )
    }
}

private fun parseItem(node: JsonNode, now: Instant): IngestSmsItem {
    if (!node.isObject) {
        throw IllegalArgumentException("each item must be an object")
    }

    val bodyNode = node.get("body")
    if (bodyNode == null || !bodyNode.isTextual) {
        throw IllegalArgumentException("body is required")
    }
    val body = bodyNode.asText().trim()
    if (body.isEmpty()) {
        throw IllegalArgumentException("body is required")
    }
    if (body.length > 2000) {
        throw IllegalArgumentException("body must be at most 2000 characters")
    }

    val senderNode = node.get("sender")
    val sender = if (senderNode == null || senderNode.isNull) {
        null
    } else {
        if (!senderNode.isTextual) {
            throw IllegalArgumentException("sender must be a string")
        }
        val value = senderNode.asText()
        if (value.length > 64) {
            throw IllegalArgumentException("sender must be at most 64 characters")
        }
        value
    }

    val receivedAtNode = node.get("receivedAt")
    val receivedAt = when {
        receivedAtNode == null || receivedAtNode.isNull -> now
        receivedAtNode.isNumber -> epochToInstant(receivedAtNode.asLong())
        receivedAtNode.isTextual -> parseInstant(receivedAtNode.asText())
        else -> throw IllegalArgumentException("receivedAt must be an ISO-8601 string or epoch seconds/milliseconds")
    }

    return IngestSmsItem(sender, body, receivedAt)
}

private fun epochToInstant(value: Long): Instant {
    if (value < 0) {
        throw IllegalArgumentException("receivedAt is invalid")
    }
    return if (value < 100_000_000_000L) {
        Instant.ofEpochSecond(value)
    } else {
        Instant.ofEpochMilli(value)
    }
}

private fun parseInstant(value: String): Instant {
    return try {
        OffsetDateTime.parse(value).toInstant()
    } catch (e: DateTimeParseException) {
        try {
            Instant.parse(value)
        } catch (second: DateTimeParseException) {
            throw IllegalArgumentException("receivedAt is invalid")
        }
    }
}

private fun dedupeKey(deviceId: String, item: IngestSmsItem): String {
    val receivedAtMinute = item.receivedAt.truncatedTo(ChronoUnit.MINUTES)
    return sha256Hex("$deviceId|${item.sender ?: ""}|${item.body}|$receivedAtMinute")
}

private suspend fun ApplicationCall.respondJsonError(
    objectMapper: ObjectMapper,
    status: HttpStatusCode,
    message: String
) {
    respondText(
        objectMapper.writeValueAsString(mapOf("error" to message)),
        ContentType.Application.Json,
        status
    )
}
