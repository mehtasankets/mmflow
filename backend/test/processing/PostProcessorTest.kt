package com.mehtasankets.mmflow.processing

import com.mehtasankets.mmflow.app.db
import com.mehtasankets.mmflow.dao.CandidateDao
import com.mehtasankets.mmflow.dao.Db
import com.mehtasankets.mmflow.dao.MerchantDao
import com.mehtasankets.mmflow.dao.SmsDao
import com.mehtasankets.mmflow.dao.migrate
import com.mehtasankets.mmflow.domain.ExpenseCandidate
import com.mehtasankets.mmflow.domain.ExpenseSheet
import com.mehtasankets.mmflow.tools.DeviceProvisioner
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Instant
import kotlin.test.*

class PostProcessorTest {
    private lateinit var tempDirectory: File
    private lateinit var dbFile: File
    private lateinit var candidateDao: CandidateDao
    private lateinit var smsDao: SmsDao
    private lateinit var postProcessor: PostProcessor
    private var dedupeCounter = 0

    private val owner = "owner"
    private val sheet = "Post Processing Sheet"
    private val base = Instant.parse("2026-11-28T05:11:00Z")

    @BeforeTest
    fun setUp() {
        tempDirectory = Files.createTempDirectory("mmflow-post-processor-test").toFile()
        dbFile = File(tempDirectory, "mmflow.db")
        db = Db(dbFile.path)
        migrate(dbFile.path)
        db.insertExpenseSheets(listOf(ExpenseSheet(owner, sheet, "post processing sheet")))
        DeviceProvisioner.create(db, "device-1", owner, "Sanket", sheet)
        DeviceProvisioner.create(db, "device-2", owner, "Spouse", sheet)
        candidateDao = CandidateDao(db)
        smsDao = SmsDao(db)
        postProcessor = PostProcessor(candidateDao, MerchantDao(db))
    }

    @AfterTest
    fun tearDown() {
        tempDirectory.deleteRecursively()
    }

    @Test
    fun `merchant memory overrides the model category only after two hits`() {
        seedMerchantCategory("swiggy", "Dining", hits = 2)

        val overridden = process(candidate(merchantKey = "swiggy", category = "Groceries"))
        assertEquals("Dining", overridden.category)
        assertEquals("ADD", overridden.suggestion)

        seedMerchantCategory("bigbasket", "Dining", hits = 1)
        val notTrusted = process(candidate(merchantKey = "bigbasket", category = "Groceries"))
        assertEquals("Groceries", notTrusted.category)
    }

    @Test
    fun `duplicate by transaction reference points at the earlier candidate`() {
        val earlier = seed(txnRef = "433211223344")

        val result = process(candidate(txnRef = "433211223344", amount = 999.0, date = base.plusSeconds(3600)))

        assertEquals("IGNORE_DUPLICATE", result.suggestion)
        assertEquals(earlier.id, result.relatedCandidateId)
        assertNull(result.counterpartId)
    }

    @Test
    fun `ignored candidates do not trigger duplicate detection`() {
        seed(txnRef = "433211223344", status = "IGNORED")

        val result = process(candidate(txnRef = "433211223344"))

        assertEquals("ADD", result.suggestion)
        assertNull(result.relatedCandidateId)
    }

    @Test
    fun `duplicate by amount direction and payer matches exactly at ten minutes`() {
        val earlier = seed(date = base.minusSeconds(10 * 60))

        val result = process(candidate())

        assertEquals("IGNORE_DUPLICATE", result.suggestion)
        assertEquals(earlier.id, result.relatedCandidateId)
    }

    @Test
    fun `duplicate by amount direction and payer does not match after ten minutes`() {
        seed(date = base.minusSeconds(10 * 60 + 1))

        val result = process(candidate())

        assertEquals("ADD", result.suggestion)
    }

    @Test
    fun `duplicate ignores a different payer or direction`() {
        seed(date = base.minusSeconds(60), paidBy = "Spouse")
        seed(date = base.minusSeconds(60), direction = "CREDIT")

        val result = process(candidate())

        assertEquals("ADD", result.suggestion)
    }

