package com.mehtasankets.mmflow.processing

import com.mehtasankets.mmflow.dao.CandidateDao
import com.mehtasankets.mmflow.dao.CandidateMatch
import com.mehtasankets.mmflow.dao.MerchantDao
import com.mehtasankets.mmflow.domain.ExpenseCandidate
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import kotlin.math.abs

data class PostProcessResult(
    val category: String?,
    val suggestion: String,
    val relatedCandidateId: Long?,
    val counterpartId: Long?,
    val note: String?
)

class PostProcessor(
    private val candidateDao: CandidateDao,
    private val merchantDao: MerchantDao
) {
    fun process(
        connection: Connection,
        candidate: ExpenseCandidate,
        deviceId: String,
        kind: String?
    ): PostProcessResult {
        val category = candidate.merchantKey
            ?.let { merchantDao.trustedCategory(connection, candidate.expenseSheetName, it) }
            ?: candidate.category

        findDuplicate(connection, candidate)?.let { duplicate ->
            return PostProcessResult(
                category = category,
                suggestion = "IGNORE_DUPLICATE",
                relatedCandidateId = duplicate.id,
                counterpartId = null,
                note = candidate.note
            )
        }

        findTransferCounterpart(connection, candidate, deviceId)?.let { counterpart ->
            return PostProcessResult(
                category = category,
                suggestion = "IGNORE_TRANSFER",
                relatedCandidateId = counterpart.id,
                counterpartId = counterpart.id,
                note = candidate.note
            )
        }

        if (kind == "CC_BILL_PAYMENT") {
            return PostProcessResult(category, "IGNORE_CC_BILL", null, null, candidate.note)
        }

        if (kind == "REFUND" && candidate.direction == "CREDIT") {
            return PostProcessResult(category, "REFUND", null, null, candidate.note)
        }

        if (candidate.direction == "CREDIT") {
            return PostProcessResult(
                category = category,
                suggestion = "IGNORE_TRANSFER",
                relatedCandidateId = null,
                counterpartId = null,
                note = candidate.note ?: "Incoming money, not an expense"
            )
        }

        return PostProcessResult(category, "ADD", null, null, candidate.note)
    }

    private fun findDuplicate(connection: Connection, candidate: ExpenseCandidate): CandidateMatch? {
        val txnRef = candidate.txnRef?.takeIf { it.isNotBlank() }
        if (txnRef != null) {
            candidateDao.findByTxnRef(
                connection,
                candidate.expenseSheetName,
                txnRef,
                candidate.direction,
                candidate.paidBy
            )?.let { return it }
        }

        return candidateDao.findAmountMatches(
            connection = connection,
            expenseSheetName = candidate.expenseSheetName,
            amount = candidate.amount,
            direction = candidate.direction,
            paidBy = candidate.paidBy
        ).firstOrNull { within(candidate.date, it.date, DUPLICATE_WINDOW_MINUTES) }
    }

    private fun findTransferCounterpart(
        connection: Connection,
        candidate: ExpenseCandidate,
        deviceId: String
    ): CandidateMatch? {
        return candidateDao.findTransferCounterparts(
            connection = connection,
            expenseSheetName = candidate.expenseSheetName,
            amount = candidate.amount,
            direction = candidate.direction,
            deviceId = deviceId
        ).firstOrNull { within(candidate.date, it.date, TRANSFER_WINDOW_MINUTES) }
    }

    private fun within(first: Instant, second: Instant, minutes: Long): Boolean {
        return abs(Duration.between(first, second).seconds) <= minutes * 60
    }

    companion object {
        const val DUPLICATE_WINDOW_MINUTES = 10L
        const val TRANSFER_WINDOW_MINUTES = 30L
    }
}
