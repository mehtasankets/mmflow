package com.mehtasankets.mmflow.llm

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Locale

open class LlmException(message: String) : RuntimeException(message)

class LlmProviderException(message: String, cause: Throwable? = null) : LlmException(message) {
    init {
        if (cause != null) {
            initCause(cause)
        }
    }
}

class AnthropicLlmClient(
    private val objectMapper: ObjectMapper,
    private val apiKey: String,
    private val model: String,
    baseUrl: String = "https://api.anthropic.com",
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build(),
    private val retryWaiter: suspend (Long) -> Unit = { delay(it) },
    private val prompt: String = loadPrompt()
) : LlmClient {
    private val normalizedBaseUrl: String = baseUrl.trimEnd('/')
    private val openAiCompatible: Boolean = isOpenAiCompatible(normalizedBaseUrl)
    private val endpoint: URI = if (openAiCompatible) {
        URI.create("$normalizedBaseUrl/chat/completions")
    } else {
        URI.create("$normalizedBaseUrl/v1/messages")
    }

    override suspend fun extract(input: ExtractionInput): Extraction = withContext(Dispatchers.IO) {
        val requestBuilder = HttpRequest.newBuilder(endpoint)
            .timeout(Duration.ofSeconds(60))
            .header("content-type", "application/json")
        if (openAiCompatible) {
            requestBuilder.header("authorization", "Bearer $apiKey")
        } else {
            requestBuilder.header("x-api-key", apiKey)
            requestBuilder.header("anthropic-version", "2023-06-01")
        }
        val request = requestBuilder
            .POST(HttpRequest.BodyPublishers.ofString(buildRequestBody(input)))
            .build()

        for (attempt in 0..3) {
            val response = try {
                httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            } catch (e: IOException) {
                if (attempt < 3) {
                    retryWaiter(BACKOFF_MILLIS[attempt])
                    continue
                }
                throw LlmProviderException("LLM request failed after retries", e)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw LlmProviderException("LLM request was interrupted", e)
            }
            if (response.statusCode() == 200) {
                return@withContext parseResponse(response.body(), input.categories)
            }
            if (response.statusCode() in RETRYABLE_STATUSES && attempt < 3) {
                val retryAfter = response.headers().firstValue("retry-after").orElse(null)
                retryWaiter(retryAfterMillis(retryAfter) ?: BACKOFF_MILLIS[attempt])
                continue
            }
            throw LlmProviderException("LLM request failed with status ${response.statusCode()}")
        }
        throw LlmProviderException("LLM request failed after retries")
    }

    private fun buildRequestBody(input: ExtractionInput): String {
        return if (openAiCompatible) buildOpenAiRequestBody(input) else buildAnthropicRequestBody(input)
    }

    private fun buildAnthropicRequestBody(input: ExtractionInput): String {
        val root = objectMapper.createObjectNode()
        root.put("model", model)
        root.put("max_tokens", 512)
        root.put("temperature", 0)
        root.put("system", prompt)

        val messages = root.putArray("messages")
        messages.addObject().apply {
            put("role", "user")
            put("content", buildInputJson(input))
        }

        val tools = root.putArray("tools")
        tools.addObject().apply {
            put("name", "record_transaction")
            put("description", "Record one financial transaction extracted from an SMS.")
            set<JsonNode>("input_schema", objectMapper.readTree(EXTRACTION_SCHEMA))
        }
        root.set<JsonNode>(
            "tool_choice",
            objectMapper.createObjectNode().apply {
                put("type", "tool")
                put("name", "record_transaction")
            }
        )
        return objectMapper.writeValueAsString(root)
    }

    private fun buildOpenAiRequestBody(input: ExtractionInput): String {
        val root = objectMapper.createObjectNode()
        root.put("model", model)
        root.put("max_completion_tokens", 512)
        root.put("reasoning_effort", "none")

        val messages = root.putArray("messages")
        messages.addObject().apply {
            put("role", "system")
            put("content", prompt)
        }
        messages.addObject().apply {
            put("role", "user")
            put("content", buildInputJson(input))
        }

        val tool = objectMapper.createObjectNode()
        tool.put("type", "function")
        tool.set<JsonNode>(
            "function",
            objectMapper.createObjectNode().apply {
                put("name", "record_transaction")
                put("description", "Record one financial transaction extracted from an SMS.")
                set<JsonNode>("parameters", objectMapper.readTree(EXTRACTION_SCHEMA))
            }
        )
        root.putArray("tools").add(tool)
        root.set<JsonNode>(
            "tool_choice",
            objectMapper.createObjectNode().apply {
                put("type", "function")
                set<JsonNode>(
                    "function",
                    objectMapper.createObjectNode().apply { put("name", "record_transaction") }
                )
            }
        )
        return objectMapper.writeValueAsString(root)
    }

    private fun buildInputJson(input: ExtractionInput): String {
        val node = objectMapper.createObjectNode()
        if (input.sender == null) {
            node.putNull("sender")
        } else {
            node.put("sender", input.sender)
        }
        node.put("redactedBody", input.redactedBody)
        node.put("receivedAt", input.receivedAt.toString())
        node.put("paidBy", input.paidBy)
        node.putArray("categories").apply {
            input.categories.forEach { add(it) }
        }
        node.putArray("knownMerchants").apply {
            input.knownMerchants.forEach { (merchantKey, category) ->
                addObject().apply {
                    put("merchantKey", merchantKey)
                    put("category", category)
                }
            }
        }
        return objectMapper.writeValueAsString(node)
    }

    private fun parseResponse(body: String, allowedCategories: List<String>): Extraction {
        val root = objectMapper.readTree(body)
            ?: throw LlmException("LLM response was empty")
        val input = if (openAiCompatible) parseOpenAiToolInput(root) else parseAnthropicToolInput(root)

        val amount = input.get("amount")?.takeIf { it.isNumber }?.asDouble()
        val isTransaction = input.path("isTransaction").asBoolean(false) && amount != null && amount > 0
        val direction = textOrNull(input, "direction")
            ?.uppercase(Locale.ROOT)
            ?.takeIf { it == "DEBIT" || it == "CREDIT" }
        val category = textOrNull(input, "category")?.takeIf { allowedCategories.contains(it) }
        val kind = textOrNull(input, "kind")?.uppercase(Locale.ROOT)
        val confidence = input.get("confidence")
            ?.takeIf { it.isNumber }
            ?.asDouble()
            ?.coerceIn(0.0, 1.0)
            ?: 0.0

        return Extraction(
            isTransaction = isTransaction,
            direction = direction,
            amount = amount,
            date = textOrNull(input, "date"),
            merchant = textOrNull(input, "merchant"),
            description = textOrNull(input, "description"),
            category = category,
            instrument = textOrNull(input, "instrument"),
            txnRef = textOrNull(input, "txnRef"),
            kind = kind,
            confidence = confidence,
            note = textOrNull(input, "note")
        )
    }

    private fun parseAnthropicToolInput(root: JsonNode): JsonNode {
        val content = root.path("content")
        if (!content.isArray) {
            throw LlmException("LLM response did not contain a tool_use block")
        }

        var toolUse: JsonNode? = null
        content.forEach { block ->
            if (block.path("type").asText() == "tool_use" &&
                block.path("name").asText() == "record_transaction"
            ) {
                toolUse = block
            }
        }
        val input = toolUse?.get("input")
        if (input == null || !input.isObject) {
            throw LlmException("LLM response did not contain a record_transaction tool_use block")
        }
        return input
    }

    private fun parseOpenAiToolInput(root: JsonNode): JsonNode {
        val choices = root.path("choices")
        if (!choices.isArray || choices.size() == 0) {
            throw LlmException("LLM response did not contain a choice")
        }
        val toolCalls = choices.get(0).path("message").path("tool_calls")
        if (toolCalls.isArray) {
            toolCalls.forEach { call ->
                val function = call.path("function")
                if (function.path("name").asText() == "record_transaction") {
                    val arguments = function.path("arguments")
                    val input = when {
                        arguments.isObject -> arguments
                        arguments.isTextual -> try {
                            objectMapper.readTree(arguments.asText())
                        } catch (e: Exception) {
                            throw LlmException("LLM tool arguments were not valid JSON")
                        }
                        else -> null
                    }
                    if (input != null && input.isObject) {
                        return input
                    }
                }
            }
        }
        throw LlmException("LLM response did not contain a record_transaction tool call")
    }

    private fun isOpenAiCompatible(baseUrl: String): Boolean {
        val uri = try {
            URI.create(baseUrl)
        } catch (e: IllegalArgumentException) {
            return false
        }
        val host = uri.host?.lowercase(Locale.ROOT) ?: ""
        val path = uri.path?.trimEnd('/') ?: ""
        if (host.endsWith("anthropic.com")) {
            return false
        }
        return host == "api.openai.com" || host.endsWith(".openai.com") || path.endsWith("/v1")
    }

    private fun textOrNull(node: JsonNode, field: String): String? {
        val value = node.get(field) ?: return null
        if (value.isNull) {
            return null
        }
        return value.asText().trim().ifEmpty { null }
    }

    private fun retryAfterMillis(value: String?): Long? {
        if (value.isNullOrBlank()) {
            return null
        }
        return value.trim().toLongOrNull()?.let { it * 1000 }?.takeIf { it >= 0 }
    }

    private companion object {
        private val RETRYABLE_STATUSES = setOf(429, 500, 502, 503, 529)
        private val BACKOFF_MILLIS = longArrayOf(2000, 4000, 8000)

        private fun loadPrompt(): String {
            val resource = AnthropicLlmClient::class.java.getResourceAsStream("/prompts/extract_sms.txt")
                ?: error("Missing prompt resource: /prompts/extract_sms.txt")
            return resource.bufferedReader().use { it.readText() }
        }

        private val EXTRACTION_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "isTransaction": { "type": "boolean" },
                "direction": { "type": ["string", "null"], "description": "DEBIT or CREDIT" },
                "amount": { "type": ["number", "null"] },
                "date": { "type": ["string", "null"], "description": "YYYY-MM-DD if stated in the SMS" },
                "merchant": { "type": ["string", "null"] },
                "description": { "type": ["string", "null"] },
                "category": { "type": ["string", "null"] },
                "instrument": { "type": ["string", "null"] },
                "txnRef": { "type": ["string", "null"] },
                "kind": { "type": ["string", "null"], "description": "PURCHASE, TRANSFER, CC_BILL_PAYMENT, REFUND, ATM, SALARY or OTHER" },
                "confidence": { "type": "number" },
                "note": { "type": ["string", "null"] }
              },
              "required": ["isTransaction", "direction", "amount", "date", "merchant", "description", "category", "instrument", "txnRef", "kind", "confidence", "note"],
              "additionalProperties": false
            }
        """.trimIndent()
    }
}