    @Test
    fun `duplicate takes precedence over a transfer counterpart`() {
        val duplicate = seed(date = base.minusSeconds(60), paidBy = "Sanket")
        seed(date = base.minusSeconds(60), direction = "CREDIT", deviceId = "device-2", paidBy = "Spouse")

        val result = process(candidate(paidBy = "Sanket"))

        assertEquals("IGNORE_DUPLICATE", result.suggestion)
        assertEquals(duplicate.id, result.relatedCandidateId)
    }

    @Test
    fun `a transfer with a shared upi ref is not treated as a duplicate`() {
        val counterpart = seed(
            direction = "CREDIT",
            txnRef = "433211223344",
            date = base.minusSeconds(60),
            deviceId = "device-2",
            paidBy = "Spouse"
        )

        val result = process(
            candidate(direction = "DEBIT", txnRef = "433211223344"),
            deviceId = "device-1"
        )

        assertEquals("IGNORE_TRANSFER", result.suggestion)
        assertEquals(counterpart.id, result.relatedCandidateId)
        assertEquals(counterpart.id, result.counterpartId)
    }

    @Test
    fun `credit does not pair with an approved or already paired debit`() {
        seed(direction = "DEBIT", date = base.minusSeconds(60), deviceId = "device-1", status = "APPROVED")
        val approvedResult = process(candidate(direction = "CREDIT", paidBy = "Spouse"), deviceId = "device-2")
        assertNull(approvedResult.counterpartId)
        assertNull(approvedResult.relatedCandidateId)

        seed(
            direction = "DEBIT",
            date = base.minusSeconds(60),
            deviceId = "device-1",
            relatedCandidateId = 999L
        )
        val pairedResult = process(candidate(direction = "CREDIT", paidBy = "Spouse"), deviceId = "device-2")
        assertNull(pairedResult.counterpartId)
        assertNull(pairedResult.relatedCandidateId)
    }

    @Test
    fun `transfer counterpart matches the thirty minute boundary and links both sides`() {
        val counterpart = seed(
            direction = "CREDIT",
            date = base.minusSeconds(30 * 60),
            deviceId = "device-2",
            paidBy = "Spouse"
        )

        val result = process(candidate(direction = "DEBIT"), deviceId = "device-1")

        assertEquals("IGNORE_TRANSFER", result.suggestion)
        assertEquals(counterpart.id, result.relatedCandidateId)
        assertEquals(counterpart.id, result.counterpartId)
    }

    @Test
    fun `transfer counterpart does not match after thirty minutes`() {
        seed(direction = "CREDIT", date = base.minusSeconds(30 * 60 + 1), deviceId = "device-2")

        val result = process(candidate(direction = "DEBIT"), deviceId = "device-1")

        assertEquals("ADD", result.suggestion)
        assertNull(result.counterpartId)
    }

    @Test
    fun `same device is not a transfer counterpart`() {
        seed(direction = "CREDIT", date = base.minusSeconds(60), deviceId = "device-1")

        val result = process(candidate(direction = "DEBIT"), deviceId = "device-1")

        assertEquals("ADD", result.suggestion)
    }

    @Test
    fun `credit card bill payment is ignored`() {
        val result = process(candidate(direction = "DEBIT"), kind = "CC_BILL_PAYMENT")

        assertEquals("IGNORE_CC_BILL", result.suggestion)
    }

    @Test
    fun `refund credits are marked as refunds`() {
        val result = process(candidate(direction = "CREDIT"), kind = "REFUND")

        assertEquals("REFUND", result.suggestion)
    }

    @Test
    fun `a debit refund is not marked as a refund`() {
        val result = process(candidate(direction = "DEBIT"), kind = "REFUND")

        assertEquals("ADD", result.suggestion)
    }

