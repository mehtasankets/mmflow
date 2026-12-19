package com.mehtasankets.mmflow.processing

import com.mehtasankets.mmflow.app.db
import com.mehtasankets.mmflow.dao.CandidateDao
import com.mehtasankets.mmflow.dao.Db
import com.mehtasankets.mmflow.dao.DeviceDao
import com.mehtasankets.mmflow.dao.MerchantDao
import com.mehtasankets.mmflow.dao.SmsDao
import com.mehtasankets.mmflow.dao.migrate
import com.mehtasankets.mmflow.domain.Expense
import com.mehtasankets.mmflow.domain.ExpenseSheet
import com.mehtasankets.mmflow.llm.Extraction
import com.mehtasankets.mmflow.llm.ExtractionInput
import com.mehtasankets.mmflow.llm.LlmClient
import com.mehtasankets.mmflow.llm.LlmException
import com.mehtasankets.mmflow.tools.DeviceProvisioner
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Instant
import kotlin.test.*

class SmsProcessorTest {
    private lateinit var tempDirectory: File
    private lateinit var dbFile: File
    private lateinit var smsDao: SmsDao
    private lateinit var candidateDao: CandidateDao
    private var nextDedupe = 0

    private val owner = "103061349669344984576"
    private val sheet = "Processing Sheet"
    private val receivedAt = Instant.parse("2026-11-28T05:11:00Z")

