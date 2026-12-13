package com.mehtasankets.mmflow.processing

import kotlin.test.Test
import kotlin.test.assertEquals

class MerchantKeyTest {
    @Test
    fun `lowercases and trims`() {
        assertEquals("swiggy", MerchantKey.normalize("  Swiggy  "))
    }

    @Test
    fun `removes the vpa handle`() {
        assertEquals("ramesh kumar", MerchantKey.normalize("ramesh.kumar@okaxis"))
    }

    @Test
    fun `removes common company suffixes`() {
        assertEquals("swiggy", MerchantKey.normalize("Swiggy Payments Pvt Ltd"))
        assertEquals("acme", MerchantKey.normalize("Acme Private Limited"))
        assertEquals("bigbasket", MerchantKey.normalize("BigBasket Technologies India Ltd"))
    }

    @Test
    fun `collapses punctuation and whitespace`() {
        assertEquals("a b c", MerchantKey.normalize("A---B___C"))
    }

    @Test
    fun `handles an empty value`() {
        assertEquals("", MerchantKey.normalize("  "))
    }
}
