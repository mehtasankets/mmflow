package com.mehtasankets.mmflow.review

import com.mehtasankets.mmflow.dao.CandidateDao
import com.mehtasankets.mmflow.dao.Db
import com.mehtasankets.mmflow.dao.MerchantDao
import com.mehtasankets.mmflow.dao.SmsDao
import com.mehtasankets.mmflow.domain.CandidateWithSms
import com.mehtasankets.mmflow.domain.Expense
import com.mehtasankets.mmflow.domain.RawSmsAudit
import com.mehtasankets.mmflow.domain.User
import java.time.Duration
import java.time.Instant
import kotlin.math.abs

data class ApproveRequest(
    val id: Long,
    val description: String? = null,
    val category: String? = null,
    val amount: Double? = null,
    val date: Instant? = null
)

data class IgnoreRequest(val ids: List<Long> = emptyList())

data class ReprocessRequest(val rawSmsIds: List<Long> = emptyList())

data class CandidateSmsDto(
    val sender: String?,
    val body: String,
    val receivedAt: Instant
)

data class CandidateDto(
    val id: Long?,
    val expenseSheetName: String,
    val paidBy: String,
    val date: Instant,
    val amount: Double,
    val direction: String,
    val merchant: String?,
    val description: String,
    val category: String?,
    val instrument: String?,
    val confidence: Double?,
    val note: String?,
    val suggestion: String,
    val relatedCandidateId: Long?,
    val status: String,
    val sms: CandidateSmsDto
)

data class CandidateCountResponse(val pending: Int, val byPaidBy: Map<String, Int>)

data class ApprovedResponse(val approved: Int)

data class IgnoredResponse(val ignored: Int)

data class ReprocessedResponse(val requeued: Int)

enum class ReviewFailure {
    NOT_FOUND,
    FORBIDDEN,
    CONFLICT,
    BAD_REQUEST
}

class ReviewException(
    val failure: ReviewFailure,
    message: String
) : RuntimeException(message)

