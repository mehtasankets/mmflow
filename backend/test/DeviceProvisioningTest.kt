package com.mehtasankets.mmflow

import com.mehtasankets.mmflow.app.db
import com.mehtasankets.mmflow.dao.Db
import com.mehtasankets.mmflow.dao.DeviceDao
import com.mehtasankets.mmflow.dao.migrate
import com.mehtasankets.mmflow.domain.ExpenseSheet
import com.mehtasankets.mmflow.ingest.DeviceAuth
import com.mehtasankets.mmflow.ingest.sha256Hex
import com.mehtasankets.mmflow.tools.DeviceProvisioner
import java.io.File
import java.nio.file.Files
import kotlin.test.*

class DeviceProvisioningTest {
    private lateinit var tempDirectory: File
    private lateinit var dbFile: File

    @BeforeTest
    fun setUp() {
        tempDirectory = Files.createTempDirectory("mmflow-provision-test").toFile()
        dbFile = File(tempDirectory, "mmflow.db")
        db = Db(dbFile.path)
        migrate(dbFile.path)
        db.insertExpenseSheets(
            listOf(
                ExpenseSheet("103061349669344984576", "Shared Sheet", "shared sheet", mutableListOf("friend"))
            )
        )
    }

    @AfterTest
    fun tearDown() {
        tempDirectory.deleteRecursively()
    }

    @Test
    fun `create stores only a token hash and prints a token that authenticates`() {
        val provisioned = DeviceProvisioner.create(
            db,
            "sanket-iphone",
            "103061349669344984576",
            "Sanket",
            "Monthly Expenses"
        )

        val stored = DeviceDao(db).findById("sanket-iphone")!!
        assertNotEquals(provisioned.token, stored.tokenHash)
        assertEquals(sha256Hex(provisioned.token), stored.tokenHash)
        assertEquals("103061349669344984576", stored.userIdentity)
        assertEquals("Sanket", stored.paidBy)
        assertEquals("Monthly Expenses", stored.expenseSheetName)
        assertTrue(stored.enabled)

        val device = DeviceAuth(DeviceDao(db)).authenticateHeader("Bearer ${provisioned.token}")
        assertEquals("sanket-iphone", device?.id)
    }

    @Test
    fun `create works for a shared sheet`() {
        val provisioned = DeviceProvisioner.create(
            db,
            "spouse-android",
            "friend",
            "Spouse",
            "Shared Sheet"
        )

        assertEquals(
            "spouse-android",
            DeviceAuth(DeviceDao(db)).authenticateHeader("Bearer ${provisioned.token}")?.id
        )
    }

    @Test
    fun `create rejects a missing or inaccessible sheet`() {
        assertFailsWith<IllegalArgumentException> {
            DeviceProvisioner.create(db, "missing-sheet", "103061349669344984576", "Sanket", "No Such Sheet")
        }
        assertFailsWith<IllegalArgumentException> {
            DeviceProvisioner.create(db, "stranger", "stranger", "Stranger", "Monthly Expenses")
        }
        assertNull(DeviceDao(db).findById("missing-sheet"))
        assertNull(DeviceDao(db).findById("stranger"))
    }

    @Test
    fun `create rejects a duplicate device id`() {
        DeviceProvisioner.create(db, "sanket-iphone", "103061349669344984576", "Sanket", "Monthly Expenses")

        assertFailsWith<IllegalStateException> {
            DeviceProvisioner.create(db, "sanket-iphone", "103061349669344984576", "Sanket", "Monthly Expenses")
        }
    }

    @Test
    fun `rotate invalidates the old token and enables the new one`() {
        val first = DeviceProvisioner.create(db, "sanket-iphone", "103061349669344984576", "Sanket", "Monthly Expenses")
        val rotated = DeviceProvisioner.rotate(db, "sanket-iphone")

        assertNotEquals(first.token, rotated.token)
        assertNull(DeviceAuth(DeviceDao(db)).authenticateHeader("Bearer ${first.token}"))
        assertEquals(
            "sanket-iphone",
            DeviceAuth(DeviceDao(db)).authenticateHeader("Bearer ${rotated.token}")?.id
        )
    }

    @Test
    fun `disable stops authentication`() {
        val provisioned = DeviceProvisioner.create(db, "sanket-iphone", "103061349669344984576", "Sanket", "Monthly Expenses")

        assertTrue(DeviceProvisioner.disable(db, "sanket-iphone"))
        assertFalse(DeviceDao(db).findById("sanket-iphone")!!.enabled)
        assertNull(DeviceAuth(DeviceDao(db)).authenticateHeader("Bearer ${provisioned.token}"))
    }
}
