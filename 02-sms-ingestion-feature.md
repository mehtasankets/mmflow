# mmflow backend: SMS ingestion with LLM parsing

## Prerequisite

Implement `01-fix-existing-issues.md` first. This spec depends on:

- the auth intercept calling `finish()` and using an exact-path allowlist (issues 1 and 3)
- `Db.canAccessSheet()` (issue 5)
- working batch inserts (issue 7)
- the migration runner and `schema_version` table (issue 10)
- `use { }` on connections and `busy_timeout` (issue 11)

## Context

mmflow is a personal expense tracker used by two people (the owner and his wife), both logging into a shared expense sheet. Today every expense is entered by hand. They forget, then spend hours catching up.

Bank and UPI SMS are the source of truth for spending. This feature turns those SMS into **pending expense candidates** that either person reviews and approves in the webapp. The goal is to turn data entry into a quick weekly review.

Stack (see the fixes spec for details): Kotlin 1.5.10, Ktor 1.6.0, JDK 11, raw JDBC on SQLite, Jackson. Backend code is in `backend/src/com/mehtasankets/mmflow/`.

### How SMS reach the server (built outside this repo)

- **iPhone:** an iOS Shortcuts automation fires on each incoming SMS and POSTs it to `/ingest/sms`.
- **Android:** an SMS forwarder app, filtered by sender, POSTs to the same endpoint.
- **Backfill:** a one-off script on a Mac reads past SMS from the Messages database and POSTs them in batches.

All three use the same request contract, defined below. Do not build any of the clients; only the server.

### Volume

About 1000 SMS a month across both phones, of which about 200 are real transactions. The rest are OTPs, promotions and other noise.

## Goals

1. Accept SMS from authenticated devices, safely and idempotently.
2. Filter out noise cheaply, without an LLM.
3. Use an LLM to extract structured transactions and suggest categories.
4. Flag duplicates, transfers between the two users, card bill payments and refunds automatically.
5. Expose review APIs so the webapp can list, edit, approve and ignore candidates.
6. Learn from approvals so categories need fewer corrections over time.

## Non-goals

- No notifications (Telegram or otherwise). Out of scope for now.
- No frontend changes in this work. The review screen is built separately against the API contract below.
- No phone-side or Mac-side scripts.
- No rule-based (regex) transaction parser. The LLM does extraction. Revisit only if accuracy is poor.
- Pending candidates never appear in existing expense lists or summaries.

## Key design decisions

1. **Candidates live in their own table, not in `expenses`.** `fetchExpenses` and `fetchSummary` read all rows of `expenses`. Keeping pending items separate means no existing query changes and no risk of polluted totals. Approving a candidate inserts a normal expense through the existing `Db.insertExpenses`.
2. **A device token identifies who sent an SMS.** Each device maps to one user, one expense sheet and one `paid_by` value. The ingest endpoint does not use sessions.
3. **Ingest is fast and dumb; processing is asynchronous.** The endpoint stores and returns `202`. A background job does the LLM work, so a phone never waits on the LLM.
4. **Deterministic logic is in Kotlin, not in the prompt.** Dedupe, transfer pairing and the merchant-to-category memory are code. The LLM only extracts fields and suggests a category.
5. **No new HTTP dependency.** Call the LLM with `java.net.http.HttpClient` (in the JDK 11 runtime). Do not upgrade Ktor for this.
6. **Privacy by default.** OTP messages are never stored. Balances and long digit runs are removed before anything is sent to the LLM.

---

## Data model: `backend/resources/v3.sql`

Append `"v3.sql"` to the migration list from fix 10.

