package com.mehtasankets.mmflow.review

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.mehtasankets.mmflow.app.getUser
import com.mehtasankets.mmflow.util.receiveUtf8Text
import io.ktor.application.ApplicationCall
import io.ktor.application.call
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.response.respondText
import io.ktor.routing.Route
import io.ktor.routing.get
import io.ktor.routing.post
import io.ktor.routing.route

fun Route.candidateRoutes(objectMapper: ObjectMapper, service: ReviewService) {
    route("/expense/candidates") {
        get {
            val user = getUser(call)
            val expenseSheetName = call.parameters["expenseSheetName"]
            if (expenseSheetName.isNullOrBlank()) {
                call.respondJsonError(objectMapper, HttpStatusCode.BadRequest, "expenseSheetName is required")
                return@get
            }
            val status = call.parameters["status"]?.takeIf { it.isNotBlank() } ?: "PENDING"
            val limit = (call.parameters["limit"]?.toIntOrNull() ?: 200).coerceIn(1, 500)

            try {
                val candidates = service.list(user, expenseSheetName, status, limit)
                call.respondJson(objectMapper, candidates)
            } catch (e: ReviewException) {
                call.respondReviewFailure(objectMapper, e)
            }
        }

        get("/count") {
            val user = getUser(call)
            val expenseSheetName = call.parameters["expenseSheetName"]
            if (expenseSheetName.isNullOrBlank()) {
                call.respondJsonError(objectMapper, HttpStatusCode.BadRequest, "expenseSheetName is required")
                return@get
            }

            try {
                val count = service.count(user, expenseSheetName)
                call.respondJson(objectMapper, count)
            } catch (e: ReviewException) {
                call.respondReviewFailure(objectMapper, e)
            }
        }

        post("/approve") {
            val user = getUser(call)
            val requests = parseBody<List<ApproveRequest>>(objectMapper, call) ?: run {
                call.respondJsonError(objectMapper, HttpStatusCode.BadRequest, "malformed request")
                return@post
            }

            try {
                val approved = service.approve(user, requests)
                call.respondJson(objectMapper, ApprovedResponse(approved))
            } catch (e: ReviewException) {
                call.respondReviewFailure(objectMapper, e)
            }
        }

        post("/ignore") {
            val user = getUser(call)
            val request = parseBody<IgnoreRequest>(objectMapper, call) ?: run {
                call.respondJsonError(objectMapper, HttpStatusCode.BadRequest, "malformed request")
                return@post
            }

            try {
                val ignored = service.ignore(user, request.ids)
                call.respondJson(objectMapper, IgnoredResponse(ignored))
            } catch (e: ReviewException) {
                call.respondReviewFailure(objectMapper, e)
            }
        }

        get("/filtered") {
            val user = getUser(call)
            val expenseSheetName = call.parameters["expenseSheetName"]
            if (expenseSheetName.isNullOrBlank()) {
                call.respondJsonError(objectMapper, HttpStatusCode.BadRequest, "expenseSheetName is required")
                return@get
            }
            val days = (call.parameters["days"]?.toIntOrNull() ?: 7).coerceIn(1, 31)

            try {
                val audits = service.filtered(user, expenseSheetName, days)
                call.respondJson(objectMapper, audits)
            } catch (e: ReviewException) {
                call.respondReviewFailure(objectMapper, e)
            }
        }

        post("/reprocess") {
            val user = getUser(call)
            val request = parseBody<ReprocessRequest>(objectMapper, call) ?: run {
                call.respondJsonError(objectMapper, HttpStatusCode.BadRequest, "malformed request")
                return@post
            }

            try {
                val requeued = service.reprocess(user, request.rawSmsIds)
                call.respondJson(objectMapper, ReprocessedResponse(requeued))
            } catch (e: ReviewException) {
                call.respondReviewFailure(objectMapper, e)
            }
        }
    }
}

private suspend inline fun <reified T> parseBody(
    objectMapper: ObjectMapper,
    call: ApplicationCall
): T? {
    return try {
        val text = call.receiveUtf8Text()
        if (text.isBlank()) null else objectMapper.readValue<T>(text)
    } catch (e: Exception) {
        null
    }
}

private suspend fun ApplicationCall.respondJson(objectMapper: ObjectMapper, value: Any) {
    respondText(
        objectMapper.writeValueAsString(value),
        ContentType.Application.Json,
        HttpStatusCode.OK
    )
}

private suspend fun ApplicationCall.respondReviewFailure(
    objectMapper: ObjectMapper,
    exception: ReviewException
) {
    val status = when (exception.failure) {
        ReviewFailure.NOT_FOUND -> HttpStatusCode.NotFound
        ReviewFailure.FORBIDDEN -> HttpStatusCode.Forbidden
        ReviewFailure.CONFLICT -> HttpStatusCode.Conflict
        ReviewFailure.BAD_REQUEST -> HttpStatusCode.BadRequest
    }
    respondJsonError(objectMapper, status, exception.message ?: status.description)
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
