package com.mehtasankets.mmflow.app

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.fasterxml.jackson.module.kotlin.readValue
import com.google.api.client.googleapis.auth.oauth2.GoogleIdToken
import com.google.api.client.googleapis.auth.oauth2.GoogleIdTokenVerifier
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.jackson2.JacksonFactory
import com.mehtasankets.mmflow.dao.Db
import com.mehtasankets.mmflow.dao.CandidateDao
import com.mehtasankets.mmflow.dao.DeviceDao
import com.mehtasankets.mmflow.dao.MerchantDao
import com.mehtasankets.mmflow.dao.SmsDao
import com.mehtasankets.mmflow.dao.migrate
import com.mehtasankets.mmflow.domain.*
import com.mehtasankets.mmflow.ingest.DeviceAuth
import com.mehtasankets.mmflow.ingest.IngestRateLimiter
import com.mehtasankets.mmflow.ingest.ingestRoutes
import com.mehtasankets.mmflow.llm.HttpLlmClient
import com.mehtasankets.mmflow.llm.LlmApiStyle
import com.mehtasankets.mmflow.processing.SmsProcessor
import com.mehtasankets.mmflow.review.ReviewService
import com.mehtasankets.mmflow.review.candidateRoutes
import com.mehtasankets.mmflow.util.AuthenticationUtil
import com.mehtasankets.mmflow.util.Constants
import com.mehtasankets.mmflow.util.UnauthorizedException
import com.mehtasankets.mmflow.util.receiveUtf8Text
import io.ktor.application.*
import io.ktor.features.*
import io.ktor.http.*
import io.ktor.request.*
import io.ktor.response.*
import io.ktor.routing.*
import io.ktor.sessions.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.collections.set


val objectMapper: ObjectMapper = ObjectMapper()
    // Register the Kotlin module explicitly. The shadow jar keeps only one
    // META-INF/services entry, so findAndRegisterModules() alone loses Kotlin support
    // and immutable request classes fail to deserialize.
    .registerModule(KotlinModule())
    .findAndRegisterModules()
    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
var db = Db()
val loggedInUsersCache = ConcurrentHashMap<String, User>()
var ingestRateLimiter = IngestRateLimiter(
    limit = System.getenv("INGEST_RATE_LIMIT_PER_HOUR")?.toIntOrNull()?.coerceAtLeast(1) ?: 600
)
var verifier: GoogleIdTokenVerifier =
    GoogleIdTokenVerifier.Builder(NetHttpTransport(), JacksonFactory.getDefaultInstance())
        .setAudience(listOfNotNull(System.getenv("CLIENT_ID")))
        .build()

/**
 * Routes that may be called without a logged-in session.
 *
 * The auth mode is part of the route definition so a future endpoint can be added here with its
 * own token validation (for example POST /ingest/sms) instead of weakening the session check.
 */
enum class RouteAuth {
    SESSION,
    OWN_TOKEN
}

data class UnauthenticatedRoute(
    val method: HttpMethod,
    val path: String,
    val auth: RouteAuth
)

val unauthenticatedRoutes = listOf(
    UnauthenticatedRoute(HttpMethod.Post, "/expense/login", RouteAuth.SESSION),
    UnauthenticatedRoute(HttpMethod.Get, "/expense/logout", RouteAuth.SESSION),
    UnauthenticatedRoute(HttpMethod.Post, "/ingest/sms", RouteAuth.OWN_TOKEN)
)


fun main(args: Array<String>): Unit = io.ktor.server.netty.EngineMain.main(args)

fun isProdMode(): Boolean {
    return System.getProperty("app.mode", "prod").equals("prod", true)
}