```sql
CREATE TABLE devices (
  id                 TEXT PRIMARY KEY,        -- e.g. 'sanket-iphone', 'spouse-android'
  token_hash         TEXT NOT NULL UNIQUE,    -- hex sha256 of the bearer token
  user_identity      TEXT NOT NULL,           -- Google subject id
  paid_by            TEXT NOT NULL,           -- value written to expenses.paid_by
  expense_sheet_name TEXT NOT NULL,
  enabled            INTEGER NOT NULL DEFAULT 1,
  created_at         TEXT NOT NULL
);

CREATE TABLE raw_sms (
  id            INTEGER PRIMARY KEY AUTOINCREMENT,
  device_id     TEXT NOT NULL REFERENCES devices(id),
  sender        TEXT,
  body          TEXT NOT NULL,
  received_at   TEXT NOT NULL,                -- ISO-8601 instant (UTC)
  dedupe_key    TEXT NOT NULL UNIQUE,
  status        TEXT NOT NULL DEFAULT 'NEW',  -- NEW | FILTERED | PARSED | NOT_TRANSACTION | FAILED
  filter_reason TEXT,
  attempts      INTEGER NOT NULL DEFAULT 0,
  last_error    TEXT,
  created_at    TEXT NOT NULL
);
CREATE INDEX idx_raw_sms_status ON raw_sms(status);

CREATE TABLE expense_candidates (
  id                 INTEGER PRIMARY KEY AUTOINCREMENT,
  raw_sms_id         INTEGER NOT NULL UNIQUE REFERENCES raw_sms(id),
  expense_sheet_name TEXT NOT NULL,
  paid_by            TEXT NOT NULL,
  date               TEXT NOT NULL,           -- ISO-8601 instant, same format as expenses.date
  amount             REAL NOT NULL,           -- always positive
  direction          TEXT NOT NULL,           -- DEBIT | CREDIT
  merchant           TEXT,
  merchant_key       TEXT,                    -- normalized merchant, see "Merchant memory"
  description        TEXT NOT NULL,
  category           TEXT,
  instrument         TEXT,                    -- e.g. 'card xx1234', 'UPI', 'a/c xx5678'
  txn_ref            TEXT,
  confidence         REAL,                    -- 0.0 to 1.0
  note               TEXT,                    -- model's reason when unsure
  suggestion         TEXT NOT NULL,           -- ADD | IGNORE_DUPLICATE | IGNORE_TRANSFER | IGNORE_CC_BILL | REFUND
  related_candidate_id INTEGER,               -- the duplicate or transfer counterpart, if any
  status             TEXT NOT NULL DEFAULT 'PENDING', -- PENDING | APPROVED | IGNORED
  expense_id         INTEGER,                 -- set when approved
  created_at         TEXT NOT NULL,
  reviewed_at        TEXT,
  reviewed_by        TEXT                     -- user identity
);
CREATE INDEX idx_candidates_sheet_status ON expense_candidates(expense_sheet_name, status);
CREATE INDEX idx_candidates_txn_ref ON expense_candidates(txn_ref);

CREATE TABLE merchant_categories (
  expense_sheet_name TEXT NOT NULL,
  merchant_key       TEXT NOT NULL,
  category           TEXT NOT NULL,
  hits               INTEGER NOT NULL DEFAULT 1,
  updated_at         TEXT NOT NULL,
  PRIMARY KEY (expense_sheet_name, merchant_key)
);
```

Store all timestamps as `Instant.toString()` (UTC), matching how `expenses.date` is stored today.

---

## Code layout

New packages under `backend/src/com/mehtasankets/mmflow/`:

```
ingest/IngestRoutes.kt       POST /ingest/sms
ingest/DeviceAuth.kt         bearer token -> Device
ingest/Prefilter.kt          OTP / promo / non-transaction filter
processing/SmsProcessor.kt   background loop: NEW raw_sms -> candidates
processing/Redactor.kt       strips sensitive fragments before the LLM call
processing/PostProcessor.kt  dedupe, transfer pairing, CC bill, refund, merchant memory
processing/MerchantKey.kt    merchant normalization
llm/LlmClient.kt             interface + data classes
llm/AnthropicLlmClient.kt    implementation over java.net.http
review/CandidateRoutes.kt    review APIs under /expense/candidates
dao/DeviceDao.kt
dao/SmsDao.kt
dao/CandidateDao.kt
dao/MerchantDao.kt
tools/ProvisionDevice.kt     CLI main to create a device and print its token
```

