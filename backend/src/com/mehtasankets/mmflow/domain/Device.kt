package com.mehtasankets.mmflow.domain

data class Device(
    val id: String,
    val tokenHash: String,
    val userIdentity: String,
    val paidBy: String,
    val expenseSheetName: String,
    val enabled: Boolean,
    val createdAt: String
)
