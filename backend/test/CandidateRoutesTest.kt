package com.mehtasankets.mmflow

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.readValue
import com.mehtasankets.mmflow.app.db
import com.mehtasankets.mmflow.app.loggedInUsersCache
import com.mehtasankets.mmflow.app.module
import com.mehtasankets.mmflow.dao.CandidateDao
import com.mehtasankets.mmflow.dao.Db
import com.mehtasankets.mmflow.dao.SmsDao
import com.mehtasankets.mmflow.dao.migrate
import com.mehtasankets.mmflow.domain.Expense
import com.mehtasankets.mmflow.domain.ExpenseCandidate
import com.mehtasankets.mmflow.domain.ExpenseSheet
import com.mehtasankets.mmflow.domain.RawSmsAudit
import com.mehtasankets.mmflow.domain.User
import com.mehtasankets.mmflow.domain.UserSession
import com.mehtasankets.mmflow.review.ApprovedResponse
import com.mehtasankets.mmflow.review.CandidateCountResponse
import com.mehtasankets.mmflow.review.CandidateDto
import com.mehtasankets.mmflow.review.IgnoredResponse
import com.mehtasankets.mmflow.review.ReprocessedResponse
import com.mehtasankets.mmflow.tools.DeviceProvisioner
import com.mehtasankets.mmflow.util.Constants
import io.ktor.http.*
import io.ktor.server.testing.*
import io.ktor.sessions.defaultSessionSerializer
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Instant
import kotlin.test.*

class CandidateRoutesTest {
    private val objectMapper = ObjectMapper().findAndRegisterModules()
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
    private val sessionSerializer = defaultSessionSerializer<UserSession>()

    private lateinit var tempDirectory: File
    private lateinit var dbFile: File
    private var previousMode: String? = null
    private var dedupeCounter = 0

    private val ownerIdentity = "owner"
    private val sheet = "Review Sheet"
    private val baseDate = Instant.parse("2026-11-28T05:11:00Z")

    @BeforeTest
    fun setUp() {
        previousMode = System.getProperty("app.mode")
        System.setProperty("app.mode", "prod")
        tempDirectory = Files.createTempDirectory("mmflow-review-test").toFile()
        dbFile = File(tempDirectory, "mmflow.db")
        db = Db(dbFile.path)
        migrate(dbFile.path)
        loggedInUsersCache.clear()
        dedupeCounter = 0
        db.insertExpenseSheets(listOf(ExpenseSheet(ownerIdentity, sheet, "review sheet")))
        DeviceProvisioner.create(db, "device-1", ownerIdentity, "Sanket", sheet)
    }

    @AfterTest
    fun tearDown() {
        loggedInUsersCache.clear()
        if (previousMode == null) {
            System.clearProperty("app.mode")
        } else {
            System.setProperty("app.mode", previousMode!!)
        }
        tempDirectory.deleteRecursively()
    }

    @Test
    fun `candidate list includes original sms and requires sheet access`() {
        addUser("owner-session", ownerIdentity)
        addUser("intruder-session", "intruder")
        val candidate = seedCandidate(body = "Rs.450.00 debited from a/c XX1234 to VPA ramesh@okaxis.")

        withApp {
            val response = perform(
                HttpMethod.Get,
                "/expense/candidates?expenseSheetName=$sheet",
                sessionId = "owner-session"
            )
            assertEquals(HttpStatusCode.OK, response.response.status())
            val rows = objectMapper.readValue<List<CandidateDto>>(response.response.content!!)
            assertEquals(1, rows.size)
            assertEquals(candidate.id, rows.single().id)
            assertEquals("PENDING", rows.single().status)
            assertEquals("ADD", rows.single().suggestion)
            assertEquals("AX-HDFCBK-S", rows.single().sms.sender)
            assertEquals("Rs.450.00 debited from a/c XX1234 to VPA ramesh@okaxis.", rows.single().sms.body)
            assertEquals(baseDate, rows.single().sms.receivedAt)

            val forbidden = perform(
                HttpMethod.Get,
                "/expense/candidates?expenseSheetName=$sheet",
                sessionId = "intruder-session"
            )
            assertEquals(HttpStatusCode.Forbidden, forbidden.response.status())
        }
    }

