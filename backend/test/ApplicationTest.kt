package com.mehtasankets.mmflow

import com.fasterxml.jackson.module.kotlin.readValue
import com.mehtasankets.mmflow.app.module
import com.mehtasankets.mmflow.app.objectMapper
import io.ktor.http.*
import kotlin.test.*
import io.ktor.server.testing.*

data class ImmutableRequestBody(val id: Long, val category: String? = null)

class ApplicationTest {
    @Test
    fun testRoot() {
        withTestApplication({ module(testing = true) }) {
            handleRequest(HttpMethod.Get, "/").apply {
                assertEquals(HttpStatusCode.Unauthorized, response.status())
                assertEquals("Unauthenticated call", response.content)
            }
        }
    }

    @Test
    fun `object mapper deserializes immutable request types`() {
        val parsed = objectMapper.readValue<List<ImmutableRequestBody>>("""[{"id":42,"category":"Groceries"}]""")

        assertEquals(ImmutableRequestBody(42, "Groceries"), parsed.single())
    }
}
