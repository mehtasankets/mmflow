package com.mehtasankets.mmflow.llm

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.time.Duration
import java.time.Instant
import kotlin.test.*

class HttpLlmClientTest {
    private val objectMapper = ObjectMapper().findAndRegisterModules()
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)

    private lateinit var server: HttpServer
    private val responses = ArrayDeque<FakeResponse>()
    private val requestBodies = mutableListOf<String>()
    private val requestPaths = mutableListOf<String>()
    private val requestHeaders = mutableListOf<Map<String, String>>()

    @BeforeTest
    fun setUp() {
        responses.clear()
        requestBodies.clear()
        requestPaths.clear()
        requestHeaders.clear()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/messages") { exchange -> handle(exchange) }
        server.createContext("/v1/chat/completions") { exchange -> handle(exchange) }
        server.start()
    }

    @AfterTest
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun `parses a tool use response and validates the extraction`() {
        responses.addLast(
            success(
                """
                {"isTransaction":true,"direction":"DEBIT","amount":450.0,"date":"2026-11-28",
                 "merchant":"Swiggy","description":"Swiggy order","category":"Groceries",
                 "instrument":"UPI","txnRef":"433211223344","kind":"PURCHASE",
                 "confidence":1.4,"note":null}
                """.trimIndent()
            )
        )
        val waits = mutableListOf<Long>()

        val extraction = runBlocking { client(waits).extract(input()) }

        assertTrue(extraction.isTransaction)
        assertEquals("DEBIT", extraction.direction)
        assertEquals(450.0, extraction.amount)
        assertEquals("Groceries", extraction.category)
        assertEquals("PURCHASE", extraction.kind)
        assertEquals(1.0, extraction.confidence)
        assertTrue(waits.isEmpty())
        val request = requestBodies.single()
        assertTrue(request.contains("\"model\":\"test-model\""))
        assertTrue(request.contains("redactedBody"))
        assertTrue(request.contains("Rs.450.00 debited from a/c XX1234."))
        assertTrue(request.contains("\"record_transaction\""))
    }

    @Test
    fun `an unknown category is dropped and a non-positive amount is not a transaction`() {
        responses.addLast(
            success(
                """
                {"isTransaction":true,"direction":"DEBIT","amount":-5.0,"date":null,
                 "merchant":null,"description":null,"category":"NotAllowed","instrument":null,
                 "txnRef":null,"kind":null,"confidence":2.0,"note":"unsure"}
                """.trimIndent()
            )
        )

        val extraction = runBlocking { client().extract(input()) }

        assertFalse(extraction.isTransaction)
        assertNull(extraction.category)
        assertEquals(1.0, extraction.confidence)
    }

    @Test
    fun `retries retryable statuses and honors retry-after`() {
        responses.addLast(FakeResponse(429, "{}", mapOf("retry-after" to "1")))
        responses.addLast(FakeResponse(500, "{}"))
        responses.addLast(success(transactionInput()))
        val waits = mutableListOf<Long>()

        val extraction = runBlocking { client(waits).extract(input()) }

        assertTrue(extraction.isTransaction)
        assertEquals(listOf(1000L, 4000L), waits)
        assertEquals(3, requestBodies.size)
    }

    @Test
    fun `retries io failures with the same backoff`() {
        val port = java.net.ServerSocket(0).use { it.localPort }
        val waits = mutableListOf<Long>()
        val unreachable = HttpLlmClient(
            objectMapper = objectMapper,
            apiKey = "test-key",
            model = "test-model",
            baseUrl = "http://127.0.0.1:$port",
            httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build(),
            retryWaiter = { waits.add(it) },
            prompt = "system prompt"
        )

        assertFailsWith<LlmProviderException> {
            runBlocking { unreachable.extract(input()) }
        }
        assertEquals(listOf(2000L, 4000L, 8000L), waits)
    }

    @Test
    fun `gives up after three retries`() {
        repeat(4) { responses.addLast(FakeResponse(500, "{}")) }
        val waits = mutableListOf<Long>()

        assertFailsWith<LlmException> {
            runBlocking { client(waits).extract(input()) }
        }
        assertEquals(4, requestBodies.size)
        assertEquals(listOf(2000L, 4000L, 8000L), waits)
    }

    @Test
    fun `does not retry other client errors`() {
        responses.addLast(FakeResponse(400, "{}"))

        assertFailsWith<LlmException> {
            runBlocking { client().extract(input()) }
        }
        assertEquals(1, requestBodies.size)
    }

    @Test
    fun `rejects a response without a record_transaction tool use`() {
        responses.addLast(
            FakeResponse(200, """{"content":[{"type":"text","text":"I cannot help"}]}""")
        )

        assertFailsWith<LlmException> {
            runBlocking { client().extract(input()) }
        }
    }

    @Test
    fun `uses the OpenAI-compatible endpoint for a v1 base URL`() {
        responses.addLast(
            FakeResponse(
                200,
                """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function","function":{"name":"record_transaction","arguments":${objectMapper.writeValueAsString(transactionInput())}}}]}}]}"""
            )
        )

        val extraction = runBlocking {
            openAiClient(reasoningEffort = "none").extract(input())
        }

        assertTrue(extraction.isTransaction)
        assertEquals("DEBIT", extraction.direction)
        assertEquals(450.0, extraction.amount)
        assertEquals("/v1/chat/completions", requestPaths.single())
        assertEquals("Bearer test-key", requestHeaders.single()["authorization"])
        val request = requestBodies.single()
        assertTrue(request.contains("\"max_completion_tokens\":512"))
        assertFalse(request.contains("\"max_tokens\""))
        assertTrue(request.contains("\"reasoning_effort\":\"none\""))
        assertTrue(request.contains("\"type\":\"function\""))
        assertTrue(request.contains("\"name\":\"record_transaction\""))
    }

    @Test
    fun `does not send reasoning effort unless it is configured`() {
        responses.addLast(
            FakeResponse(
                200,
                """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function","function":{"name":"record_transaction","arguments":${objectMapper.writeValueAsString(transactionInput())}}}]}}]}"""
            )
        )

        runBlocking { openAiClient().extract(input()) }

        assertFalse(requestBodies.single().contains("\"reasoning_effort\""))
    }

    @Test
    fun `does not choose the api style from the url`() {
        responses.addLast(success(transactionInput()))
        val client = HttpLlmClient(
            objectMapper = objectMapper,
            apiKey = "test-key",
            model = "test-model",
            baseUrl = "http://127.0.0.1:${server.address.port}/v1",
            httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build(),
            retryWaiter = {},
            prompt = "system prompt"
        )

        runBlocking { client.extract(input()) }

        assertEquals("/v1/messages", requestPaths.single())
    }

    @Test
    fun `rejects an OpenAI-compatible response without a record_transaction tool call`() {
        responses.addLast(
            FakeResponse(
                200,
                """{"choices":[{"message":{"role":"assistant","content":"I cannot help"}}]}"""
            )
        )

        assertFailsWith<LlmException> {
            runBlocking { openAiClient().extract(input()) }
        }
    }

    private fun handle(exchange: HttpExchange) {
        requestBodies.add(exchange.requestBody.use { it.readBytes().toString(Charsets.UTF_8) })
        requestPaths.add(exchange.requestURI.path)
        requestHeaders.add(exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.firstOrNull().orEmpty() })
        val response = responses.removeFirst()
        response.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
        val bytes = response.body.toByteArray(Charsets.UTF_8)
        exchange.sendResponseHeaders(response.status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun openAiClient(reasoningEffort: String? = null): HttpLlmClient {
        return HttpLlmClient(
            objectMapper = objectMapper,
            apiKey = "test-key",
            model = "test-model",
            baseUrl = "http://127.0.0.1:${server.address.port}/v1",
            apiStyle = LlmApiStyle.OPENAI,
            reasoningEffort = reasoningEffort,
            httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build(),
            retryWaiter = {},
            prompt = "system prompt"
        )
    }

    private fun client(waits: MutableList<Long> = mutableListOf()): HttpLlmClient {
        return HttpLlmClient(
            objectMapper = objectMapper,
            apiKey = "test-key",
            model = "test-model",
            baseUrl = "http://127.0.0.1:${server.address.port}",
            httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build(),
            retryWaiter = { waits.add(it) },
            prompt = "system prompt"
        )
    }

    private fun input(): ExtractionInput {
        return ExtractionInput(
            sender = "AX-HDFCBK-S",
            redactedBody = "Rs.450.00 debited from a/c XX1234.",
            receivedAt = Instant.parse("2026-11-28T05:11:00Z"),
            paidBy = "Sanket",
            categories = listOf("Groceries", "Transport"),
            knownMerchants = listOf("swiggy" to "Groceries")
        )
    }

    private fun transactionInput(): String {
        return """
            {"isTransaction":true,"direction":"DEBIT","amount":450.0,"date":null,
             "merchant":null,"description":null,"category":"Groceries","instrument":null,
             "txnRef":null,"kind":"PURCHASE","confidence":0.9,"note":null}
        """.trimIndent()
    }

    private fun success(toolInput: String): FakeResponse {
        return FakeResponse(
            200,
            """{"content":[{"type":"tool_use","name":"record_transaction","input":$toolInput}]}"""
        )
    }

    private data class FakeResponse(
        val status: Int,
        val body: String,
        val headers: Map<String, String> = emptyMap()
    )
}
