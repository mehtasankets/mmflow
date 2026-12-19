package com.mehtasankets.mmflow.llm

import java.time.Instant

interface LlmClient {
    suspend fun extract(input: ExtractionInput): Extraction
}

data class ExtractionInput(
    val sender: String?,
    val redactedBody: String,
    val receivedAt: Instant,
    val paidBy: String,
    val categories: List<String>,
    val knownMerchants: List<Pair<String, String>>
)

data class Extraction(
    val isTransaction: Boolean,
    val direction: String?,
    val amount: Double?,
    val date: String?,
    val merchant: String?,
    val description: String?,
    val category: String?,
    val instrument: String?,
    val txnRef: String?,
    val kind: String?,
    val confidence: Double,
    val note: String?
)
