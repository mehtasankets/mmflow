package com.mehtasankets.mmflow

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.readValue
import com.mehtasankets.mmflow.app.db
import com.mehtasankets.mmflow.app.loggedInUsersCache
import com.mehtasankets.mmflow.app.module
import com.mehtasankets.mmflow.dao.Db
import com.mehtasankets.mmflow.dao.migrate
import com.mehtasankets.mmflow.domain.Expense
import com.mehtasankets.mmflow.domain.ExpenseSheet
import com.mehtasankets.mmflow.domain.User
import com.mehtasankets.mmflow.domain.UserSession
import com.mehtasankets.mmflow.util.Constants
import io.ktor.http.*
import io.ktor.server.testing.*
import io.ktor.sessions.defaultSessionSerializer
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Instant
import kotlin.test.*

class RouteFixesTest {
    private val objectMapper = ObjectMapper().findAndRegisterModules()
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
    private val sessionSerializer = defaultSessionSerializer<UserSession>()

    private lateinit var tempDirectory: File
    private lateinit var dbFile: File
    private var previousMode: String? = null

    @BeforeTest
    fun setUp() {
        previousMode = System.getProperty("app.mode")
        System.setProperty("app.mode", "prod")
        tempDirectory = Files.createTempDirectory("mmflow-route-test").toFile()
        dbFile = File(tempDirectory, "mmflow.db")
        db = Db(dbFile.path)
        migrate(dbFile.path)
        loggedInUsersCache.clear()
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
    fun `issue 1 unauthenticated post expense does not insert`() {
        addUser("owner-session", "owner")
        db.insertExpenseSheets(listOf(ExpenseSheet("owner", "Sheet", "description")))
        val body = json(listOf(expense("Sheet")))

        withApp {
            val response = perform(HttpMethod.Post, "/expense", sessionId = null, body = body)

            assertEquals(HttpStatusCode.Unauthorized, response.response.status())
            assertEquals(0, countRows("expenses"))
        }
    }

    @Test
    fun `issue 2 random session is rejected on every expense route`() {
        addUser("owner-session", "owner")
        db.insertExpenseSheets(listOf(ExpenseSheet("owner", "Sheet", "description")))
        val sheetCountBefore = countRows("expense_sheets")

        val calls = listOf(
            Request(HttpMethod.Get, "/expense/expenseSheet"),
            Request(HttpMethod.Get, "/expense?expenseSheetName=Sheet"),
            Request(HttpMethod.Get, "/expense/summary?expenseSheetName=Sheet"),
            Request(HttpMethod.Post, "/expense", json(listOf(expense("Sheet")))),
            Request(HttpMethod.Put, "/expense", json(listOf(expense("Sheet", id = 1)))),
            Request(HttpMethod.Delete, "/expense", json(mapOf("expenseSheetName" to "Sheet", "expenseIds" to listOf(1)))),
            Request(HttpMethod.Post, "/expense/expenseSheet", json(listOf(ExpenseSheet(name = "New Sheet")))),
            Request(HttpMethod.Put, "/expense/expenseSheet/share", json(listOf("Sheet" to "someone"))),
            Request(HttpMethod.Delete, "/expense/expenseSheet", json(listOf("Sheet")))
        )

        withApp {
            calls.forEach { request ->
                val response = perform(
                    request.method,
                    request.path,
                    sessionId = "made-up-session",
                    body = request.body
                )
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    response.response.status(),
                    "${request.method} ${request.path} should reject an unknown session"
                )
            }

            val rawHeaderResponse = handleRequest(
                HttpMethod.Get,
                "/expense?expenseSheetName=Sheet"
            ) {
                addHeader(Constants.USER_SESSION_HEADER, "totally-made-up")
            }
            assertEquals(HttpStatusCode.Unauthorized, rawHeaderResponse.response.status())

            assertEquals(0, countRows("expenses"))
            assertEquals(sheetCountBefore, countRows("expense_sheets"))
        }
    }

    @Test
    fun `issue 3 login path in query string does not bypass auth`() {
        withApp {
            val response = perform(
                HttpMethod.Get,
                "/expense?expenseSheetName=X&foo=/login",
                sessionId = null
            )

            assertEquals(HttpStatusCode.Unauthorized, response.response.status())
        }
    }