    @BeforeTest
    fun setUp() {
        tempDirectory = Files.createTempDirectory("mmflow-processor-test").toFile()
        dbFile = File(tempDirectory, "mmflow.db")
        db = Db(dbFile.path)
        migrate(dbFile.path)
        db.insertExpenseSheets(listOf(ExpenseSheet(owner, sheet, "processor sheet")))
        db.insertExpenses(
            listOf(Expense(sheet, 0, receivedAt, "seed", "Groceries", "Sanket", 10.0))
        )
        DeviceProvisioner.create(db, "device-1", owner, "Sanket", sheet)
        DriverManager.getConnection("jdbc:sqlite:${dbFile.path}").use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO merchant_categories (expense_sheet_name, merchant_key, category, hits, updated_at)
                VALUES (?, ?, ?, ?, ?)
                """.trimIndent()
            ).use { statement ->
                statement.setString(1, sheet)
                statement.setString(2, "swiggy")
                statement.setString(3, "Groceries")
                statement.setInt(4, 3)
                statement.setString(5, receivedAt.toString())
                statement.executeUpdate()
            }
        }
        smsDao = SmsDao(db)
        candidateDao = CandidateDao(db)
    }

    @AfterTest
    fun tearDown() {
        tempDirectory.deleteRecursively()
    }

    @Test
    fun `creates an ADD candidate and marks the raw sms parsed`() {
        val body = "Rs.450.00 debited from a/c XX1234 at SWIGGY. Avl Bal Rs.5000.00."
        val rawSms = insertRaw(body)
        val fake = FakeLlmClient {
            transaction(
                merchant = "Swiggy Payments Pvt Ltd",
                description = "Swiggy order",
                category = "Groceries"
            )
        }

        val processed = runBlocking { processor(fake).runOnce() }

        assertEquals(1, processed)
        val candidate = candidateDao.findAll().single()
        assertEquals(rawSms.id, candidate.rawSmsId)
        assertEquals(sheet, candidate.expenseSheetName)
        assertEquals("Sanket", candidate.paidBy)
        assertEquals(450.0, candidate.amount)
        assertEquals("DEBIT", candidate.direction)
        assertEquals("swiggy", candidate.merchantKey)
        assertEquals("Swiggy order", candidate.description)
        assertEquals("Groceries", candidate.category)
        assertEquals("ADD", candidate.suggestion)
        assertEquals("PENDING", candidate.status)
        assertEquals(receivedAt, candidate.date)
        assertEquals("PARSED", smsDao.findById(rawSms.id)!!.status)
        assertEquals(body, smsDao.findById(rawSms.id)!!.body)

        val input = fake.inputs.single()
        assertTrue(input.redactedBody.contains("Rs.450.00"))
        assertFalse(input.redactedBody.contains("5000"))
        assertEquals(listOf("Groceries"), input.categories)
        assertEquals(listOf("swiggy" to "Groceries"), input.knownMerchants)
    }

    @Test
    fun `description falls back to merchant and then to a default`() {
        val first = insertRaw("Rs.100.00 debited from a/c XX1234 at RAMESH.")
        val second = insertRaw("Rs.200.00 debited from a/c XX1234.")
        val fake = FakeLlmClient { input ->
            if (input.redactedBody.contains("RAMESH")) {
                transaction(merchant = "Ramesh", description = null)
            } else {
                transaction(merchant = null, description = null)
            }
        }

        runBlocking { processor(fake).runOnce() }

        val candidates = candidateDao.findAll()
        assertEquals(2, candidates.size)
        assertEquals("Ramesh", candidates.first { it.rawSmsId == first.id }.description)
        assertEquals("SMS transaction", candidates.first { it.rawSmsId == second.id }.description)
    }

    @Test
    fun `a non-transaction sets NOT_TRANSACTION and creates no candidate`() {
        val rawSms = insertRaw("Your available balance is Rs.5000.00.")
        val fake = FakeLlmClient {
            Extraction(
                isTransaction = false,
                direction = null,
                amount = null,
                date = null,
                merchant = null,
                description = null,
                category = null,
                instrument = null,
                txnRef = null,
                kind = null,
                confidence = 0.9,
                note = null
            )
        }

        runBlocking { processor(fake).runOnce() }

        assertEquals("NOT_TRANSACTION", smsDao.findById(rawSms.id)!!.status)
        assertTrue(candidateDao.findAll().isEmpty())
    }

    @Test
    fun `a failing row is retried and marked FAILED after three attempts`() {
        val rawSms = insertRaw("Rs.450.00 debited from a/c XX1234 at SWIGGY.")
        val fake = FakeLlmClient { throw LlmException("upstream error") }

        repeat(3) { runBlocking { processor(fake).runOnce() } }

        val failed = smsDao.findById(rawSms.id)!!
        assertEquals(3, failed.attempts)
        assertEquals("FAILED", failed.status)
        assertEquals("upstream error", failed.lastError)
        assertFalse(failed.lastError!!.contains("SWIGGY"))
        assertTrue(candidateDao.findAll().isEmpty())
    }

    @Test
    fun `a provider error leaves rows new without charging attempts`() {
        val rawSms = insertRaw("Rs.450.00 debited from a/c XX1234 at SWIGGY.")
        val fake = FakeLlmClient { throw com.mehtasankets.mmflow.llm.LlmProviderException("503") }

        assertFailsWith<com.mehtasankets.mmflow.llm.LlmProviderException> {
            runBlocking { processor(fake).runOnce() }
        }

        val row = smsDao.findById(rawSms.id)!!
        assertEquals("NEW", row.status)
        assertEquals(0, row.attempts)
        assertNull(row.lastError)
        assertTrue(candidateDao.findAll().isEmpty())
    }

    @Test
    fun `cancellation leaves the row new without charging attempts`() {
        val rawSms = insertRaw("Rs.450.00 debited from a/c XX1234 at SWIGGY.")
        val fake = FakeLlmClient { throw java.util.concurrent.CancellationException("stop") }

        assertFailsWith<java.util.concurrent.CancellationException> {
            runBlocking { processor(fake).runOnce() }
        }

        val row = smsDao.findById(rawSms.id)!!
        assertEquals("NEW", row.status)
        assertEquals(0, row.attempts)
        assertNull(row.lastError)
        assertTrue(candidateDao.findAll().isEmpty())
    }

    @Test
    fun `a transaction without a direction is recorded as a failure`() {
        val rawSms = insertRaw("Rs.450.00 debited from a/c XX1234 at SWIGGY.")
        val fake = FakeLlmClient { transaction().copy(direction = null) }

        runBlocking { processor(fake).runOnce() }

        val failed = smsDao.findById(rawSms.id)!!
        assertEquals(1, failed.attempts)
        assertEquals("NEW", failed.status)
        assertEquals("Transaction has no direction", failed.lastError)
        assertTrue(candidateDao.findAll().isEmpty())
    }

    @Test
    fun `a repeated transaction is suggested as a duplicate`() {
        insertRaw("Rs.450.00 debited from a/c XX1234 at SWIGGY.")
        insertRaw("Rs.450.00 debited from a/c XX1234 at SWIGGY.")
        val fake = FakeLlmClient { transaction() }

        runBlocking { processor(fake).runOnce() }

        val candidates = candidateDao.findAll().sortedBy { it.id }
        assertEquals(2, candidates.size)
        assertEquals("ADD", candidates[0].suggestion)
        assertEquals("IGNORE_DUPLICATE", candidates[1].suggestion)
        assertEquals(candidates[0].id, candidates[1].relatedCandidateId)
    }

    @Test
    fun `a transfer between devices is marked on both candidates`() {
        insertRaw("Rs.450.00 debited from a/c XX1234 to VPA ramesh@okaxis.")
        DeviceProvisioner.create(db, "device-2", owner, "Spouse", sheet)
        insertRaw("Rs.450.00 credited to a/c XX9876 from VPA ramesh@okaxis.", deviceId = "device-2")

        val fake = FakeLlmClient { input ->
            if (input.paidBy == "Sanket") {
                transaction(merchant = "Ramesh", txnRef = null).copy(direction = "DEBIT")
            } else {
                transaction(merchant = "Ramesh", txnRef = null).copy(direction = "CREDIT")
            }
        }

        runBlocking { processor(fake).runOnce() }

        val candidates = candidateDao.findAll().associateBy { it.paidBy }
        val debit = candidates.getValue("Sanket")
        val credit = candidates.getValue("Spouse")
        assertEquals("IGNORE_TRANSFER", debit.suggestion)
        assertEquals("IGNORE_TRANSFER", credit.suggestion)
        assertEquals(credit.id, debit.relatedCandidateId)
        assertEquals(debit.id, credit.relatedCandidateId)
    }

    @Test
    fun `a credit that arrives before its debit is linked on both candidates`() {
        DeviceProvisioner.create(db, "device-2", owner, "Spouse", sheet)
        insertRaw("Rs.450.00 credited to a/c XX9876 from VPA ramesh@okaxis.", deviceId = "device-2")
        insertRaw("Rs.450.00 debited from a/c XX1234 to VPA ramesh@okaxis.")

        val fake = FakeLlmClient { input ->
            if (input.paidBy == "Sanket") {
                transaction(merchant = "Ramesh", txnRef = null).copy(direction = "DEBIT")
            } else {
                transaction(merchant = "Ramesh", txnRef = null).copy(direction = "CREDIT")
            }
        }

        runBlocking { processor(fake).runOnce() }

        val candidates = candidateDao.findAll().associateBy { it.paidBy }
        val debit = candidates.getValue("Sanket")
        val credit = candidates.getValue("Spouse")
        assertEquals("IGNORE_TRANSFER", debit.suggestion)
        assertEquals("IGNORE_TRANSFER", credit.suggestion)
        assertEquals(credit.id, debit.relatedCandidateId)
        assertEquals(debit.id, credit.relatedCandidateId)
    }

    @Test
    fun `a transfer with a shared upi ref is marked on both candidates`() {
        insertRaw("Rs.450.00 debited from a/c XX1234 to VPA ramesh@okaxis.")
        DeviceProvisioner.create(db, "device-2", owner, "Spouse", sheet)
        insertRaw("Rs.450.00 credited to a/c XX9876 from VPA ramesh@okaxis.", deviceId = "device-2")

        val fake = FakeLlmClient { input ->
            if (input.paidBy == "Sanket") {
                transaction(merchant = "Ramesh").copy(direction = "DEBIT", txnRef = "433211223344")
            } else {
                transaction(merchant = "Ramesh").copy(direction = "CREDIT", txnRef = "433211223344")
            }
        }

        runBlocking { processor(fake).runOnce() }

        val candidates = candidateDao.findAll().associateBy { it.paidBy }
        val debit = candidates.getValue("Sanket")
        val credit = candidates.getValue("Spouse")
        assertEquals("IGNORE_TRANSFER", debit.suggestion)
        assertEquals("IGNORE_TRANSFER", credit.suggestion)
        assertNotEquals("IGNORE_DUPLICATE", debit.suggestion)
        assertNotEquals("IGNORE_DUPLICATE", credit.suggestion)
        assertEquals(credit.id, debit.relatedCandidateId)
        assertEquals(debit.id, credit.relatedCandidateId)
    }

    @Test
    fun `only twenty rows are processed per run`() {
        repeat(21) { index ->
            insertRaw("Rs.${100 + index}.00 debited from a/c XX1234.")
        }
        val fake = FakeLlmClient { transaction() }

        val processed = runBlocking { processor(fake).runOnce() }

        assertEquals(20, processed)
        assertEquals(20, candidateDao.findAll().size)
        assertEquals(1, smsDao.findNewForProcessing().size)
    }

    @Test
    fun `filtered salary rows are never sent to the llm`() {
        nextDedupe++
        smsDao.insertRawSms(
            deviceId = "device-1",
            sender = "AX-KOTAKB-S",
            body = "Rs.12500.00 credited to your Account XX0000 via NEFT from beneficiary " +
                "SAMPLE TECHNOLOGIES P L - SALARY TRANSIT. UTR Ref. TESTN00000000101",
            receivedAt = receivedAt,
            dedupeKey = "dedupe-$nextDedupe",
            status = "FILTERED",
            filterReason = "salary"
        )
        val fake = FakeLlmClient { error("filtered salary rows must not reach the LLM") }

        val processed = runBlocking { processor(fake).runOnce() }

        assertEquals(0, processed)
        assertTrue(fake.inputs.isEmpty())
        assertTrue(candidateDao.findAll().isEmpty())
    }

    private fun insertRaw(body: String, deviceId: String = "device-1"): com.mehtasankets.mmflow.domain.RawSms {
        nextDedupe++
        smsDao.insertRawSms(
            deviceId = deviceId,
            sender = "AX-HDFCBK-S",
            body = body,
            receivedAt = receivedAt,
            dedupeKey = "dedupe-$nextDedupe",
            status = "NEW"
        )
        return smsDao.findAll().last()
    }

    private fun processor(fake: LlmClient): SmsProcessor {
        return SmsProcessor(
            smsDao,
            DeviceDao(db),
            candidateDao,
            MerchantDao(db),
            fake,
            db,
            clock = { Instant.parse("2026-11-28T06:00:00Z") }
        )
    }

    private fun transaction(
        merchant: String? = "Swiggy",
        description: String? = "Swiggy order",
        category: String? = "Groceries",
        txnRef: String? = "433211223344"
    ): Extraction {
        return Extraction(
            isTransaction = true,
            direction = "DEBIT",
            amount = 450.0,
            date = "2026-11-28",
            merchant = merchant,
            description = description,
            category = category,
            instrument = "UPI",
            txnRef = txnRef,
            kind = "PURCHASE",
            confidence = 0.9,
            note = null
        )
    }

    private class FakeLlmClient(
        private val block: (ExtractionInput) -> Extraction
    ) : LlmClient {
        val inputs = mutableListOf<ExtractionInput>()

        override suspend fun extract(input: ExtractionInput): Extraction {
            inputs.add(input)
            return block(input)
        }
    }
}
