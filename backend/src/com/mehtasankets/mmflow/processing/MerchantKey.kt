package com.mehtasankets.mmflow.processing

import java.util.Locale

object MerchantKey {
    private val VPA_HANDLE = Regex("@\\S+")
    private val COMMON_SUFFIXES = Regex(
        "\\b(pvt\\s+ltd|private\\s+limited|ltd|india|payments|technologies)\\b",
        RegexOption.IGNORE_CASE
    )
    private val NON_ALPHANUMERIC = Regex("[^a-z0-9]+")

    fun normalize(name: String): String {
        var value = name.lowercase(Locale.ROOT).trim()
        value = VPA_HANDLE.replace(value, " ")
        value = COMMON_SUFFIXES.replace(value, " ")
        value = NON_ALPHANUMERIC.replace(value, " ")
        return value.trim()
    }
}