Wire routes and start the processor from `Application.module()`. Keep `Application.kt` thin: new route groups are installed with extension functions such as `fun Route.ingestRoutes(...)`.

## Configuration

New environment variables. Add them to `prod-env.list-tmpl` with placeholder values, and pass them through in `docker-compose.yml`.

| Variable | Required | Default | Purpose |
|---|---|---|---|
| `LLM_API_KEY` | yes, for processing | none | Provider API key |
| `LLM_BASE_URL` | no | `https://api.anthropic.com` | Lets a gateway or another provider be swapped in |
| `LLM_MODEL` | yes, for processing | none | Model id, e.g. a small fast model such as `claude-haiku-5-5` |
| `SMS_PROCESSOR_ENABLED` | no | `true` | Set `false` to collect SMS without parsing |
| `SMS_PROCESSOR_INTERVAL_SECONDS` | no | `120` | Poll interval |

If `LLM_API_KEY` or `LLM_MODEL` is missing, log one warning at startup and do not start the processor. Ingest must still work.

Never log the API key, device tokens, or SMS bodies at INFO level or above.

---

## 1. Device provisioning

`tools/ProvisionDevice.kt`, a `main()` run like `DbBootstrapKt`:

```
java -cp mmflow-all.jar com.mehtasankets.mmflow.tools.ProvisionDeviceKt \
  --id sanket-iphone --user <google-subject> --paid-by Sanket --sheet "Monthly Expenses"
```

- Runs migrations first.
- Fails if the sheet does not exist, or the user does not own it or have it shared with them.
- Generates a token of 32 random bytes from `SecureRandom`, hex-encoded.
- Stores only the sha256 hex of the token. Prints the token to stdout once.
- `--rotate --id <id>` replaces the token hash for an existing device. `--disable --id <id>` sets `enabled = 0`.

## 2. Ingest endpoint

### `POST /ingest/sms`

Add this exact path to the auth allowlist from fix 3, so the session intercept skips it.

**Auth:** `Authorization: Bearer <token>`. Hash the token, look it up in `devices` where `enabled = 1`. Compare hashes with `MessageDigest.isEqual`. Missing, unknown or disabled token gives `401` with no detail.

**Request body:** one object or an array of up to 500 objects (arrays are for backfill).

```json
{
  "sender": "AX-HDFCBK-S",
  "body": "Rs.450.00 debited from a/c XX1234 on 28-11-26 to VPA ramesh@okaxis. UPI Ref 433211223344.",
  "receivedAt": "2026-11-28T10:41:00+05:30"
}
```

- `body` is required, at most 2000 characters after trimming.
- `sender` is optional (some clients cannot provide it), at most 64 characters.
- `receivedAt` is optional. Accept ISO-8601 with offset, or epoch milliseconds as a number. If missing, use server time. Store as a UTC instant.
- Reject a malformed request with `400` and a short JSON error. In an array, validate every item first. If any item is invalid, reject the whole request and store nothing.

**Processing per item, synchronously:**

1. Run the prefilter (section 3).
2. If the result is `DROP_OTP`, do not store anything.
3. Compute `dedupe_key = sha256hex(deviceId + "|" + sender + "|" + body + "|" + receivedAt truncated to the minute)`.
4. `INSERT OR IGNORE` into `raw_sms` with status `NEW`, or `FILTERED` plus `filter_reason`.

**Response:** `202 Accepted`

```json
{ "accepted": 3, "duplicates": 1, "filtered": 5, "dropped": 2 }
```

**Rate limit:** at most 600 items per device per rolling hour, held in memory. Over the limit gives `429`. A simple counter per device per clock hour is fine.

Ingest must never call the LLM.

## 3. Prefilter