    @Test
    fun `candidate routes reject unauthenticated calls`() {
        withApp {
            val calls = listOf(
                Request(HttpMethod.Get, "/expense/candidates?expenseSheetName=$sheet"),
                Request(HttpMethod.Get, "/expense/candidates/count?expenseSheetName=$sheet"),
                Request(HttpMethod.Get, "/expense/candidates/filtered?expenseSheetName=$sheet"),
                Request(HttpMethod.Post, "/expense/candidates/approve", "[{\"id\":1}]"),
                Request(HttpMethod.Post, "/expense/candidates/ignore", "{\"ids\":[1]}"),
                Request(HttpMethod.Post, "/expense/candidates/reprocess", "{\"rawSmsIds\":[1]}")
            )
            calls.forEach { request ->
                val response = perform(request.method, request.path, sessionId = null, body = request.body)
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    response.response.status(),
                    "${request.method} ${request.path} should require auth"
                )
            }
        }
    }

    @Test
    fun `count returns pending total and per user counts`() {
        addUser("owner-session", ownerIdentity)
        seedCandidate(paidBy = "Sanket")
        seedCandidate(paidBy = "Sanket")
        seedCandidate(paidBy = "Spouse")
        seedCandidate(paidBy = "Sanket", status = "APPROVED")

        withApp {
            val response = perform(
                HttpMethod.Get,
                "/expense/candidates/count?expenseSheetName=$sheet",
                sessionId = "owner-session"
            )
            assertEquals(HttpStatusCode.OK, response.response.status())
            val count = objectMapper.readValue<CandidateCountResponse>(response.response.content!!)
            assertEquals(3, count.pending)
            assertEquals(mapOf("Sanket" to 2, "Spouse" to 1), count.byPaidBy)
        }
    }

    @Test
    fun `approve inserts expense updates candidate and learns merchant category`() {
        addUser("owner-session", ownerIdentity)
        seedMerchantCategory("ramesh", "Groceries", hits = 3)
        val candidate = seedCandidate(merchantKey = "ramesh", category = "Groceries")

        withApp {
            val response = perform(
                HttpMethod.Post,
                "/expense/candidates/approve",
                sessionId = "owner-session",
                body = json(listOf(mapOf("id" to candidate.id, "description" to "Vegetables")))
            )
            assertEquals(HttpStatusCode.OK, response.response.status())
            assertEquals(ApprovedResponse(1), objectMapper.readValue<ApprovedResponse>(response.response.content!!))

            val expense = expensesFor(sheet).single()
            assertEquals("Vegetables", expense.description)
            assertEquals("Groceries", expense.category)
            assertEquals("Sanket", expense.paidBy)
            assertEquals(450.0, expense.amount)
            assertEquals(baseDate, expense.date)

            val updated = CandidateDao(db).findById(candidate.id!!)!!
            assertEquals("APPROVED", updated.status)
            assertEquals(expense.id, updated.expenseId)
            assertEquals("Vegetables", updated.description)
            assertEquals(ownerIdentity, updated.reviewedBy)
            assertNotNull(updated.reviewedAt)

            val merchant = merchantRow("ramesh")
            assertEquals("Groceries" to 4, merchant)

            val again = perform(
                HttpMethod.Post,
                "/expense/candidates/approve",
                sessionId = "owner-session",
                body = json(listOf(mapOf("id" to candidate.id)))
            )
            assertEquals(HttpStatusCode.Conflict, again.response.status())
            assertEquals(1, expensesFor(sheet).size)
            assertEquals("Groceries" to 4, merchantRow("ramesh"))
        }
    }

    @Test
    fun `approve resets merchant hits when the category changes`() {
        addUser("owner-session", ownerIdentity)
        seedMerchantCategory("ramesh", "Groceries", hits = 3)
        val candidate = seedCandidate(merchantKey = "ramesh", category = "Groceries")

        withApp {
            val response = perform(
                HttpMethod.Post,
                "/expense/candidates/approve",
                sessionId = "owner-session",
                body = json(listOf(mapOf("id" to candidate.id, "category" to "Dining")))
            )
            assertEquals(HttpStatusCode.OK, response.response.status())
            assertEquals("Dining" to 1, merchantRow("ramesh"))
        }
    }

    @Test
    fun `refund stores a negative expense amount and requires a category`() {
        addUser("owner-session", ownerIdentity)
        val withoutCategory = seedCandidate(suggestion = "REFUND", category = null, amount = 120.0)
        val withCategory = seedCandidate(suggestion = "REFUND", category = "Groceries", amount = 120.0)

        withApp {
            val bad = perform(
                HttpMethod.Post,
                "/expense/candidates/approve",
                sessionId = "owner-session",
                body = json(listOf(mapOf("id" to withoutCategory.id)))
            )
            assertEquals(HttpStatusCode.BadRequest, bad.response.status())
            assertEquals(0, expensesFor(sheet).size)

            val ok = perform(
                HttpMethod.Post,
                "/expense/candidates/approve",
                sessionId = "owner-session",
                body = json(listOf(mapOf("id" to withCategory.id)))
            )
            assertEquals(HttpStatusCode.OK, ok.response.status())
            val expense = expensesFor(sheet).single()
            assertEquals(-120.0, expense.amount)
            assertEquals("Groceries", expense.category)
        }
    }

    @Test
    fun `approve twice against the same database inserts one expense`() {
        addUser("owner-session", ownerIdentity)
        val candidate = seedCandidate(category = "Groceries")

        withApp {
            val first = perform(
                HttpMethod.Post,
                "/expense/candidates/approve",
                sessionId = "owner-session",
                body = json(listOf(mapOf("id" to candidate.id)))
            )
            assertEquals(HttpStatusCode.OK, first.response.status())

            // A second reviewer can load the PENDING row before the first commit; the guarded
            // update must still reject the duplicate approval instead of hitting SQLITE_BUSY.
            val second = perform(
                HttpMethod.Post,
                "/expense/candidates/approve",
                sessionId = "owner-session",
                body = json(listOf(mapOf("id" to candidate.id)))
            )
            assertEquals(HttpStatusCode.Conflict, second.response.status())
            assertEquals(1, expensesFor(sheet).size)
            assertEquals("APPROVED", CandidateDao(db).findById(candidate.id!!)!!.status)
        }
    }

    @Test
    fun `approve with a blank final category gets 400`() {
        addUser("owner-session", ownerIdentity)
        val withBlankCategory = seedCandidate(category = "Groceries")
        val withoutCategory = seedCandidate(category = null)

        withApp {
            val blankOverride = perform(
                HttpMethod.Post,
                "/expense/candidates/approve",
                sessionId = "owner-session",
                body = json(listOf(mapOf("id" to withBlankCategory.id, "category" to "  ")))
            )
            assertEquals(HttpStatusCode.BadRequest, blankOverride.response.status())

            val nullCategory = perform(
                HttpMethod.Post,
                "/expense/candidates/approve",
                sessionId = "owner-session",
                body = json(listOf(mapOf("id" to withoutCategory.id)))
            )
            assertEquals(HttpStatusCode.BadRequest, nullCategory.response.status())
            assertEquals(0, expensesFor(sheet).size)
            assertEquals("PENDING", CandidateDao(db).findById(withBlankCategory.id!!)!!.status)
        }
    }

    @Test
    fun `approve is all or nothing and denies inaccessible sheets`() {
        addUser("owner-session", ownerIdentity)
        addUser("intruder-session", "intruder")
        val first = seedCandidate()
        val second = seedCandidate()

        withApp {
            val forbidden = perform(
                HttpMethod.Post,
                "/expense/candidates/approve",
                sessionId = "intruder-session",
                body = json(listOf(mapOf("id" to first.id)))
            )
            assertEquals(HttpStatusCode.Forbidden, forbidden.response.status())

            val notFound = perform(
                HttpMethod.Post,
                "/expense/candidates/approve",
                sessionId = "owner-session",
                body = json(listOf(mapOf("id" to first.id), mapOf("id" to 999999)))
            )
            assertEquals(HttpStatusCode.NotFound, notFound.response.status())
            assertEquals(0, expensesFor(sheet).size)
            assertEquals("PENDING", CandidateDao(db).findById(first.id!!)!!.status)
            assertEquals("PENDING", CandidateDao(db).findById(second.id!!)!!.status)
        }
    }

    @Test
    fun `ignore sets status and is all or nothing`() {
        addUser("owner-session", ownerIdentity)
        addUser("intruder-session", "intruder")
        val first = seedCandidate()
        val alreadyApproved = seedCandidate(status = "APPROVED")

        withApp {
            val conflict = perform(
                HttpMethod.Post,
                "/expense/candidates/ignore",
                sessionId = "owner-session",
                body = json(mapOf("ids" to listOf(first.id, alreadyApproved.id)))
            )
            assertEquals(HttpStatusCode.Conflict, conflict.response.status())
            assertEquals("PENDING", CandidateDao(db).findById(first.id!!)!!.status)

            val forbidden = perform(
                HttpMethod.Post,
                "/expense/candidates/ignore",
                sessionId = "intruder-session",
                body = json(mapOf("ids" to listOf(first.id)))
            )
            assertEquals(HttpStatusCode.Forbidden, forbidden.response.status())

            val ok = perform(
                HttpMethod.Post,
                "/expense/candidates/ignore",
                sessionId = "owner-session",
                body = json(mapOf("ids" to listOf(first.id)))
            )
            assertEquals(HttpStatusCode.OK, ok.response.status())
            assertEquals(IgnoredResponse(1), objectMapper.readValue<IgnoredResponse>(responseContent(ok)))
            val ignored = CandidateDao(db).findById(first.id!!)!!
            assertEquals("IGNORED", ignored.status)
            assertEquals(ownerIdentity, ignored.reviewedBy)
            assertNotNull(ignored.reviewedAt)
        }
    }

    @Test
    fun `filtered lists recent prefiltered and failed rows`() {
        addUser("owner-session", ownerIdentity)
        val recent = Instant.now().minusSeconds(3600)
        val old = Instant.now().minusSeconds(10 * 24 * 3600L)
        val filteredId = insertRawSms(status = "FILTERED", filterReason = "OTP", receivedAt = recent)
        insertRawSms(status = "NOT_TRANSACTION", filterReason = "NOT_TXN", receivedAt = recent)
        insertRawSms(status = "FAILED", filterReason = null, receivedAt = recent)
        insertRawSms(status = "PARSED", receivedAt = recent)
        insertRawSms(status = "FILTERED", filterReason = "OTP", receivedAt = old)

        withApp {
            val response = perform(
                HttpMethod.Get,
                "/expense/candidates/filtered?expenseSheetName=$sheet&days=7",
                sessionId = "owner-session"
            )
            assertEquals(HttpStatusCode.OK, response.response.status())
            val rows = objectMapper.readValue<List<RawSmsAudit>>(response.response.content!!)
            assertEquals(setOf("FILTERED", "NOT_TRANSACTION", "FAILED"), rows.map { it.status }.toSet())
            assertEquals(3, rows.size)
            assertTrue(rows.any { it.id == filteredId && it.filterReason == "OTP" })
        }
    }

    @Test
    fun `reprocess requeues eligible rows and skips candidates or ineligible status`() {
        addUser("owner-session", ownerIdentity)
        addUser("intruder-session", "intruder")
        val filteredId = insertRawSms(status = "FILTERED", filterReason = "OTP", lastError = "x")
        val failedId = insertRawSms(status = "FAILED", lastError = "boom")
        val parsedId = insertRawSms(status = "PARSED")
        val withCandidateId = insertRawSms(status = "NOT_TRANSACTION")
        CandidateDao(db).insert(candidateFor(withCandidateId))

        withApp {
            val forbidden = perform(
                HttpMethod.Post,
                "/expense/candidates/reprocess",
                sessionId = "intruder-session",
                body = json(mapOf("rawSmsIds" to listOf(filteredId)))
            )
            assertEquals(HttpStatusCode.Forbidden, forbidden.response.status())
            assertEquals("FILTERED", SmsDao(db).findById(filteredId)!!.status)

            val response = perform(
                HttpMethod.Post,
                "/expense/candidates/reprocess",
                sessionId = "owner-session",
                body = json(mapOf("rawSmsIds" to listOf(filteredId, failedId, parsedId, withCandidateId)))
            )
            assertEquals(HttpStatusCode.OK, response.response.status())
            assertEquals(ReprocessedResponse(2), objectMapper.readValue<ReprocessedResponse>(response.response.content!!))

            val requeuedFiltered = SmsDao(db).findById(filteredId)!!
            assertEquals("NEW", requeuedFiltered.status)
            assertEquals(0, requeuedFiltered.attempts)
            assertNull(requeuedFiltered.filterReason)
            assertNull(requeuedFiltered.lastError)
            assertEquals("NEW", SmsDao(db).findById(failedId)!!.status)
            assertEquals("PARSED", SmsDao(db).findById(parsedId)!!.status)
            assertEquals("NOT_TRANSACTION", SmsDao(db).findById(withCandidateId)!!.status)
        }
    }

    @Test
    fun `pending candidates do not appear in expense lists or summaries`() {
        addUser("owner-session", ownerIdentity)
        seedCandidate()
        val start = "2026-11-01T00:00:00Z"
        val end = "2026-12-01T00:00:00Z"

        withApp {
            val list = perform(
                HttpMethod.Get,
                "/expense?expenseSheetName=$sheet&startDate=$start&endDate=$end",
                sessionId = "owner-session"
            )
            assertEquals(HttpStatusCode.OK, list.response.status())
            assertEquals("[]", list.response.content)

            val summary = perform(
                HttpMethod.Get,
                "/expense/summary?expenseSheetName=$sheet",
                sessionId = "owner-session"
            )
            assertEquals(HttpStatusCode.OK, summary.response.status())
            assertEquals(
                0.0,
                objectMapper.readTree(summary.response.content!!).get("monthToDateSummary").get("total").asDouble()
            )
        }
    }

    private fun withApp(block: TestApplicationEngine.() -> Unit) {
        withTestApplication({ module(testing = true) }, block)
    }

    private fun TestApplicationEngine.perform(
        method: HttpMethod,
        path: String,
        sessionId: String?,
        body: String? = null
    ): TestApplicationCall {
        return handleRequest(method, path) {
            sessionId?.let {
                addHeader(Constants.USER_SESSION_HEADER, sessionSerializer.serialize(UserSession(it)))
            }
            body?.let {
                addHeader(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                setBody(it)
            }
        }
    }

    private fun addUser(sessionId: String, identity: String): User {
        val user = User(sessionId, "token-$sessionId", identity, identity, "")
        loggedInUsersCache[sessionId] = user
        return user
    }

    private fun seedCandidate(
        paidBy: String = "Sanket",
        suggestion: String = "ADD",
        amount: Double = 450.0,
        category: String? = "Groceries",
        merchantKey: String? = "ramesh",
        merchant: String? = "Ramesh Kumar",
        status: String = "PENDING",
        body: String = "Rs.450.00 debited from a/c XX1234 to VPA ramesh@okaxis."
    ): ExpenseCandidate {
        val rawSmsId = insertRawSms(status = "PARSED", body = body)
        val id = CandidateDao(db).insert(candidateFor(rawSmsId, paidBy, suggestion, amount, category, merchantKey, merchant, status))
        return CandidateDao(db).findById(id)!!
    }

    private fun candidateFor(
        rawSmsId: Long,
        paidBy: String = "Sanket",
        suggestion: String = "ADD",
        amount: Double = 450.0,
        category: String? = "Groceries",
        merchantKey: String? = "ramesh",
        merchant: String? = "Ramesh Kumar",
        status: String = "PENDING"
    ): ExpenseCandidate {
        return ExpenseCandidate(
            rawSmsId = rawSmsId,
            expenseSheetName = sheet,
            paidBy = paidBy,
            date = baseDate,
            amount = amount,
            direction = "DEBIT",
            merchant = merchant,
            merchantKey = merchantKey,
            description = "UPI payment to $merchant",
            category = category,
            instrument = "UPI",
            txnRef = null,
            confidence = 0.62,
            note = null,
            suggestion = suggestion,
            status = status,
            createdAt = baseDate
        )
    }

    private fun insertRawSms(
        status: String,
        body: String = "Rs.450.00 debited from a/c XX1234 to VPA ramesh@okaxis.",
        receivedAt: Instant = baseDate,
        filterReason: String? = null,
        lastError: String? = null
    ): Long {
        val dedupeKey = "dedupe-${dedupeCounter++}"
        SmsDao(db).insertRawSms(
            deviceId = "device-1",
            sender = "AX-HDFCBK-S",
            body = body,
            receivedAt = receivedAt,
            dedupeKey = dedupeKey,
            status = status,
            filterReason = filterReason
        )
        if (lastError != null) {
            execute("UPDATE raw_sms SET last_error = ? WHERE dedupe_key = ?", lastError, dedupeKey)
        }
        return scalarLong("SELECT id FROM raw_sms WHERE dedupe_key = ?", dedupeKey)
    }

    private fun seedMerchantCategory(key: String, category: String, hits: Int) {
        execute(
            """
            INSERT INTO merchant_categories (expense_sheet_name, merchant_key, category, hits, updated_at)
            VALUES (?, ?, ?, ?, ?)
            """.trimIndent(),
            sheet,
            key,
            category,
            hits,
            baseDate.toString()
        )
    }

    private fun merchantRow(key: String): Pair<String, Int>? {
        DriverManager.getConnection("jdbc:sqlite:${dbFile.path}").use { connection ->
            connection.prepareStatement(
                "SELECT category, hits FROM merchant_categories WHERE expense_sheet_name = ? AND merchant_key = ?"
            ).use { statement ->
                statement.setString(1, sheet)
                statement.setString(2, key)
                statement.executeQuery().use { rs ->
                    if (!rs.next()) return null
                    return rs.getString("category") to rs.getInt("hits")
                }
            }
        }
    }

    private fun expensesFor(sheetName: String): List<Expense> =
        db.fetchExpenses(
            sheetName,
            Instant.parse("2026-11-01T00:00:00Z"),
            Instant.parse("2026-12-01T00:00:00Z")
        )

    private fun json(value: Any): String = objectMapper.writeValueAsString(value)

    private fun responseContent(call: TestApplicationCall): String = call.response.content ?: ""

    private fun execute(sql: String, vararg args: Any) {
        DriverManager.getConnection("jdbc:sqlite:${dbFile.path}").use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, value ->
                    when (value) {
                        is Int -> statement.setInt(index + 1, value)
                        is Long -> statement.setLong(index + 1, value)
                        else -> statement.setString(index + 1, value.toString())
                    }
                }
                statement.executeUpdate()
            }
        }
    }

    private fun scalarLong(sql: String, vararg args: String): Long {
        DriverManager.getConnection("jdbc:sqlite:${dbFile.path}").use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, value -> statement.setString(index + 1, value) }
                statement.executeQuery().use { rs ->
                    rs.next()
                    return rs.getLong(1)
                }
            }
        }
    }

    private data class Request(val method: HttpMethod, val path: String, val body: String? = null)
}
