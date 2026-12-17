package com.mehtasankets.mmflow.llm

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.readValue
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.time.Instant
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Manual golden-set run against the real provider.
 *
 * It is excluded from the default build. Run it with:
 *   LLM_API_KEY=... LLM_MODEL=... LLM_BASE_URL=https://api.openai.com/v1 ./gradlew llmTest
 */
class GoldenSetTest {
    private val objectMapper = ObjectMapper().findAndRegisterModules()
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)

    @Test
    fun `reports field level accuracy on the golden set`() {
        val apiKey = System.getenv("LLM_API_KEY")
        val model = System.getenv("LLM_MODEL")
        assumeTrue(
            "Set LLM_API_KEY and LLM_MODEL to run the golden set",
            !apiKey.isNullOrBlank() && !model.isNullOrBlank()
        )

        val cases = loadCases()
        val client = AnthropicLlmClient(
            objectMapper,
            apiKey!!,
            model!!,
            System.getenv("LLM_BASE_URL")?.takeIf { it.isNotBlank() } ?: "https://api.anthropic.com"
        )

        var compared = 0
        var matched = 0
        val perField = linkedMapOf<String, IntArray>()
        cases.forEachIndexed { index, case ->
            val extraction = runBlocking {
                client.extract(
                    ExtractionInput(
                        sender = case.sender,
                        redactedBody = case.body,
                        receivedAt = OffsetDateTimeParser.parse(case.receivedAt),
                        paidBy = "Golden",
                        categories = case.categories,
                        knownMerchants = case.knownMerchants.map { it[0] to it[1] }
                    )
                )
            }
            case.expected.forEach { (field, expected) ->
                compared++
                val counts = perField.getOrPut(field) { intArrayOf(0, 0) }
                counts[0]++
                val actual = valueOf(extraction, field)
                if (matches(expected, actual)) {
                    matched++
                    counts[1]++
                } else {
                    println("case ${index + 1} mismatch: $field expected=$expected actual=$actual")
                }
            }
        }

        val accuracy = if (compared == 0) 0.0 else matched * 100.0 / compared
        println("Golden set: ${cases.size} cases, $compared fields compared")
        perField.forEach { (field, counts) ->
            val fieldAccuracy = if (counts[0] == 0) 0.0 else counts[1] * 100.0 / counts[0]
            println("  %-13s %d/%d (%.1f%%)".format(field, counts[1], counts[0], fieldAccuracy))
        }
        println("Golden set field accuracy: $matched/$compared (${"%.1f".format(accuracy)}%)")
        assertTrue(cases.size >= 5, "Expected at least 5 golden SMS cases")
    }

    private fun loadCases(): List<GoldenCase> {
        val resource = javaClass.classLoader.getResourceAsStream("golden_sms.json")
            ?: error("Missing test resource: golden_sms.json")
        return resource.bufferedReader().use { objectMapper.readValue(it.readText()) }
    }

    private fun valueOf(extraction: Extraction, field: String): Any? {
        return when (field) {
            "isTransaction" -> extraction.isTransaction
            "direction" -> extraction.direction
            "amount" -> extraction.amount
            "date" -> extraction.date
            "merchant" -> extraction.merchant
            "description" -> extraction.description
            "category" -> extraction.category
            "instrument" -> extraction.instrument
            "txnRef" -> extraction.txnRef
            "kind" -> extraction.kind
            "confidence" -> extraction.confidence
            "note" -> extraction.note
            else -> null
        }
    }

    private fun matches(expected: Any?, actual: Any?): Boolean {
        return when {
            expected is Number && actual is Number ->
                abs(expected.toDouble() - actual.toDouble()) <= 0.01
            expected == null -> actual == null
            actual == null -> false
            else -> expected.toString().equals(actual.toString(), ignoreCase = true)
        }
    }

    private data class GoldenCase(
        val sender: String? = null,
        val body: String,
        val receivedAt: String,
        val categories: List<String> = emptyList(),
        val knownMerchants: List<List<String>> = emptyList(),
        val expected: Map<String, Any?> = emptyMap()
    )

    private object OffsetDateTimeParser {
        fun parse(value: String): Instant = java.time.OffsetDateTime.parse(value).toInstant()
    }
}