`Prefilter.classify(sender: String?, body: String): PrefilterResult`, a pure function. Apply the rules in order; the first match wins.

| # | Rule | Result |
|---|---|---|
| 1 | Body matches an OTP pattern (case-insensitive): `\botp\b`, `one[- ]time password`, `verification code`, `\bcode is\b`, `do not share` near a 4 to 8 digit number | `DROP_OTP` |
| 2 | Sender matches Indian DLT format `^[A-Z]{2}-[A-Z0-9]{3,9}(-[A-Z])?$` and the suffix is `-P` (promotional) | `FILTERED` (`promo_sender`) |
| 3 | Body has no amount: no match for `(rs\.?|inr|₹)\s?[\d,]+(\.\d{1,2})?` | `FILTERED` (`no_amount`) |
| 4 | Body has none of: `debited`, `credited`, `spent`, `paid`, `sent`, `received`, `withdrawn`, `refund`, `reversed`, `purchase`, `txn`, `transaction` | `FILTERED` (`no_txn_keyword`) |
| 5 | Body mentions an upcoming event and no completed one: `will be debited`, `due on`, `is due`, `payment due`, `e-mandate`, `standing instruction`, `pre-approved`, `offer`, `cashback upto` | `FILTERED` (`not_completed`) |
| 6 | Anything else | `KEEP` |

Make the keyword and pattern lists constants at the top of the file, easy to edit.

Unit-test every rule with real-looking samples. Include at least these Indian formats: a card spend, a UPI debit, a UPI credit, an ATM withdrawal, a NEFT/IMPS credit, a refund, an OTP, a promo, an EMI-due reminder, and an "available balance" alert.

## 4. Redactor

`Redactor.redact(body: String): String`, a pure function applied before any LLM call. The stored `raw_sms.body` stays unredacted.

1. Remove balance fragments: from `avl bal`, `avbl bal`, `available balance`, `bal:` or `balance:` up to the end of that sentence or the next amount.
2. Mask account and card numbers, keeping the last 4: `XX1234` stays, a full run such as `123456781234` becomes `XXXXXXXX1234`.
3. Mask any other run of 8 or more digits, keeping the last 4, unless it directly follows `rs`, `inr` or `₹` (that is an amount).
4. Keep UPI and transaction reference numbers. They are needed for dedupe and are not sensitive on their own.

Unit-test that no output contains a run of more than 4 consecutive unmasked digits, except amounts and reference numbers.

## 5. LLM client

```kotlin
interface LlmClient {
    suspend fun extract(input: ExtractionInput): Extraction
}

data class ExtractionInput(
    val sender: String?,
    val redactedBody: String,
    val receivedAt: Instant,
    val paidBy: String,
    val categories: List<String>,                 // existing categories for the sheet
    val knownMerchants: List<Pair<String, String>> // (merchant_key, category), top 100 by hits
)

data class Extraction(
    val isTransaction: Boolean,
    val direction: String?,     // DEBIT | CREDIT
    val amount: Double?,
    val date: String?,          // YYYY-MM-DD if stated in the SMS, else null
    val merchant: String?,
    val description: String?,   // short, human-friendly, e.g. "Swiggy order"
    val category: String?,      // must be one of `categories`, or null
    val instrument: String?,
    val txnRef: String?,
    val kind: String?,          // PURCHASE | TRANSFER | CC_BILL_PAYMENT | REFUND | ATM | SALARY | OTHER
    val confidence: Double,
    val note: String?           // why unsure; null when confident
)
```

### `AnthropicLlmClient`

