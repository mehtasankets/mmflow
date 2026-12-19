package com.mehtasankets.mmflow.processing

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RedactorTest {
    @Test
    fun `removes a balance at the end of a sentence`() {
        val redacted = Redactor.redact(
            "Rs.450.00 debited from a/c XX1234 on 28-11-26. Avl Bal Rs.5000.00."
        )

        assertTrue(redacted.contains("Rs.450.00"))
        assertTrue(redacted.contains("XX1234"))
        assertFalse(redacted.contains("5000"))
        assertFalse(redacted.contains("Avl Bal"))
    }

    @Test
    fun `removes a balance before a comma separated transaction`() {
        val redacted = Redactor.redact(
            "Avl Bal Rs.5000.00, Rs.450.00 debited from a/c XX1234 at SWIGGY."
        )

        assertFalse(redacted.contains("5000"))
        assertTrue(redacted.contains("Rs.450.00"))
        assertTrue(redacted.contains("SWIGGY"))
    }

    @Test
    fun `masks a full card number and keeps the last four digits`() {
        val redacted = Redactor.redact("Card 123456781234 debited Rs.450.00 at AMAZON.")

        assertTrue(redacted.contains("XXXXXXXX1234"))
        assertFalse(redacted.contains("12345678"))
    }

    @Test
    fun `masks an account number and keeps the last four digits`() {
        val redacted = Redactor.redact("Rs.450.00 debited from a/c 123456789012 on 28-11-26.")

        assertTrue(redacted.contains("XXXXXXXX9012"))
        assertFalse(redacted.contains("12345678"))
    }

    @Test
    fun `masks a grouped card number and keeps the last four digits`() {
        val redacted = Redactor.redact("Card 1234 5678 9012 3456 debited Rs.450.00 at AMAZON.")

        assertTrue(redacted.contains("XXXXXXXX3456"))
        assertFalse(redacted.contains("1234 5678"))
    }

    @Test
    fun `keeps an already masked card number`() {
        val redacted = Redactor.redact("Rs.450.00 debited from card XX1234 at SWIGGY.")

        assertTrue(redacted.contains("XX1234"))
    }

    @Test
    fun `keeps transaction reference numbers`() {
        val redacted = Redactor.redact(
            "Rs.450.00 debited from a/c XX1234. UPI Ref 433211223344."
        )

        assertTrue(redacted.contains("433211223344"))
    }

    @Test
    fun `masks an account number even when the sms says UPI before it`() {
        val redacted = Redactor.redact("UPI debit from A/c 123456781234 for Rs 450")

        assertTrue(redacted.contains("XXXXXXXX1234"))
        assertFalse(redacted.contains("12345678"))
    }

    @Test
    fun `removes avl dot bal and available bal variants`() {
        val avlDot = Redactor.redact("Rs.450.00 debited from a/c XX1234. Avl. Bal Rs 1,234.00.")
        assertFalse(avlDot.contains("1,234"))
        assertFalse(avlDot.contains("Avl"))

        val available = Redactor.redact("Rs.450.00 debited from a/c XX1234. Available Bal INR 500.")
        assertFalse(available.contains("500"))
        assertFalse(available.contains("Available"))

        val shortBal = Redactor.redact("Rs.450.00 debited from a/c XX1234. Bal Rs. 5000.00")
        assertFalse(shortBal.contains("5000"))
    }

    @Test
    fun `keeps bare balance words when no amount follows`() {
        val redacted = Redactor.redact(
            "Rs.450.00 debited from a/c XX1234. Transfer to wallet balance to bank " +
                "towards outstanding balance."
        )

        assertTrue(redacted.contains("wallet balance to bank"))
        assertTrue(redacted.contains("outstanding balance"))
    }

    @Test
    fun `keeps large amounts`() {
        val redacted = Redactor.redact("Rs.12345678 debited from a/c XX1234.")

        assertTrue(redacted.contains("Rs.12345678"))
    }

    @Test
    fun `no output has more than four unmasked digits outside amounts and references`() {
        val redacted = Redactor.redact(
            "Rs.450.00 debited from a/c 123456789012 at SWIGGY. " +
                "Card 1234 5678 9012 3456 used. UPI Ref 433211223344. " +
                "Avl Bal Rs.5000.00."
        )

        val withoutAmountsAndRefs = redacted
            .replace("Rs.450.00", "")
            .replace("433211223344", "")
        assertFalse(Regex("\\d{5,}").containsMatchIn(withoutAmountsAndRefs), redacted)
    }
}
