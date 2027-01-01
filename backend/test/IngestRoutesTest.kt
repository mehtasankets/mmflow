package com.mehtasankets.mmflow

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.readValue
import com.mehtasankets.mmflow.app.db
import com.mehtasankets.mmflow.app.ingestRateLimiter
import com.mehtasankets.mmflow.app.module
import com.mehtasankets.mmflow.dao.Db
import com.mehtasankets.mmflow.dao.DeviceDao
import com.mehtasankets.mmflow.dao.SmsDao
import com.mehtasankets.mmflow.dao.migrate
import com.mehtasankets.mmflow.ingest.IngestRateLimiter
import com.mehtasankets.mmflow.ingest.IngestResponse
import com.mehtasankets.mmflow.tools.DeviceProvisioner
import io.ktor.http.*
import io.ktor.server.testing.*
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlin.test.*

class IngestRoutesTest {
    private val objectMapper = ObjectMapper().findAndRegisterModules()
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)

    private lateinit var tempDirectory: File
    private lateinit var dbFile: File
    private lateinit var provisioned: DeviceProvisioner.ProvisionedDevice
    private var previousMode: String? = null

    @BeforeTest
    fun setUp() {
        previousMode = System.getProperty("app.mode")
        System.setProperty("app.mode", "prod")
        tempDirectory = Files.createTempDirectory("mmflow-ingest-test").toFile()
        dbFile = File(tempDirectory, "mmflow.db")
        db = Db(dbFile.path)
        migrate(dbFile.path)
        provisioned = DeviceProvisioner.create(
            db,
            "sanket-iphone",
            "103061349669344984576",
            "Sanket",
            "Monthly Expenses"
        )
        ingestRateLimiter = IngestRateLimiter()
    }

    @AfterTest
    fun tearDown() {
        ingestRateLimiter = IngestRateLimiter()
        if (previousMode == null) {
            System.clearProperty("app.mode")
        } else {
            System.setProperty("app.mode", previousMode!!)
        }
        tempDirectory.deleteRecursively()
    }

    @Test
    fun `ingest rejects missing unknown and disabled tokens`() {
        withApp {
            assertEquals(HttpStatusCode.Unauthorized, postSms(json(sms()), token = null).response.status())
            assertEquals(HttpStatusCode.Unauthorized, postSms(json(sms()), authHeader = "Bearer not-a-real-token").response.status())

            DeviceProvisioner.disable(db, "sanket-iphone")
            assertEquals(HttpStatusCode.Unauthorized, postSms(json(sms())).response.status())

            assertEquals(0, SmsDao(db).findAll().size)
        }
    }

    @Test
    fun `single sms is accepted and stored unredacted`() {
        val receivedAt = "2026-11-28T10:41:00+05:30"
        val item = sms(
            sender = "AX-HDFCBK-S",
            body = "Rs.450.00 debited from a/c XX1234 on 28-11-26 to VPA ramesh@okaxis. UPI Ref 433211223344.",
            receivedAt = receivedAt
        )

        withApp {
            val response = postSms(json(item))

            assertEquals(HttpStatusCode.Accepted, response.response.status())
            assertEquals(IngestResponse(1, 0, 0, 0), parseResponse(response))
            val rows = SmsDao(db).findAll()
            assertEquals(1, rows.size)
            assertEquals("NEW", rows.single().status)
            assertEquals(item["sender"], rows.single().sender)
            assertEquals(item["body"], rows.single().body)
            assertEquals(Instant.parse("2026-11-28T05:11:00Z"), rows.single().receivedAt)
        }
    }

    @Test
    fun `array bodies are supported and duplicates are ignored`() {
        val item = sms(body = "Rs.450.00 debited from a/c XX1234 to VPA ramesh@okaxis.")
        val duplicateWithinRequest = sms(
            body = "Rs.450.00 debited from a/c XX1234 to VPA ramesh@okaxis.",
            receivedAt = "2026-11-28T10:41:30+05:30"
        )

        withApp {
            val first = postSms(json(listOf(item, duplicateWithinRequest)))
            assertEquals(IngestResponse(1, 1, 0, 0), parseResponse(first))
            assertEquals(1, SmsDao(db).findAll().size)

            val second = postSms(json(item))
            assertEquals(IngestResponse(0, 1, 0, 0), parseResponse(second))
            assertEquals(1, SmsDao(db).findAll().size)
        }
    }

    @Test
    fun `otp is dropped and never stored`() {
        val otp = sms(
            body = "123456 is your OTP for this transaction. Do not share it with anyone."
        )
        val valid = sms(body = "Rs.450.00 debited from a/c XX1234 to VPA ramesh@okaxis.")

        withApp {
            val response = postSms(json(listOf(otp, valid)))

            assertEquals(IngestResponse(1, 0, 0, 1), parseResponse(response))
            val rows = SmsDao(db).findAll()
            assertEquals(1, rows.size)
            assertFalse(rows.single().body.contains("OTP"))
        }
    }

    @Test
    fun `filtered messages are stored with a reason`() {
        val promo = sms(
            sender = "AX-HDFCBK-P",
            body = "Rs.500.00 cashback offer on your card. Txn at Amazon."
        )

        withApp {
            val response = postSms(json(promo))

            assertEquals(HttpStatusCode.Accepted, response.response.status())
            assertEquals(IngestResponse(0, 0, 1, 0), parseResponse(response))
            val row = SmsDao(db).findAll().single()
            assertEquals("FILTERED", row.status)
            assertEquals("promo_sender", row.filterReason)
        }
    }

    @Test
    fun `salary messages are stored as filtered and never become new`() {
        val salary = sms(
            sender = "AX-KOTAKB-S",
            body = "Rs.12500.00 credited to your Account XX0000 via NEFT from beneficiary " +
                "SAMPLE TECHNOLOGIES P L - SALARY TRANSIT. UTR Ref. TESTN00000000101"
        )

        withApp {
            val response = postSms(json(salary))

            assertEquals(HttpStatusCode.Accepted, response.response.status())
            assertEquals(IngestResponse(0, 0, 1, 0), parseResponse(response))
            val row = SmsDao(db).findAll().single()
            assertEquals("FILTERED", row.status)
            assertEquals("salary", row.filterReason)
            assertTrue(SmsDao(db).findAll().none { it.status == "NEW" })
        }
    }

    @Test
    fun `credit and mutual fund messages are stored as filtered and never become new`() {
        val credit = sms(
            sender = "AX-HDFCBK-S",
            body = "Rs.500.00 credited to a/c XX1234 from VPA friend@okaxis on 28-11-26. UPI Ref 123."
        )
        val mutualFund = sms(
            sender = "AX-HDFCBK-S",
            body = "Rs.2000.00 debited from a/c XX1234 towards SIP in SAMPLE Mutual Fund on 08-01-26."
        )

        withApp {
            val response = postSms(json(listOf(credit, mutualFund)))

            assertEquals(HttpStatusCode.Accepted, response.response.status())
            assertEquals(IngestResponse(0, 0, 2, 0), parseResponse(response))
            val rows = SmsDao(db).findAll()
            assertEquals(listOf("credit", "mutual_fund"), rows.map { it.filterReason ?: "" }.sorted())
            assertTrue(rows.all { it.status == "FILTERED" })
            assertTrue(rows.none { it.status == "NEW" })
        }
    }

    @Test
    fun `rupee symbol is stored without corruption`() {
        val body = "₹390.00 debited from your card ending 1234 at SHOP."
        val item = sms(body = body)

        withApp {
            val response = postSms(json(item))

            assertEquals(HttpStatusCode.Accepted, response.response.status())
            assertEquals(body, SmsDao(db).findAll().single().body)
        }
    }

    @Test
    fun `reversed transactions are accepted for processing`() {
        val reversal = sms(
            sender = "AX-HDFCBK-S",
            body = "Txn of Rs.450.00 at SWIGGY on card ending 1234 has been reversed and credited back."
        )

        withApp {
            val response = postSms(json(reversal))

            assertEquals(HttpStatusCode.Accepted, response.response.status())
            assertEquals(IngestResponse(1, 0, 0, 0), parseResponse(response))
            val row = SmsDao(db).findAll().single()
            assertEquals("NEW", row.status)
            assertNull(row.filterReason)
        }
    }

    @Test
    fun `validation rejects the whole array and stores nothing`() {
        val valid = sms(body = "Rs.450.00 debited from a/c XX1234 to VPA ramesh@okaxis.")
        val tooLong = sms(body = "Rs.450.00 debited " + "x".repeat(2001))

        withApp {
            val response = postSms(json(listOf(valid, tooLong)))

            assertEquals(HttpStatusCode.BadRequest, response.response.status())
            assertEquals(0, SmsDao(db).findAll().size)
        }
    }

    @Test
    fun `other malformed requests return 400 and store nothing`() {
        withApp {
            assertEquals(
                HttpStatusCode.BadRequest,
                postSms("""{"body": }""").response.status()
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                postSms(json(sms(sender = "x".repeat(65)))).response.status()
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                postSms(json(sms(receivedAt = "not-a-date"))).response.status()
            )
            val tooMany = (1..501).map { sms(body = "Rs.$it.00 debited from a/c XX1234.") }
            assertEquals(
                HttpStatusCode.BadRequest,
                postSms(json(tooMany)).response.status()
            )
            assertEquals(0, SmsDao(db).findAll().size)
        }
    }

    @Test
    fun `epoch milliseconds are accepted for receivedAt`() {
        val item = sms(
            body = "Rs.100.00 debited from a/c XX1234.",
            receivedAt = 1795852260000L
        )

        withApp {
            val response = postSms(json(item))
            assertEquals(HttpStatusCode.Accepted, response.response.status())
            assertEquals(
                Instant.ofEpochMilli(1795852260000L),
                SmsDao(db).findAll().single().receivedAt
            )
        }
    }

    @Test
    fun `epoch seconds are accepted for receivedAt`() {
        val seconds = 1795852260L
        val item = sms(
            body = "Rs.100.00 debited from a/c XX1234.",
            receivedAt = seconds
        )

        withApp {
            val response = postSms(json(item))
            assertEquals(HttpStatusCode.Accepted, response.response.status())
            assertEquals(
                Instant.ofEpochSecond(seconds),
                SmsDao(db).findAll().single().receivedAt
            )
        }
    }

    @Test
    fun `rate limit returns 429 without storing the over-limit request`() {
        ingestRateLimiter = IngestRateLimiter(limit = 2)

        withApp {
            val first = postSms(
                json(
                    listOf(
                        sms(body = "Rs.1.00 debited from a/c XX1234."),
                        sms(body = "Rs.2.00 debited from a/c XX1234.")
                    )
                )
            )
            assertEquals(IngestResponse(2, 0, 0, 0), parseResponse(first))

            val overLimit = postSms(json(sms(body = "Rs.3.00 debited from a/c XX1234.")))
            assertEquals(HttpStatusCode.TooManyRequests, overLimit.response.status())
            assertEquals(2, SmsDao(db).findAll().size)
        }
    }

    private fun withApp(block: TestApplicationEngine.() -> Unit) {
        withTestApplication({ module(testing = true) }, block)
    }

    private fun TestApplicationEngine.postSms(
        body: String,
        token: String? = provisioned.token,
        authHeader: String? = null
    ): TestApplicationCall {
        return handleRequest(HttpMethod.Post, "/ingest/sms") {
            if (authHeader != null) {
                addHeader(HttpHeaders.Authorization, authHeader)
            } else if (token != null) {
                addHeader(HttpHeaders.Authorization, "Bearer $token")
            }
            addHeader(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            setBody(body)
        }
    }

    private fun parseResponse(call: TestApplicationCall): IngestResponse {
        return objectMapper.readValue(call.response.content!!)
    }

    private fun sms(
        sender: String? = "AX-HDFCBK-S",
        body: String = "Rs.450.00 debited from a/c XX1234 to VPA ramesh@okaxis.",
        receivedAt: Any? = "2026-11-28T10:41:00+05:30"
    ): Map<String, Any?> {
        val values = mutableMapOf<String, Any?>("body" to body)
        if (sender != null) {
            values["sender"] = sender
        }
        if (receivedAt != null) {
            values["receivedAt"] = receivedAt
        }
        return values
    }

    private fun json(value: Any): String = objectMapper.writeValueAsString(value)
}