@Suppress("unused") // Referenced in application.conf
@kotlin.jvm.JvmOverloads
fun Application.module(testing: Boolean = false) {

    migrate(db.dbPath)
    startSmsProcessorIfEnabled(testing)

    install(CORS) {
        method(HttpMethod.Head)
        method(HttpMethod.Delete)
        method(HttpMethod.Get)
        method(HttpMethod.Options)
        method(HttpMethod.Patch)
        method(HttpMethod.Put)
        method(HttpMethod.Post)
        header(HttpHeaders.ContentType)
        header(Constants.USER_SESSION_HEADER)
        exposeHeader(Constants.USER_SESSION_HEADER)
        host("mmflow.mehtasanket.in", schemes = listOf("https", "http"))
        extraCorsHosts().forEach { origin ->
            host(origin, schemes = listOf("http", "https"))
        }
        allowCredentials = true
    }

    install(Sessions) {
        header<UserSession>(Constants.USER_SESSION_HEADER)
    }

    install(StatusPages) {
        exception<UnauthorizedException> { _ ->
            call.respondText("Unauthenticated call", status = HttpStatusCode.Unauthorized)
        }
    }

    intercept(ApplicationCallPipeline.Call) {
        if (call.request.httpMethod == HttpMethod.Options) {
            return@intercept
        }
        if (!isProdMode()) {
            return@intercept
        }
        if (isUnauthenticatedRoute(call)) {
            return@intercept
        }

        val authenticationResult = AuthenticationUtil.authenticate(call)
        if (!authenticationResult.first) {
            call.respondText("Unauthenticated call", status = HttpStatusCode.Unauthorized)
            finish()
            return@intercept
        }
    }

    routing {
        ingestRoutes(
            DeviceAuth(DeviceDao(db)),
            SmsDao(db),
            objectMapper,
            ingestRateLimiter
        )
        candidateRoutes(
            objectMapper,
            ReviewService(db, CandidateDao(db), SmsDao(db), MerchantDao(db))
        )

        route("/expense") {

            post("/login") {
                var sessionId = "${UUID.randomUUID()}-${System.currentTimeMillis()}"
                val user = if (isProdMode()) {
                    val user = objectMapper.readValue<User>(call.receiveUtf8Text())
                    val idToken: GoogleIdToken? = withContext(Dispatchers.IO) {
                        verifier.verify(user.idToken)
                    }
                    if (idToken == null) {
                        call.respondText("User is not authenticated", status = HttpStatusCode.Unauthorized)
                        return@post
                    }
                    user.identity = idToken.payload.subject
                    user.sessionId = sessionId
                    user
                } else {
                    sessionId = "test-123"
                    User(
                        sessionId,
                        "test-token",
                        "tester",
                        "dev, tester",
                        ""
                    )
                }
                loggedInUsersCache[sessionId] = user
                call.sessions.set(Constants.USER_SESSION_HEADER, UserSession(sessionId))
                call.respondText { "${user.displayName} Logged in successfully." }
            }

            get("/logout") {
                val userSession = call.sessions.get(Constants.USER_SESSION_HEADER) as? UserSession
                val user = userSession?.let { loggedInUsersCache.remove(it.sessionId) }
                call.sessions.clear(Constants.USER_SESSION_HEADER)
                call.respondText { "${user?.displayName} Logged out successfully." }
            }

            get("/expenseSheet") {
                val user = getUser(call)
                val expenseSheets = db.fetchExpenseSheets(user)
                val filteredSheets =
                    expenseSheets.filter { it.userIdentity == user.identity || it.sharedWith.contains(user.identity) }
                val serializedExpenseSheets =
                    withContext(Dispatchers.IO) { objectMapper.writeValueAsString(filteredSheets) }
                call.respondText(serializedExpenseSheets, ContentType.Application.Json)
            }

            get {
                val user = getUser(call)
                val expenseSheetName = call.parameters["expenseSheetName"] ?: ""
                if (!db.canAccessSheet(user, expenseSheetName)) {
                    call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
                    return@get
                }
                val currentTime = LocalDate.now(ZoneId.systemDefault())
                val monthStart =
                    currentTime.withDayOfMonth(1).atStartOfDay(ZoneId.systemDefault())
                        .toInstant()
                val nextMonthStart =
                    currentTime.plusMonths(1).withDayOfMonth(1)
                        .atStartOfDay(ZoneId.systemDefault())
                        .toInstant()
                val startDate = Instant.parse(call.parameters["startDate"] ?: monthStart.toString())
                val endDate = Instant.parse(call.parameters["endDate"] ?: nextMonthStart.toString())
                val expenses = db.fetchExpenses(expenseSheetName, startDate, endDate)
                val serializedExpenses = withContext(Dispatchers.IO) { objectMapper.writeValueAsString(expenses) }
                call.respondText(serializedExpenses, ContentType.Application.Json)
            }

            get("/summary") {
                val user = getUser(call)
                val expenseSheetName = call.parameters["expenseSheetName"] ?: ""
                if (!db.canAccessSheet(user, expenseSheetName)) {
                    call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
                    return@get
                }
                val currentTime = LocalDate.now(ZoneId.systemDefault())
                val prevMonthStart =
                    currentTime.minusMonths(1).withDayOfMonth(1).atStartOfDay(ZoneId.systemDefault())
                        .toInstant()
                val monthStart =
                    currentTime.withDayOfMonth(1).atStartOfDay(ZoneId.systemDefault())
                        .toInstant()
                val nextMonthStart =
                    currentTime.plusMonths(1).withDayOfMonth(1)
                        .atStartOfDay(ZoneId.systemDefault())
                        .toInstant()

                val prevYearStart =
                    currentTime.minusYears(1).withMonth(1).withDayOfMonth(1).atStartOfDay(ZoneId.systemDefault())
                        .toInstant()
                val yearStart =
                    currentTime.withMonth(1).withDayOfMonth(1).atStartOfDay(ZoneId.systemDefault()).toInstant()
                val nextYearStart =
                    currentTime.plusYears(1).withMonth(1).withDayOfMonth(1).atStartOfDay(ZoneId.systemDefault())
                        .toInstant()

                val monthlySummaryData =
                    db.fetchSummary(expenseSheetName, monthStart, nextMonthStart, prevMonthStart, monthStart)
                val yearlySummaryData =
                    db.fetchSummary(expenseSheetName, yearStart, nextYearStart, prevYearStart, yearStart)
                val summary =
                    Summary(monthlySummaryData, yearlySummaryData)

                val serializedSummary = withContext(Dispatchers.IO) { objectMapper.writeValueAsString(summary) }
                call.respondText(serializedSummary, ContentType.Application.Json)
            }

            post("/expenseSheet") {
                val user = getUser(call)
                val expenseSheets = objectMapper.readValue<List<ExpenseSheet>>(call.receiveUtf8Text())
                expenseSheets.map { it.userIdentity = user.identity }
                val count = db.insertExpenseSheets(expenseSheets)
                call.respondText(count.toString(), ContentType.Application.Json)
            }

            post {
                val user = getUser(call)
                val expenses = objectMapper.readValue<List<Expense>>(call.receiveUtf8Text())
                if (expenses.any { !db.canAccessSheet(user, it.expenseSheetName) }) {
                    call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
                    return@post
                }
                val count = db.insertExpenses(expenses)
                call.respondText(count.toString(), ContentType.Application.Json)
            }

            put {
                val user = getUser(call)
                val expenses = objectMapper.readValue<List<Expense>>(call.receiveUtf8Text())
                if (expenses.any { !db.canAccessSheet(user, it.expenseSheetName) }) {
                    call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
                    return@put
                }
                val count = db.updateExpenses(expenses)
                call.respondText(count.toString(), ContentType.Application.Json)
            }

            put("/expenseSheet/share") {
                val user = getUser(call)
                val data = objectMapper.readValue<List<Pair<String, String>>>(call.receiveUtf8Text())
                if (data.any { !db.isSheetOwner(user, it.first) }) {
                    call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
                    return@put
                }
                val count = db.shareExpenseSheets(data)
                call.respondText(count.toString(), ContentType.Application.Json)
            }

            delete("/expenseSheet") {
                val user = getUser(call)
                val data = objectMapper.readValue<List<String>>(call.receiveUtf8Text())
                if (data.any { !db.isSheetOwner(user, it) }) {
                    call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
                    return@delete
                }
                val count = db.deleteExpenseSheets(user, data)
                call.respondText(count.toString(), ContentType.Application.Json)
            }

            delete {
                val user = getUser(call)
                val data = objectMapper.readValue<Map<String, Any>>(call.receiveUtf8Text())
                val expenseSheetName = data["expenseSheetName"] as String
                @Suppress("UNCHECKED_CAST") val expenseIds = data["expenseIds"] as List<Long>
                if (!db.canAccessSheet(user, expenseSheetName)) {
                    call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
                    return@delete
                }
                val count = db.deleteExpenses(expenseSheetName, expenseIds)
                call.respondText(count.toString(), ContentType.Application.Json)
            }
        }
    }
}

