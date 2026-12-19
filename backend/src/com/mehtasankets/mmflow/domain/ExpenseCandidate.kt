package com.mehtasankets.mmflow.domain

import java.time.Instant

data class ExpenseCandidate(
    val id: Long? = null,
    val rawSmsId: Long,
    val expenseSheetName: String,
    val paidBy: String,
    val date: Instant,
    val amount: Double,
    val direction: String,
    val merchant: String?,
    val merchantKey: String?,
    val description: String,
    val category: String?,
    val instrument: String?,
    val txnRef: String?,
    val confidence: Double?,
    val note: String?,
    val suggestion: String,
    val relatedCandidateId: Long? = null,
    val status: String = "PENDING",
    val expenseId: Long? = null,
    val createdAt: Instant,
    val reviewedAt: Instant? = null,
    val reviewedBy: String? = null
)
