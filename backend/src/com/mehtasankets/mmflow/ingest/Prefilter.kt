package com.mehtasankets.mmflow.ingest

import java.util.Locale

sealed class PrefilterResult {
    object Keep : PrefilterResult()
    object DropOtp : PrefilterResult()
    data class Filtered(val reason: String) : PrefilterResult()
}

object Prefilter {
    // Only drop OTP messages when a whole 4-8 digit code is *the* OTP, not a
    // reference/card/helpline digit run that happens to sit near an OTP warning.
    // A bare warning such as "Never share OTP" has no code and must not hide a
    // completed transaction from the audit trail.
    private val OTP_CODE_PATTERNS = listOf(
        Regex("(?i)\\b(?:otp|one[- ]time password|verification code|code)\\s*(?:is|:|-)?\\s*\\b\\d{4,8}\\b"),
        Regex("(?i)\\b\\d{4,8}\\b\\s*is\\s+(?:your|the)\\s+(?:otp|one[- ]time password|verification code|code)\\b")
    )

    private val DLT_SENDER = Regex("^[A-Z]{2}-[A-Z0-9]{3,9}(-[A-Z])?$")
    private val SALARY_PATTERNS = listOf(
        Regex("(?i)\\bsalary\\b"),
        Regex("(?i)\\bpayroll\\b")
    )
    // Phrases that contain "credit" but describe a debit instrument or limit,
    // not a credit transaction. Strip these before checking credit wording.
    private val NON_CREDIT_PHRASES = listOf(
        Regex("(?i)\\bcredit[\\s-]+card\\b"),
        Regex("(?i)\\bcredit[\\s-]+(?:limit|score|report|line|history)\\b")
    )
    private val CREDIT_PATTERNS = listOf(
        Regex("(?i)\\bcredited\\b"),
        Regex("(?i)\\bcredit\\b"),
        Regex("(?i)\\breceived\\b"),
        Regex("(?i)\\b(?:cashback|deposited|deposit)\\b")
    )
    // Refunds and reversals are credits, but unlike ordinary incoming money they
    // offset an earlier expense. Let them through so extraction can mark them as
    // REFUND and review can store a negative expense.
    private val REFUND_OR_REVERSAL_PATTERNS = listOf(
        Regex("(?i)\\b(?:refund(?:ed|s)?|revers(?:ed|als?)|chargebacks?)\\b")
    )
    private val MUTUAL_FUND_PATTERNS = listOf(
        Regex("(?i)\\bmutual\\s+funds?\\b"),
        Regex("(?i)\\bsystematic\\s+investment\\s+plan\\b"),
        Regex("(?i)\\bsip\\b"),
        Regex("(?i)\\bmf\\b")
    )
    private val AMOUNT = Regex("(rs\\.?|inr|₹)\\s?[\\d,]+(\\.\\d{1,2})?", RegexOption.IGNORE_CASE)
    private val TXN_KEYWORDS = Regex(
        "\\b(debited|credited|spent|paid|sent|received|withdrawn|refunds?|refunded|reversed|reversals?|chargebacks?|purchase|txn|transaction)\\b",
        RegexOption.IGNORE_CASE
    )

    private val UPCOMING_EVENT_PHRASES = listOf(
        "will be debited",
        "due on",
        "is due",
        "payment due",
        "e-mandate",
        "standing instruction",
        "pre-approved",
        "offer",
        "cashback upto"
    )

    private val COMPLETED_INDICATORS = listOf(
        "debited from",
        "debited to",
        "debited at",
        "debited for",
        "debited by",
        "has been debited",
        "was debited",
        "credited to",
        "credited from",
        "credited by",
        "has been credited",
        "was credited",
        "spent at",
        "spent on",
        "paid to",
        "paid at",
        "paid via",
        "sent to",
        "sent via",
        "received from",
        "received via",
        "withdrawn from",
        "withdrawn at",
        "reversed",
        "reversal",
        "refund of",
        "refund credited",
        "refunded"
    )

    fun classify(sender: String?, body: String): PrefilterResult {
        if (OTP_CODE_PATTERNS.any { it.containsMatchIn(body) }) {
            return PrefilterResult.DropOtp
        }

        if (sender != null && DLT_SENDER.matches(sender) && sender.endsWith("-P")) {
            return PrefilterResult.Filtered("promo_sender")
        }

        if (SALARY_PATTERNS.any { it.containsMatchIn(body) }) {
            return PrefilterResult.Filtered("salary")
        }

        if (!AMOUNT.containsMatchIn(body)) {
            return PrefilterResult.Filtered("no_amount")
        }

        if (!TXN_KEYWORDS.containsMatchIn(body)) {
            return PrefilterResult.Filtered("no_txn_keyword")
        }

        val normalizedBody = body.lowercase(Locale.ROOT)
        val mentionsUpcomingEvent = UPCOMING_EVENT_PHRASES.any { normalizedBody.contains(it) }
        val mentionsCompletedEvent = COMPLETED_INDICATORS.any { normalizedBody.contains(it) }
        if (mentionsUpcomingEvent && !mentionsCompletedEvent) {
            return PrefilterResult.Filtered("not_completed")
        }

        val withoutCreditInstruments = NON_CREDIT_PHRASES.fold(body) { text, phrase ->
            phrase.replace(text, " ")
        }
        val isRefundOrReversal = REFUND_OR_REVERSAL_PATTERNS.any { it.containsMatchIn(withoutCreditInstruments) }
        if (!isRefundOrReversal && CREDIT_PATTERNS.any { it.containsMatchIn(withoutCreditInstruments) }) {
            return PrefilterResult.Filtered("credit")
        }

        if (MUTUAL_FUND_PATTERNS.any { it.containsMatchIn(body) }) {
            return PrefilterResult.Filtered("mutual_fund")
        }

        return PrefilterResult.Keep
    }
}