private fun Application.startSmsProcessorIfEnabled(testing: Boolean) {
    val enabled = System.getenv("SMS_PROCESSOR_ENABLED")?.toBooleanStrictOrNull() ?: true
    if (!enabled || testing) {
        return
    }

    val apiKey = System.getenv("LLM_API_KEY")
    val model = System.getenv("LLM_MODEL")
    if (apiKey.isNullOrBlank() || model.isNullOrBlank()) {
        environment.log.warn("SMS processor not started: LLM_API_KEY and LLM_MODEL are required")
        return
    }

    val baseUrl = System.getenv("LLM_BASE_URL")?.takeIf { it.isNotBlank() } ?: "https://api.anthropic.com"
    val apiStyle = when (System.getenv("LLM_API_STYLE")?.trim()?.lowercase(Locale.ROOT) ?: "anthropic") {
        "anthropic" -> LlmApiStyle.ANTHROPIC
        "openai" -> LlmApiStyle.OPENAI
        else -> {
            environment.log.warn("SMS processor not started: LLM_API_STYLE must be anthropic or openai")
            return
        }
    }
    val reasoningEffort = System.getenv("LLM_REASONING_EFFORT")?.takeIf { it.isNotBlank() }
    val intervalSeconds = System.getenv("SMS_PROCESSOR_INTERVAL_SECONDS")
        ?.toLongOrNull()
        ?.coerceAtLeast(1L)
        ?: 120L
    val processor = SmsProcessor(
        SmsDao(db),
        DeviceDao(db),
        CandidateDao(db),
        MerchantDao(db),
        HttpLlmClient(
            objectMapper = objectMapper,
            apiKey = apiKey,
            model = model,
            baseUrl = baseUrl,
            apiStyle = apiStyle,
            reasoningEffort = reasoningEffort
        ),
        db
    )

    val job = launch(Dispatchers.IO) {
        while (isActive) {
            runCatching { processor.runOnce() }
                .onFailure { environment.log.error("SMS processor run failed", it) }
            delay(intervalSeconds * 1000L)
        }
    }
    environment.monitor.subscribe(ApplicationStopping) { job.cancel() }
}

private fun isUnauthenticatedRoute(call: ApplicationCall): Boolean {
    val path = call.request.path()
    val method = call.request.httpMethod
    return unauthenticatedRoutes.any { it.method == method && it.path == path }
}

private fun extraCorsHosts(): List<String> =
    (System.getenv("CORS_ALLOWED_HOSTS") ?: "")
        .split(",")
        .map { it.trim() }
        .filter { it.isNotEmpty() }

fun getUser(call: ApplicationCall): User {
    val userSession = call.sessions.get(Constants.USER_SESSION_HEADER) as? UserSession
    if (isProdMode()) {
        val sessionId = userSession?.sessionId ?: throw UnauthorizedException()
        return loggedInUsersCache[sessionId] ?: throw UnauthorizedException()
    }

    val devUserSession = userSession ?: UserSession("test-123")
    val devUser = User(devUserSession.sessionId, "test-token", "tester", "dev, tester", "")
    return loggedInUsersCache.computeIfAbsent(devUserSession.sessionId) { devUser }
}