class ReviewService(
    private val db: Db,
    private val candidateDao: CandidateDao,
    private val smsDao: SmsDao,
    private val merchantDao: MerchantDao,
    private val now: () -> Instant = { Instant.now() }
) {
    fun list(user: User, expenseSheetName: String, status: String, limit: Int): List<CandidateDto> {
        requireAccess(user, expenseSheetName)
        return candidateDao.findWithSms(expenseSheetName, status, limit)
            .map { it.toDto() }
    }

    fun count(user: User, expenseSheetName: String): CandidateCountResponse {
        requireAccess(user, expenseSheetName)
        val byPaidBy = candidateDao.countPendingByPaidBy(expenseSheetName)
        return CandidateCountResponse(pending = byPaidBy.values.sum(), byPaidBy = byPaidBy)
    }

    fun filtered(user: User, expenseSheetName: String, days: Int): List<RawSmsAudit> {
        requireAccess(user, expenseSheetName)
        val since = now().minus(Duration.ofDays(days.toLong()))
        return smsDao.findAuditForSheet(expenseSheetName, since)
    }

    fun approve(user: User, requests: List<ApproveRequest>): Int {
        if (requests.isEmpty()) {
            return 0
        }
        return db.withTransaction { connection ->
            var approved = 0
            for (request in requests) {
                val candidate = candidateDao.findById(connection, request.id)
                    ?: throw ReviewException(ReviewFailure.NOT_FOUND, "candidate ${request.id} not found")
                if (!db.canAccessSheet(connection, user, candidate.expenseSheetName)) {
                    throw ReviewException(ReviewFailure.FORBIDDEN, "no access to ${candidate.expenseSheetName}")
                }
                if (candidate.status != "PENDING") {
                    throw ReviewException(ReviewFailure.CONFLICT, "candidate ${request.id} is not pending")
                }

                val date = request.date ?: candidate.date
                val description = request.description ?: candidate.description
                val category = request.category ?: candidate.category
                val paidBy = candidate.paidBy
                val amount = abs(request.amount ?: candidate.amount)
                val isRefund = candidate.suggestion == "REFUND"

                if (amount <= 0.0) {
                    throw ReviewException(ReviewFailure.BAD_REQUEST, "candidate ${request.id} needs a positive amount")
                }
                if (category.isNullOrBlank()) {
                    throw ReviewException(ReviewFailure.BAD_REQUEST, "candidate ${request.id} needs a category")
                }

                // Claim the row atomically. A concurrent approve of the same candidate updates 0 rows
                // and gets a 409 instead of a SQLITE_BUSY 500.
                val reviewedAt = now()
                val claimed = candidateDao.markApproved(
                    connection = connection,
                    id = request.id,
                    date = date,
                    description = description,
                    category = category,
                    amount = amount,
                    paidBy = paidBy,
                    reviewedAt = reviewedAt,
                    reviewedBy = reviewer(user)
                )
                if (!claimed) {
                    throw ReviewException(ReviewFailure.CONFLICT, "candidate ${request.id} is not pending")
                }

                val expenseId = db.insertExpense(
                    connection,
                    Expense(
                        expenseSheetName = candidate.expenseSheetName,
                        date = date,
                        description = description,
                        category = category,
                        paidBy = paidBy,
                        amount = if (isRefund) -amount else amount
                    )
                )
                candidateDao.markExpenseId(connection, request.id, expenseId)

                if (!candidate.merchantKey.isNullOrBlank()) {
                    merchantDao.upsertCategory(
                        connection = connection,
                        expenseSheetName = candidate.expenseSheetName,
                        merchantKey = candidate.merchantKey,
                        category = category,
                        updatedAt = reviewedAt
                    )
                }
                approved++
            }
            approved
        }
    }

    fun ignore(user: User, ids: List<Long>): Int {
        if (ids.isEmpty()) {
            return 0
        }
        return db.withTransaction { connection ->
            var ignored = 0
            for (id in ids.distinct()) {
                val candidate = candidateDao.findById(connection, id)
                    ?: throw ReviewException(ReviewFailure.NOT_FOUND, "candidate $id not found")
                if (!db.canAccessSheet(connection, user, candidate.expenseSheetName)) {
                    throw ReviewException(ReviewFailure.FORBIDDEN, "no access to ${candidate.expenseSheetName}")
                }
                if (candidate.status != "PENDING") {
                    throw ReviewException(ReviewFailure.CONFLICT, "candidate $id is not pending")
                }
                candidateDao.markIgnored(connection, id, now(), reviewer(user))
                ignored++
            }
            ignored
        }
    }

    fun reprocess(user: User, rawSmsIds: List<Long>): Int {
        if (rawSmsIds.isEmpty()) {
            return 0
        }
        return db.withTransaction { connection ->
            var requeued = 0
            for (id in rawSmsIds.distinct()) {
                val target = smsDao.findReprocessTarget(connection, id)
                    ?: throw ReviewException(ReviewFailure.NOT_FOUND, "sms $id not found")
                if (!db.canAccessSheet(connection, user, target.expenseSheetName)) {
                    throw ReviewException(ReviewFailure.FORBIDDEN, "no access to ${target.expenseSheetName}")
                }
                if (target.status !in REPROCESSABLE_STATUSES || target.hasCandidate) {
                    continue
                }
                if (smsDao.requeue(connection, id)) {
                    requeued++
                }
            }
            requeued
        }
    }

    private fun requireAccess(user: User, expenseSheetName: String) {
        if (!db.canAccessSheet(user, expenseSheetName)) {
            throw ReviewException(ReviewFailure.FORBIDDEN, "no access to $expenseSheetName")
        }
    }

    private fun reviewer(user: User): String =
        user.displayName.takeIf { it.isNotBlank() } ?: user.identity ?: ""

    private fun CandidateWithSms.toDto(): CandidateDto {
        return CandidateDto(
            id = candidate.id,
            expenseSheetName = candidate.expenseSheetName,
            paidBy = candidate.paidBy,
            date = candidate.date,
            amount = candidate.amount,
            direction = candidate.direction,
            merchant = candidate.merchant,
            description = candidate.description,
            category = candidate.category,
            instrument = candidate.instrument,
            confidence = candidate.confidence,
            note = candidate.note,
            suggestion = candidate.suggestion,
            relatedCandidateId = candidate.relatedCandidateId,
            status = candidate.status,
            sms = CandidateSmsDto(sender = sender, body = body, receivedAt = receivedAt)
        )
    }

    companion object {
        private val REPROCESSABLE_STATUSES = setOf("FILTERED", "NOT_TRANSACTION", "FAILED")
    }
}
