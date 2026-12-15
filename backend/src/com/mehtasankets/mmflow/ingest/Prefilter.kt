package com.mehtasankets.mmflow.ingest

import java.util.Locale

sealed class PrefilterResult {
    object Keep : PrefilterResult()
    object DropOtp : PrefilterResult()
    data class Filtered(val reason: String) : PrefilterResult()
}

object Prefilter {
    private val OTP_PATTERNS = listOf(
        Regex("\\botp\\b", RegexOption.IGNORE_CASE),
        Regex("one[- ]time password", RegexOption.IGNORE_CASE),
        Regex("verification code", RegexOption.IGNORE_CASE),
        Regex("\\bcode is\\b", RegexOption.IGNORE_CASE),
        Regex(
            "(?is)(do\\s+not\\s+share.{0,40}\\b\\d{4,8}\\b|\\b\\d{4,8}\\b.{0,40}do\\s+not\\s+share)",
            RegexOption.IGNORE_CASE
        )
    )

    private val DLT_SENDER = Regex("^[A-Z]{2}-[A-Z0-9]{3,9}(-[A-Z])?$")
    private val AMOUNT = Regex("(rs\\.?|inr|₹)\\s?[\\d,]+(\\.\\d{1,2})?", RegexOption.IGNORE_CASE)
    private val TXN_KEYWORDS = Regex(
        "\\b(debited|credited|spent|paid|sent|received|withdrawn|refund|reversed|purchase|txn|transaction)\\b",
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
        "refund of",
        "refund credited"
    )

    fun classify(sender: String?, body: String): PrefilterResult {
        if (OTP_PATTERNS.any { it.containsMatchIn(body) }) {
            val normalizedBody = body.lowercase(Locale.ROOT)
            val mentionsCompletedEvent = COMPLETED_INDICATORS.any { normalizedBody.contains(it) }
            if (!mentionsCompletedEvent) {
                return PrefilterResult.DropOtp
            }
        }

        if (sender != null && DLT_SENDER.matches(sender) && sender.endsWith("-P")) {
            return PrefilterResult.Filtered("promo_sender")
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

        return PrefilterResult.Keep
    }
}
