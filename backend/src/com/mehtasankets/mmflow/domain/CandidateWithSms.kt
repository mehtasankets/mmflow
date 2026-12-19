package com.mehtasankets.mmflow.domain

import java.time.Instant

data class CandidateWithSms(
    val candidate: ExpenseCandidate,
    val sender: String?,
    val body: String,
    val receivedAt: Instant
)

data class RawSmsAudit(
    val id: Long,
    val sender: String?,
    val body: String,
    val receivedAt: Instant,
    val status: String,
    val filterReason: String?
)

data class ReprocessTarget(
    val id: Long,
    val expenseSheetName: String,
    val status: String,
    val hasCandidate: Boolean
)