- `POST {LLM_BASE_URL}/v1/messages` with headers `x-api-key`, `anthropic-version: 2023-06-01`, `content-type: application/json`.
- Get structured output by defining one tool, `record_transaction`, whose `input_schema` is the JSON schema of `Extraction`, and forcing it with `tool_choice: {"type": "tool", "name": "record_transaction"}`. Parse the `tool_use` block's `input` into `Extraction` with Jackson.
- `temperature: 0`, `max_tokens: 512`.
- Timeouts: 10 s connect, 60 s request.
- Run the blocking `HttpClient.send` inside `withContext(Dispatchers.IO)`.
- Retry on HTTP 429, 500, 502, 503 and 529 up to 3 times with exponential backoff (2 s, 4 s, 8 s), honoring `retry-after` if present. Do not retry other 4xx.
- Validate the result in code: `amount > 0` when `isTransaction`, `category` in the provided list (else set it to null), `confidence` clamped to [0, 1].

Keep the provider behind the interface so another provider or a gateway can be added later without touching the processor.

### Prompt

System prompt (keep it in a resource file `resources/prompts/extract_sms.txt` so it can be edited without code changes):

```
You extract one financial transaction from an Indian bank, card or UPI SMS.
Amounts are in INR. Dates in SMS are usually DD-MM-YY or DD-MMM-YY.

Rules:
- isTransaction is true only for money that already moved. Reminders, offers,
  dues, mandates and balance alerts are not transactions.
- direction is DEBIT when money left the payer's account or card, CREDIT when it arrived.
- merchant is the counterparty: shop, app or person name. For UPI, use the payee
  name if present, else the VPA without the @handle.
- category must be exactly one of the provided categories, or null if none fits.
  Prefer the known merchant mapping when the merchant matches.
- kind: CC_BILL_PAYMENT for paying a credit card bill; TRANSFER for moving money
  to a person or own account when no purchase is implied; REFUND for refunds and reversals.
- confidence reflects how sure you are about amount, direction and category together.
  Put the reason for low confidence in note.
- Never invent values. Use null when a field is not in the SMS.
```

User message: a JSON object with the `ExtractionInput` fields.

## 6. Background processor

`SmsProcessor.runOnce()` and a loop:

```kotlin
// in Application.module()
if (processorEnabled) {
    val job = launch(Dispatchers.Default) {
        while (isActive) {
            runCatching { processor.runOnce() }.onFailure { log.error("SMS processor run failed", it) }
            delay(intervalSeconds * 1000L)
        }
    }
    environment.monitor.subscribe(ApplicationStopping) { job.cancel() }
}
```

Guard `runOnce()` with a `Mutex` so runs never overlap.

`runOnce()`:

1. Select up to 20 `raw_sms` rows with `status = 'NEW'` and `attempts < 3`, oldest `received_at` first.
2. For each row:
   1. Load its device (sheet, `paid_by`).
   2. Build `ExtractionInput`:
      - `categories`: `SELECT DISTINCT category FROM expenses WHERE expense_sheet_name = ? AND category IS NOT NULL`
      - `knownMerchants`: top 100 rows of `merchant_categories` for the sheet, ordered by `hits` descending
   3. Call `llm.extract`.
   4. If `isTransaction` is false: set status `NOT_TRANSACTION`. Done.
   5. Otherwise build a candidate:
      - `date`: the SMS date if given, combined with the `received_at` time of day if the dates match; else `received_at`. Interpret SMS dates in `Asia/Kolkata`.
      - `description`: the model's `description`, else `merchant`, else `"SMS transaction"`.
      - `merchant_key`: from `MerchantKey.normalize(merchant)`.
   6. Run `PostProcessor` (section 7) to set `category`, `suggestion` and `related_candidate_id`.
   7. In one transaction: insert the candidate and set the raw row to `PARSED`.
3. On any exception for a row: increment `attempts`, store a short `last_error` (no SMS content), and set status `FAILED` when `attempts` reaches 3. Continue with the next row.

## 7. Post-processing

`PostProcessor` is plain Kotlin with DAO access. It is the most bug-prone part, so test it thoroughly.

### Merchant memory

`MerchantKey.normalize(name)`: lowercase, trim, remove the `@handle` part of a VPA, remove common suffixes (`pvt ltd`, `private limited`, `ltd`, `india`, `payments`, `technologies`), collapse runs of non-alphanumerics to one space, trim again.