    @Test
    fun `issue 4 stale session gets 401 instead of 500`() {
        withApp {
            val response = perform(
                HttpMethod.Get,
                "/expense?expenseSheetName=Sheet",
                sessionId = "session-that-is-not-in-the-cache"
            )

            assertEquals(HttpStatusCode.Unauthorized, response.response.status())
            assertNotEquals(HttpStatusCode.InternalServerError, response.response.status())
        }
    }

    @Test
    fun `issue 5 user cannot read or change another users sheet`() {
        addUser("owner-session", "owner")
        addUser("intruder-session", "intruder")
        db.insertExpenseSheets(listOf(ExpenseSheet("owner", "OwnerSheet", "description")))
        db.insertExpenses(listOf(expense("OwnerSheet", description = "original")))
        val sheetCountBefore = countRows("expense_sheets")

        withApp {
            val getResponse = perform(
                HttpMethod.Get,
                "/expense?expenseSheetName=OwnerSheet",
                sessionId = "intruder-session"
            )
            assertEquals(HttpStatusCode.Forbidden, getResponse.response.status())

            val summaryResponse = perform(
                HttpMethod.Get,
                "/expense/summary?expenseSheetName=OwnerSheet",
                sessionId = "intruder-session"
            )
            assertEquals(HttpStatusCode.Forbidden, summaryResponse.response.status())

            val postResponse = perform(
                HttpMethod.Post,
                "/expense",
                sessionId = "intruder-session",
                body = json(listOf(expense("OwnerSheet", description = "inserted")))
            )
            assertEquals(HttpStatusCode.Forbidden, postResponse.response.status())
            assertEquals(1, countRows("expenses"))

            val existing = db.fetchExpenses(
                "OwnerSheet",
                Instant.parse("2024-01-01T00:00:00Z"),
                Instant.parse("2024-02-01T00:00:00Z")
            ).single()
            val putResponse = perform(
                HttpMethod.Put,
                "/expense",
                sessionId = "intruder-session",
                body = json(listOf(existing.copy(description = "updated", amount = 999.0)))
            )
            assertEquals(HttpStatusCode.Forbidden, putResponse.response.status())
            assertEquals(
                "original",
                db.fetchExpenses(
                    "OwnerSheet",
                    Instant.parse("2024-01-01T00:00:00Z"),
                    Instant.parse("2024-02-01T00:00:00Z")
                ).single().description
            )

            val deleteResponse = perform(
                HttpMethod.Delete,
                "/expense",
                sessionId = "intruder-session",
                body = json(mapOf("expenseSheetName" to "OwnerSheet", "expenseIds" to listOf(existing.id)))
            )
            assertEquals(HttpStatusCode.Forbidden, deleteResponse.response.status())
            assertEquals(1, countRows("expenses"))

            val shareResponse = perform(
                HttpMethod.Put,
                "/expense/expenseSheet/share",
                sessionId = "intruder-session",
                body = json(listOf("OwnerSheet" to "intruder"))
            )
            assertEquals(HttpStatusCode.Forbidden, shareResponse.response.status())
            assertNull(sharedWith("OwnerSheet"))

            val deleteSheetResponse = perform(
                HttpMethod.Delete,
                "/expense/expenseSheet",
                sessionId = "intruder-session",
                body = json(listOf("OwnerSheet"))
            )
            assertEquals(HttpStatusCode.Forbidden, deleteSheetResponse.response.status())
            assertEquals(sheetCountBefore, countRows("expense_sheets"))
        }
    }