    @Test
    fun `refund takes precedence over a transfer counterpart`() {
        seed(direction = "DEBIT", date = base.minusSeconds(60), deviceId = "device-1", paidBy = "Sanket")

        val result = process(
            candidate(direction = "CREDIT", paidBy = "Spouse"),
            deviceId = "device-2",
            kind = "REFUND"
        )

        assertEquals("REFUND", result.suggestion)
        assertNull(result.counterpartId)
        assertNull(result.relatedCandidateId)
    }

    @Test
    fun `other credits are not expenses and get a note when missing`() {
        val result = process(candidate(direction = "CREDIT"))

        assertEquals("IGNORE_TRANSFER", result.suggestion)
        assertEquals("Incoming money, not an expense", result.note)
    }

    @Test
    fun `other credits keep the model note`() {
        val result = process(candidate(direction = "CREDIT", note = "Salary credit"))

        assertEquals("IGNORE_TRANSFER", result.suggestion)
        assertEquals("Salary credit", result.note)
    }

    @Test
    fun `a regular purchase is added`() {
        val result = process(candidate(direction = "DEBIT"))

        assertEquals("ADD", result.suggestion)
        assertNull(result.relatedCandidateId)
        assertNull(result.counterpartId)
    }

    private fun process(
        candidate: ExpenseCandidate,
        deviceId: String = "device-1",
        kind: String? = "PURCHASE"
    ): PostProcessResult {
        return db.withTransaction { connection ->
            postProcessor.process(connection, candidate, deviceId, kind)
        }
    }

    private fun candidate(
        direction: String = "DEBIT",
        amount: Double = 450.0,
        date: Instant = base,
        txnRef: String? = null,
        paidBy: String = "Sanket",
        merchantKey: String? = null,
        category: String? = "Groceries",
        note: String? = null
    ): ExpenseCandidate {
        return ExpenseCandidate(
            rawSmsId = 0,
            expenseSheetName = sheet,
            paidBy = paidBy,
            date = date,
            amount = amount,
            direction = direction,
            merchant = null,
            merchantKey = merchantKey,
            description = "SMS transaction",
            category = category,
            instrument = "UPI",
            txnRef = txnRef,
            confidence = 0.9,
            note = note,
            suggestion = "ADD",
            status = "PENDING",
            createdAt = base
        )
    }

    private fun seed(
        direction: String = "DEBIT",
        amount: Double = 450.0,
        date: Instant = base,
        txnRef: String? = null,
        paidBy: String = "Sanket",
        status: String = "PENDING",
        suggestion: String = "ADD",
        deviceId: String = "device-1",
        category: String? = "Groceries",
        relatedCandidateId: Long? = null
    ): ExpenseCandidate {
        val rawSmsId = insertRaw(deviceId)
        val id = candidateDao.insert(
            candidate(
                direction = direction,
                amount = amount,
                date = date,
                txnRef = txnRef,
                paidBy = paidBy,
                category = category
            ).copy(
                rawSmsId = rawSmsId,
                status = status,
                suggestion = suggestion,
                relatedCandidateId = relatedCandidateId
            )
        )
        return candidateDao.findById(id)!!
    }

    private fun insertRaw(deviceId: String): Long {
        val dedupeKey = "post-dedupe-${dedupeCounter++}"
        smsDao.insertRawSms(
            deviceId = deviceId,
            sender = "AX-HDFCBK-S",
            body = "Rs.450.00 debited from a/c XX1234.",
            receivedAt = base,
            dedupeKey = dedupeKey,
            status = "PARSED"
        )
        return smsDao.findAll().last { it.dedupeKey == dedupeKey }.id
    }

    private fun seedMerchantCategory(key: String, category: String, hits: Int) {
        DriverManager.getConnection("jdbc:sqlite:${dbFile.path}").use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO merchant_categories (expense_sheet_name, merchant_key, category, hits, updated_at)
                VALUES (?, ?, ?, ?, ?)
                """.trimIndent()
            ).use { statement ->
                statement.setString(1, sheet)
                statement.setString(2, key)
                statement.setString(3, category)
                statement.setInt(4, hits)
                statement.setString(5, base.toString())
                statement.executeUpdate()
            }
        }
    }
}
