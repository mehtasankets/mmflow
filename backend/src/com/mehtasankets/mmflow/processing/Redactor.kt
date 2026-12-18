package com.mehtasankets.mmflow.processing

/**
 * Removes sensitive fragments from an SMS before it is sent to the LLM.
 * The stored raw_sms.body always stays unredacted.
 */
object Redactor {
    private val BALANCE_PHRASES = Regex(
        "(?i)\\b(?:avl\\.?\\s*bal|avbl\\.?\\s*bal|available\\s+bal(?:ance)?)\\b\\s*[:.]?" +
            "|\\b(?:bal|balance)\\b\\s*[:.]?\\s*(?=(?:rs\\.?|inr|₹))",
        RegexOption.IGNORE_CASE
    )
    private val AMOUNT = Regex("(?i)(rs\\.?|inr|₹)\\s?[\\d,]+(\\.\\d{1,2})?")
    private val SENTENCE_END = Regex("[.!?\\n]")

    private val GROUPED_CARD_NUMBER = Regex("\\b(?:\\d{4}[ -]){1,3}\\d{4}\\b")
    private val DIGIT_RUN = Regex("\\d{8,}")
    private val AMOUNT_CONTEXT = Regex("(?i)(rs\\.?|inr|₹)\\s?$")
    private val REFERENCE_CONTEXT = Regex("(?i)\\b(?:ref|rrn|utr)(?:\\s*no\\.?)?[\\s:]*$")
    private val ACCOUNT_CONTEXT = Regex(
        "(?i)\\b(?:a/c|acct|account|card)(?:\\s*(?:no\\.?|number|ending))?[\\s:]*$"
    )

    fun redact(body: String): String {
        var result = removeBalances(body)
        result = maskGroupedCardNumbers(result)
        result = maskDigitRuns(result)
        return result.replace(Regex("[ \\t]+"), " ").trim()
    }

    private fun removeBalances(body: String): String {
        var result = body
        var searchFrom = 0
        while (searchFrom < result.length) {
            val phrase = BALANCE_PHRASES.find(result, searchFrom) ?: break
            val afterPhrase = phrase.range.last + 1
            val sentenceEnd = SENTENCE_END.find(result, afterPhrase)
            val amount = AMOUNT.find(result, afterPhrase)

            val endExclusive = when {
                sentenceEnd != null && (amount == null || sentenceEnd.range.first < amount.range.first) ->
                    sentenceEnd.range.last + 1
                amount != null -> amount.range.last + 1
                sentenceEnd != null -> sentenceEnd.range.last + 1
                else -> result.length
            }

            var realEnd = endExclusive
            while (realEnd < result.length && result[realEnd] in charArrayOf(' ', ',', ';')) {
                realEnd++
            }
            result = result.removeRange(phrase.range.first, realEnd)
            searchFrom = phrase.range.first
        }
        return result
    }

    private fun maskGroupedCardNumbers(text: String): String {
        return replaceMatches(text, GROUPED_CARD_NUMBER)
    }

    private fun maskDigitRuns(text: String): String {
        return replaceMatches(text, DIGIT_RUN)
    }

    private fun replaceMatches(text: String, regex: Regex): String {
        val output = StringBuilder()
        var last = 0
        regex.findAll(text).forEach { match ->
            val start = match.range.first
            val before = text.substring(maxOf(0, start - 40), start)
            val isAmount = AMOUNT_CONTEXT.containsMatchIn(before)
            val isAccount = ACCOUNT_CONTEXT.containsMatchIn(before)
            val isReference = REFERENCE_CONTEXT.containsMatchIn(before)
            if (isAmount || (isReference && !isAccount)) {
                return@forEach
            }
            val digits = match.value.filter { it.isDigit() }
            if (digits.length < 8) {
                return@forEach
            }
            output.append(text, last, start)
            output.append("X".repeat(digits.length - 4))
            output.append(digits.takeLast(4))
            last = match.range.last + 1
        }
        output.append(text, last, text.length)
        return output.toString()
    }
}