    @Test
    fun `issue 6 sheet names with quotes can be created listed and deleted`() {
        addUser("owner-session", "owner")
        val sheet = ExpenseSheet(name = "O'Brien's sheet", description = "quoted name")

        withApp {
            val createResponse = perform(
                HttpMethod.Post,
                "/expense/expenseSheet",
                sessionId = "owner-session",
                body = json(listOf(sheet))
            )
            assertEquals(HttpStatusCode.OK, createResponse.response.status())
            assertEquals("1", createResponse.response.content)

            val listResponse = perform(
                HttpMethod.Get,
                "/expense/expenseSheet",
                sessionId = "owner-session"
            )
            val listed = objectMapper.readValue<List<ExpenseSheet>>(listResponse.response.content!!)
            assertTrue(listed.any { it.name == "O'Brien's sheet" })

            val deleteResponse = perform(
                HttpMethod.Delete,
                "/expense/expenseSheet",
                sessionId = "owner-session",
                body = json(listOf("O'Brien's sheet"))
            )
            assertEquals("1", deleteResponse.response.content)

            val afterDelete = perform(
                HttpMethod.Get,
                "/expense/expenseSheet",
                sessionId = "owner-session"
            )
            val remaining = objectMapper.readValue<List<ExpenseSheet>>(afterDelete.response.content!!)
            assertFalse(remaining.any { it.name == "O'Brien's sheet" })
        }
    }

    @Test
    fun `issue 7 batch insert and update write every row`() {
        addUser("owner-session", "owner")
        db.insertExpenseSheets(listOf(ExpenseSheet("owner", "Sheet", "description")))

        withApp {
            val insertResponse = perform(
                HttpMethod.Post,
                "/expense",
                sessionId = "owner-session",
                body = json(
                    listOf(
                        expense("Sheet", description = "one", amount = 1.0),
                        expense("Sheet", description = "two", amount = 2.0),
                        expense("Sheet", description = "three", amount = 3.0)
                    )
                )
            )
            assertEquals("3", insertResponse.response.content)
            assertEquals(3, countRows("expenses"))

            val inserted = expensesFor("Sheet")
            val updateResponse = perform(
                HttpMethod.Put,
                "/expense",
                sessionId = "owner-session",
                body = json(
                    listOf(
                        inserted[0].copy(description = "updated one", amount = 11.0),
                        inserted[1].copy(description = "updated two", amount = 22.0)
                    )
                )
            )
            assertEquals("2", updateResponse.response.content)

            val updated = expensesFor("Sheet").associateBy { it.id }
            assertEquals("updated one", updated.getValue(inserted[0].id).description)
            assertEquals(11.0, updated.getValue(inserted[0].id).amount)
            assertEquals("updated two", updated.getValue(inserted[1].id).description)
            assertEquals(22.0, updated.getValue(inserted[1].id).amount)
            assertEquals("three", updated.getValue(inserted[2].id).description)
        }
    }

    @Test
    fun `issues 8 and 9 sharing stores all identities and lists the sheet for each user`() {
        addUser("owner-session", "owner")
        addUser("friend-a-session", "friend-a")
        addUser("friend-b-session", "friend-b")
        addUser("stranger-session", "stranger")
        db.insertExpenseSheets(listOf(ExpenseSheet("owner", "SharedSheet", "description")))

        withApp {
            val shareResponse = perform(
                HttpMethod.Put,
                "/expense/expenseSheet/share",
                sessionId = "owner-session",
                body = json(listOf("SharedSheet" to "friend-a", "SharedSheet" to "friend-b"))
            )
            assertEquals(HttpStatusCode.OK, shareResponse.response.status())
            assertEquals("friend-a###friend-b", sharedWith("SharedSheet"))

            listOf("friend-a-session", "friend-b-session").forEach { sessionId ->
                val response = perform(
                    HttpMethod.Get,
                    "/expense/expenseSheet",
                    sessionId = sessionId
                )
                val sheets = objectMapper.readValue<List<ExpenseSheet>>(response.response.content!!)
                assertTrue(sheets.any { it.name == "SharedSheet" }, "$sessionId should see the shared sheet")
            }

            val strangerResponse = perform(
                HttpMethod.Get,
                "/expense/expenseSheet",
                sessionId = "stranger-session"
            )
            val strangerSheets = objectMapper.readValue<List<ExpenseSheet>>(strangerResponse.response.content!!)
            assertFalse(strangerSheets.any { it.name == "SharedSheet" })
        }
    }

    @Test
    fun `issue 8 empty shared list is stored as null`() {
        addUser("owner-session", "owner")

        withApp {
            val createResponse = perform(
                HttpMethod.Post,
                "/expense/expenseSheet",
                sessionId = "owner-session",
                body = json(listOf(ExpenseSheet(name = "PrivateSheet", description = "description")))
            )
            assertEquals("1", createResponse.response.content)
            assertNull(sharedWith("PrivateSheet"))
        }
    }

