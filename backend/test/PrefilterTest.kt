package com.mehtasankets.mmflow.ingest

import kotlin.test.Test
import kotlin.test.assertEquals

class PrefilterTest {
    @Test
    fun `rupay credit card spend with rupee symbol is kept`() {
        val result = Prefilter.classify(
            "AX-FEDBK-S",
            "Hi! Your txn of ₹390.00 at SAMPLE SHOP on your Scapia Federal RuPay credit card was successful."
        )
        assertEquals(PrefilterResult.Keep, result)
    }

    @Test
    fun `card spend is kept`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.450.00 debited from your HDFC Bank Credit Card ending 1234 at SWIGGY on 28-11-26."
        )
        assertEquals(PrefilterResult.Keep, result)
    }

    @Test
    fun `upi debit is kept`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.450.00 debited from a/c XX1234 on 28-11-26 to VPA ramesh@okaxis. UPI Ref 433211223344."
        )
        assertEquals(PrefilterResult.Keep, result)
    }

    @Test
    fun `upi credit is filtered`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.500.00 credited to a/c XX1234 from VPA friend@okaxis on 28-11-26. UPI Ref 123."
        )
        assertEquals(PrefilterResult.Filtered("credit"), result)
    }

    @Test
    fun `atm withdrawal is kept`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.2000.00 withdrawn from ATM a/c XX1234 on 28-11-26."
        )
        assertEquals(PrefilterResult.Keep, result)
    }

    @Test
    fun `neft credit is filtered`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "NEFT Rs.10000.00 credited to a/c XX1234 on 28-11-26 from ABC Ltd."
        )
        assertEquals(PrefilterResult.Filtered("credit"), result)
    }

    @Test
    fun `refund is kept for refund extraction`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.450.00 refund credited to your card ending 1234."
        )
        assertEquals(PrefilterResult.Keep, result)
    }

    @Test
    fun `refunded spelling is kept for refund extraction`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.450.00 refunded to your card ending 1234."
        )
        assertEquals(PrefilterResult.Keep, result)
    }

    @Test
    fun `reversed transaction is kept for refund extraction`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Txn of Rs.450.00 at SWIGGY on card ending 1234 has been reversed and credited back."
        )
        assertEquals(PrefilterResult.Keep, result)
    }

    @Test
    fun `reversal transaction is kept for refund extraction`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Reversal of Rs.450.00 from a/c XX1234 at SWIGGY. Amount credited to card ending 1234."
        )
        assertEquals(PrefilterResult.Keep, result)
    }

    @Test
    fun `payment received towards a credit card is filtered as credit`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "DEAR CUSTOMER, PAYMENT OF Rs. 2500.00 RECEIVED TOWARDS YOUR CREDIT CARD ENDING WITH 1234 " +
                "ON 08-01-2026. YOUR AVAILABLE CREDIT LIMIT IS RS. 50000.00"
        )
        assertEquals(PrefilterResult.Filtered("credit"), result)
    }

    @Test
    fun `cashback credited is filtered as credit`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.50.00 cashback credited to your card ending 1234."
        )
        assertEquals(PrefilterResult.Filtered("credit"), result)
    }

    @Test
    fun `card debit mentioning credit card and credit limit is kept`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.450.00 debited from your Credit Card ending 1234 at SWIGGY. " +
                "Available Credit Limit is Rs.50000.00."
        )
        assertEquals(PrefilterResult.Keep, result)
    }

    @Test
    fun `debit towards credit card bill payment is kept`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.2500.00 debited from a/c XX1234 towards your Credit Card bill payment on 08-01-26."
        )
        assertEquals(PrefilterResult.Keep, result)
    }

    @Test
    fun `mutual fund sip debit is filtered`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.2000.00 debited from a/c XX1234 towards SIP in SAMPLE Mutual Fund on 08-01-26."
        )
        assertEquals(PrefilterResult.Filtered("mutual_fund"), result)
    }

    @Test
    fun `mutual fund purchase debit is filtered`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.5000.00 debited from a/c XX1234 for MF purchase UTR Ref 900000000101."
        )
        assertEquals(PrefilterResult.Filtered("mutual_fund"), result)
    }

    @Test
    fun `fund transfer debit is kept`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.1000.00 debited from a/c XX1234 for fund transfer to VPA friend@okaxis."
        )
        assertEquals(PrefilterResult.Keep, result)
    }

    @Test
    fun `otp is dropped`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "123456 is your OTP for this transaction. Do not share it with anyone."
        )
        assertEquals(PrefilterResult.DropOtp, result)
    }

    @Test
    fun `verification code is dropped`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Verification code 1234. Do not share this code with anyone."
        )
        assertEquals(PrefilterResult.DropOtp, result)
    }

    @Test
    fun `otp to complete a payment is dropped`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "482913 is your OTP to complete payment of Rs.1,499.00 paid to AMAZON."
        )
        assertEquals(PrefilterResult.DropOtp, result)
    }

    @Test
    fun `debit with account last four near an otp warning is kept`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.450.00 debited from a/c XX1234. Never share OTP."
        )
        assertEquals(PrefilterResult.Keep, result)
    }

    @Test
    fun `debit with card last four and helpline near an otp warning is kept`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.450.00 spent on card XX1234 at SWIGGY. Do not share OTP. Call 18002586161"
        )
        assertEquals(PrefilterResult.Keep, result)
    }

    @Test
    fun `debit with upi ref near an otp warning is kept`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Sent Rs.200 to SHOP via UPI Ref 433211223344. Never share OTP"
        )
        assertEquals(PrefilterResult.Keep, result)
    }

    @Test
    fun `your otp is code is dropped`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Your OTP is 482913 for this transaction."
        )
        assertEquals(PrefilterResult.DropOtp, result)
    }

    @Test
    fun `otp colon code is dropped`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "OTP: 482913 for txn of Rs.1,499.00 at AMAZON."
        )
        assertEquals(PrefilterResult.DropOtp, result)
    }

    @Test
    fun `card debit with an otp warning is kept`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.450.00 debited from your HDFC Bank Credit Card ending 1234 at SWIGGY on 28-11-26. " +
                "Never share OTP with anyone."
        )
        assertEquals(PrefilterResult.Keep, result)
    }

    @Test
    fun `upi debit with an otp warning is kept`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.450.00 debited from a/c XX1234 to VPA ramesh@okaxis on 28-11-26. " +
                "Do not share your OTP or PIN with anyone."
        )
        assertEquals(PrefilterResult.Keep, result)
    }

    @Test
    fun `promotional dlt sender is filtered`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-P",
            "Rs.500.00 cashback offer on your card. Txn at Amazon."
        )
        assertEquals(PrefilterResult.Filtered("promo_sender"), result)
    }

    @Test
    fun `salary credit is filtered`() {
        val result = Prefilter.classify(
            "AX-KOTAKB-S",
            "Rs.12500.00 credited to your Account XX0000 via NEFT from beneficiary " +
                "SAMPLE TECHNOLOGIES P L - SALARY TRANSIT. UTR Ref. TESTN00000000101"
        )
        assertEquals(PrefilterResult.Filtered("salary"), result)
    }

    @Test
    fun `payroll credit is filtered`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Your monthly payroll credit of Rs.10000.00 has been credited to a/c XX1234."
        )
        assertEquals(PrefilterResult.Filtered("salary"), result)
    }

    @Test
    fun `a completed transaction with an upcoming reminder is kept`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.500.00 debited from a/c XX1234 at SWIGGY. Rs.500.00 will be debited on 05-12-26 towards your EMI."
        )
        assertEquals(PrefilterResult.Keep, result)
    }

    @Test
    fun `emi reminder is filtered as not completed`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.5000.00 will be debited on 05-12-26 towards your EMI."
        )
        assertEquals(PrefilterResult.Filtered("not_completed"), result)
    }

    @Test
    fun `offer is filtered as not completed`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.100 cashback upto 50% on your next purchase."
        )
        assertEquals(PrefilterResult.Filtered("not_completed"), result)
    }

    @Test
    fun `balance alert without a transaction keyword is filtered`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Your available balance is Rs.5000.00."
        )
        assertEquals(PrefilterResult.Filtered("no_txn_keyword"), result)
    }

    @Test
    fun `body without an amount is filtered`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Your card was debited at Swiggy."
        )
        assertEquals(PrefilterResult.Filtered("no_amount"), result)
    }

    @Test
    fun `body without a transaction keyword is filtered`() {
        val result = Prefilter.classify(
            "AX-HDFCBK-S",
            "Rs.500.00 available balance."
        )
        assertEquals(PrefilterResult.Filtered("no_txn_keyword"), result)
    }
}
