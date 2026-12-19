package com.mehtasankets.mmflow.domain

import java.time.Instant

data class RawSms(
    val id: Long,
    val deviceId: String,
    val sender: String?,
    val body: String,
    val receivedAt: Instant,
    val dedupeKey: String,
    val status: String,
    val filterReason: String?,
    val attempts: Int,
    val lastError: String?,
    val createdAt: Instant
)
