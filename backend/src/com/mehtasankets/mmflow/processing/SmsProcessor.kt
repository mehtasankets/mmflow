package com.mehtasankets.mmflow.processing

import com.mehtasankets.mmflow.dao.CandidateDao
import com.mehtasankets.mmflow.dao.Db
import com.mehtasankets.mmflow.dao.DeviceDao
import com.mehtasankets.mmflow.dao.MerchantDao
import com.mehtasankets.mmflow.dao.SmsDao
import com.mehtasankets.mmflow.domain.ExpenseCandidate
import com.mehtasankets.mmflow.domain.RawSms
import com.mehtasankets.mmflow.llm.ExtractionInput
import com.mehtasankets.mmflow.llm.LlmClient
import com.mehtasankets.mmflow.llm.LlmException
import com.mehtasankets.mmflow.llm.LlmProviderException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException

class SmsProcessor(
    private val smsDao: SmsDao,
    private val deviceDao: DeviceDao,
    private val candidateDao: CandidateDao,
    private val merchantDao: MerchantDao,
    private val llm: LlmClient,
    private val db: Db,
    private val clock: () -> Instant = { Instant.now() },
    private val postProcessor: PostProcessor = PostProcessor(candidateDao, merchantDao)
) {
    private val mutex = Mutex()

    suspend fun runOnce(): Int = mutex.withLock {
        val rows = smsDao.findNewForProcessing(limit = 20)
        rows.forEach { row -> process(row) }
        rows.size
    }

    private suspend fun process(rawSms: RawSms) {
        try {
            val device = deviceDao.findById(rawSms.deviceId)
                ?: throw ProcessingException("Device not found")
            val input = ExtractionInput(
                sender = rawSms.sender,
                redactedBody = Redactor.redact(rawSms.body),
                receivedAt = rawSms.receivedAt,
                paidBy = device.paidBy,
                categories = candidateDao.findCategories(device.expenseSheetName),
                knownMerchants = merchantDao.topMerchants(device.expenseSheetName)
            )
            val extraction = llm.extract(input)

            if (!extraction.isTransaction) {
                smsDao.markStatus(rawSms.id, "NOT_TRANSACTION")
                return
            }

            val amount = extraction.amount
                ?.takeIf { it > 0 }
                ?: throw ProcessingException("Transaction has no amount")
            val direction = extraction.direction
                ?: throw ProcessingException("Transaction has no direction")
            val merchantKey = extraction.merchant
                ?.let { MerchantKey.normalize(it) }
                ?.takeIf { it.isNotBlank() }
            val description = extraction.description
                ?: extraction.merchant
                ?: "SMS transaction"

            val candidate = ExpenseCandidate(
                rawSmsId = rawSms.id,
                expenseSheetName = device.expenseSheetName,
                paidBy = device.paidBy,
                date = resolveDate(extraction.date, rawSms.receivedAt),
                amount = amount,
                direction = direction,
                merchant = extraction.merchant,
                merchantKey = merchantKey,
                description = description,
                category = extraction.category,
                instrument = extraction.instrument,
                txnRef = extraction.txnRef,
                confidence = extraction.confidence,
                note = extraction.note,
                suggestion = "ADD",
                status = "PENDING",
                createdAt = clock()
            )
            db.withTransaction { connection ->
                val result = postProcessor.process(connection, candidate, device.id, extraction.kind)
                val candidateId = candidateDao.insertCandidate(
                    connection,
                    candidate.copy(
                        category = result.category,
                        suggestion = result.suggestion,
                        relatedCandidateId = result.relatedCandidateId,
                        note = result.note
                    )
                )
                result.counterpartId?.let { counterpartId ->
                    candidateDao.markTransferCounterpart(connection, counterpartId, candidateId)
                }
                candidateDao.markRawSmsParsed(connection, rawSms.id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmProviderException) {
            // A provider outage is not this row's fault. Stop the run so the row stays NEW.
            throw e
        } catch (e: Exception) {
            smsDao.recordFailure(rawSms.id, safeError(e))
        }
    }

    private fun resolveDate(smsDate: String?, receivedAt: Instant): Instant {
        if (smsDate.isNullOrBlank()) {
            return receivedAt
        }
        val date = try {
            LocalDate.parse(smsDate.trim())
        } catch (e: DateTimeParseException) {
            return receivedAt
        }
        val zone = ZoneId.of("Asia/Kolkata")
        val receivedZoned = receivedAt.atZone(zone)
        return if (date == receivedZoned.toLocalDate()) {
            receivedZoned.toLocalTime().atDate(date).atZone(zone).toInstant()
        } else {
            receivedAt
        }
    }

    private fun safeError(e: Exception): String {
        return when (e) {
            is LlmException -> e.message ?: "LLM error"
            is ProcessingException -> e.message ?: "Processing error"
            else -> e.javaClass.simpleName
        }.take(200)
    }

    private class ProcessingException(message: String) : RuntimeException(message)
}