If `merchant_categories` has this `merchant_key` for the sheet with `hits >= 2`, use its category, overriding the model. Otherwise use the model's category.

### Suggestion rules

Evaluate in order; the first match sets `suggestion`:

1. **Duplicate:** another candidate on the same sheet, not `IGNORED`, has
   - the same non-null `txn_ref`, or
   - the same `amount` and `direction` with `date` within 10 minutes, and the same `paid_by`.

   Set `IGNORE_DUPLICATE` and `related_candidate_id` to the earlier candidate. This catches the same payment arriving as both a bank SMS and a UPI app SMS.
2. **Transfer between the two users:** a candidate on the same sheet from a *different* device has the opposite direction, the same amount, and a date within 30 minutes. Set `IGNORE_TRANSFER` on this candidate, and also update the counterpart to `IGNORE_TRANSFER` if it is still `PENDING` with suggestion `ADD`. Link both through `related_candidate_id`.
3. **Credit card bill payment:** `kind == CC_BILL_PAYMENT`. Set `IGNORE_CC_BILL`. Individual card spends are already recorded, so counting the bill would double count.
4. **Refund:** `kind == REFUND` and `direction == CREDIT`. Set `REFUND`.
5. **Other credits:** `direction == CREDIT` and none of the above, for example salary or interest. Set `IGNORE_TRANSFER`, with note `"Incoming money, not an expense"` if the model gave none. mmflow tracks spending only.
6. Otherwise `ADD`.

Suggestions are advice. The reviewer can still approve or ignore any candidate.

## 8. Review API

All routes are under `/expense/candidates`, use the normal session auth, and check `Db.canAccessSheet(user, sheetName)` for every sheet involved. A failed check gives `403` and changes nothing. Either user with access to a sheet can review any of its candidates.

### `GET /expense/candidates`

Query params: `expenseSheetName` (required), `status` (default `PENDING`), `limit` (default 200, max 500).

Response, ordered by `date` descending:

```json
[
  {
    "id": 42,
    "expenseSheetName": "Monthly Expenses",
    "paidBy": "Sanket",
    "date": "2026-11-28T05:11:00Z",
    "amount": 450.0,
    "direction": "DEBIT",
    "merchant": "Ramesh Kumar",
    "description": "UPI payment to Ramesh Kumar",
    "category": "Groceries",
    "instrument": "UPI",
    "confidence": 0.62,
    "note": "Person name only; category guessed",
    "suggestion": "ADD",
    "relatedCandidateId": null,
    "status": "PENDING",
    "sms": { "sender": "AX-HDFCBK-S", "body": "Rs.450.00 debited ...", "receivedAt": "2026-11-28T05:11:00Z" }
  }
]
```

Include the original (unredacted) SMS so the reviewer has full context. The session user can already access this sheet.

### `GET /expense/candidates/count`

Query: `expenseSheetName`. Response: `{ "pending": 14, "byPaidBy": { "Sanket": 9, "<spouse>": 5 } }`. The frontend uses this for a badge.

### `POST /expense/candidates/approve`

Body: a list of approvals. Every field except `id` is optional and overrides the candidate value.

```json
[ { "id": 42, "description": "Vegetables", "category": "Groceries", "amount": 450.0, "date": "2026-11-28T05:11:00Z" } ]
```

For each item, in **one transaction for the whole request**:

1. Load the candidate. If it is missing, not on an accessible sheet, or not `PENDING`, reject the whole request (`404`, `403` or `409`) and change nothing.
2. Build an `Expense`: sheet, date, description, category, `paidBy`, and amount. Amount is positive, except for a `REFUND` candidate, where it is stored as a negative amount so it reduces that category's total. A refund must have a category; if it is null after overrides, reject with `400`.
3. Insert it with the existing insert logic. Get the new id (`last_insert_rowid()` or generated keys).
4. Update the candidate: `status = APPROVED`, `expense_id`, `reviewed_at`, `reviewed_by`, plus any overridden fields.
5. If the final category is not null and `merchant_key` is not null, upsert `merchant_categories`:
   - same category: `hits = hits + 1`
   - different category: set the new category and reset `hits = 1`