    @Test
    fun `issue 12 cors rejects unknown origin and accepts the app origin`() {
        withApp {
            val evilResponse = handleRequest(HttpMethod.Options, "/expense") {
                addHeader(HttpHeaders.Origin, "https://evil.example")
                addHeader(HttpHeaders.AccessControlRequestMethod, HttpMethod.Post.value)
            }
            assertNull(evilResponse.response.headers[HttpHeaders.AccessControlAllowOrigin])

            val allowedResponse = handleRequest(HttpMethod.Options, "/expense") {
                addHeader(HttpHeaders.Origin, "https://mmflow.mehtasanket.in")
                addHeader(HttpHeaders.AccessControlRequestMethod, HttpMethod.Post.value)
            }
            assertEquals(
                "https://mmflow.mehtasanket.in",
                allowedResponse.response.headers[HttpHeaders.AccessControlAllowOrigin]
            )
        }
    }

    @Test
    fun `issue 13 fetch expenses excludes the end instant`() {
        addUser("owner-session", "owner")
        db.insertExpenseSheets(listOf(ExpenseSheet("owner", "Sheet", "description")))
        val start = Instant.parse("2024-01-01T00:00:00Z")
        val end = Instant.parse("2024-02-01T00:00:00Z")
        db.insertExpenses(
            listOf(
                expense("Sheet", description = "at start", date = start),
                expense("Sheet", description = "at end", date = end)
            )
        )

        val fetched = db.fetchExpenses("Sheet", start, end)

        assertEquals(listOf("at start"), fetched.map { it.description })
    }

    @Test
    fun `issue 13 logout without a session responds ok`() {
        withApp {
            val response = perform(HttpMethod.Get, "/expense/logout", sessionId = null)

            assertEquals(HttpStatusCode.OK, response.response.status())
        }
    }

    @Test
    fun `logout clears cached sessions and accepts stale sessions`() {
        addUser("active-session", "owner")

        withApp {
            val response = perform(HttpMethod.Get, "/expense/logout", sessionId = "active-session")
            assertEquals(HttpStatusCode.OK, response.response.status())

            val afterLogout = perform(
                HttpMethod.Get,
                "/expense/expenseSheet",
                sessionId = "active-session"
            )
            assertEquals(HttpStatusCode.Unauthorized, afterLogout.response.status())
            assertFalse(loggedInUsersCache.containsKey("active-session"))

            val staleResponse = perform(
                HttpMethod.Get,
                "/expense/logout",
                sessionId = "session-that-is-not-in-the-cache"
            )
            assertEquals(HttpStatusCode.OK, staleResponse.response.status())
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

    private fun expense(
        sheetName: String,
        id: Long = 0,
        description: String = "expense",
        amount: Double = 10.0,
        date: Instant = Instant.parse("2024-01-15T00:00:00Z")
    ): Expense {
        return Expense(sheetName, id, date, description, "Groceries", "owner", amount)
    }

    private fun expensesFor(sheetName: String): List<Expense> =
        db.fetchExpenses(
            sheetName,
            Instant.parse("2024-01-01T00:00:00Z"),
            Instant.parse("2024-02-01T00:00:00Z")
        )

    private fun json(value: Any): String = objectMapper.writeValueAsString(value)

    private fun countRows(table: String): Int {
        DriverManager.getConnection("jdbc:sqlite:${dbFile.path}").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT COUNT(*) FROM $table").use { rs ->
                    rs.next()
                    return rs.getInt(1)
                }
            }
        }
    }

    private fun sharedWith(sheetName: String): String? {
        DriverManager.getConnection("jdbc:sqlite:${dbFile.path}").use { connection ->
            connection.prepareStatement("SELECT shared_with FROM expense_sheets WHERE name = ?").use { statement ->
                statement.setString(1, sheetName)
                statement.executeQuery().use { rs ->
                    rs.next()
                    return rs.getString("shared_with")
                }
            }
        }
    }

    private data class Request(val method: HttpMethod, val path: String, val body: String? = null)
}