Response: `{ "approved": 3 }`

### `POST /expense/candidates/ignore`

Body: `{ "ids": [43, 44] }`. Same validation as approve, all or nothing. Sets `status = IGNORED`, `reviewed_at`, `reviewed_by`. Response: `{ "ignored": 2 }`.

### `GET /expense/candidates/filtered`

For auditing the prefilter. Query: `expenseSheetName` (required), `days` (default 7, max 31). Returns `raw_sms` rows from that sheet's devices with status `FILTERED`, `NOT_TRANSACTION` or `FAILED`: `id`, `sender`, `body`, `receivedAt`, `status`, `filterReason`.

### `POST /expense/candidates/reprocess`

Body: `{ "rawSmsIds": [101] }`. For rows belonging to an accessible sheet with status `FILTERED`, `NOT_TRANSACTION` or `FAILED`, set `status = NEW`, `attempts = 0`, and clear `filter_reason` and `last_error`. The processor picks them up on its next run. Rows that already have a candidate are skipped. Response: `{ "requeued": 1 }`.

---

## Testing

- **Unit tests:** `Prefilter`, `Redactor`, `MerchantKey`, and `PostProcessor` (every suggestion rule, including both sides of transfer pairing and the 10 and 30 minute boundaries).
- **LLM client:** test parsing and retries against a fake HTTP server (`com.sun.net.httpserver.HttpServer` from the JDK is enough). No real network in the default test run.
- **Routes:** with `ktor-server-tests` against a temporary SQLite file and a fake `LlmClient`:
  - ingest auth (no token, bad token, disabled device)
  - single and array bodies, idempotency (posting the same SMS twice stores one row), OTP never stored, validation all-or-nothing, rate limit
  - approve inserts into `expenses` and updates the merchant map; approving twice gives `409`; refund stores a negative amount; no access to the sheet gives `403`
  - pending candidates do not appear in `GET /expense` or `GET /expense/summary`
- **Golden set (manual, behind a flag):** a JSON file `testresources/golden_sms.json` with 30 to 50 anonymized real SMS and expected extractions. A test tagged `llm` runs them through the real `AnthropicLlmClient` when `LLM_API_KEY` is set, and prints field-level accuracy. Excluded from the default build. The owner supplies the samples; create the file with 3 synthetic examples showing the format.

## Delivery phases

Deliver as separate PRs, each deployable on its own.

| Phase | Scope | Done when |
|---|---|---|
| A | `v3.sql`, device provisioning CLI, `/ingest/sms`, prefilter. Processor not built yet. | Both phones post SMS for a week; rows accumulate in `raw_sms` with sensible filter results |
| B | Redactor, LLM client, processor, basic candidate creation with suggestion always `ADD` | Owner inspects a week of candidates in sqlite and judges accuracy |
| C | Review API (all routes in section 8) | Frontend can be built against it |
| D | PostProcessor rules and merchant memory | Duplicates, transfers and card bills arrive pre-marked |

Phase A collects real data deliberately before any parsing. That data becomes the golden test set for Phase B.

## Definition of done (per phase)

- Tests for that phase pass with `./gradlew clean build`.
- No SMS body, token or API key appears in logs at INFO level or above.
- New env vars are documented in `prod-env.list-tmpl` and passed through in `docker-compose.yml`.
- The PR description explains how to deploy, including running the migration on a copy of the production DB first.

## Open items for the owner (do not block on these)

- Supply anonymized SMS samples for the golden set after Phase A.
- Decide later whether to seed `merchant_categories` from existing `expenses` history. The `description` field is free text, so seeding may be noisy.
