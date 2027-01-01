# MM-Flow Application

## Local deployment instructions

### One time setup
* [Install Docker](https://docs.docker.com/engine/install/ubuntu/)
* [Install Docker Compose](https://docs.docker.com/compose/install/)
* [Install SQLite Database](https://linuxhint.com/install_sqlite_browser_ubuntu_1804/) (Optional) <br/>
  `sudo apt-get install sqlite3`
* [Install Nginx](http://nginx.org/en/docs/windows.html)<br/>
  Edit `server` block in <nginx-folder>/conf/nginx.conf to configure Nginx
  ```
  listen       80;
  listen       [::]:80;
  server_name mmflow.mehtasanket-dev.in;
  location / {
      proxy_pass http://localhost:8080;
  }
  ```
* Install nodejs, npm
  ```
  curl -sL https://deb.nodesource.com/setup_6.x | sudo bash -
  sudo apt-get install -y nodejs
  sudo apt-get install -y npm
  ```

### Start local instance
* Start Nginx: `start nginx`
* Run containers: `./local-run.sh`
* For local frontend testing, you can skip Google auth by clicking **Continue as Dev User** on the login page when running on `localhost`. (`docker-compose-dev.yml` starts backend with `app.mode=dev`.)
* If the frontend runs on a different origin, add it to `CORS_ALLOWED_HOSTS` in `dev-env.list` (for example `CORS_ALLOWED_HOSTS=localhost:8080`), or browser calls will fail CORS.
* `MMFLOW_DB_HOST_DIR` is a host directory, not a file. The container stores `mmflow.db` and its journal/backup files under `/data`, so they survive container re-creation.

Access the site at http://mmflow.mehtasanket-dev.in/

---

## Cloud deployment instructions

### VM Creation
* Create new VM on GCP (Google cloud platform)
* `sudo apt-get update`
* VPC Network > External IP addresses

### DNS route setup
* Cloud DNS > add record set > setup external IP address

### Nginx proxy Setup
(https://www.linode.com/docs/web-servers/nginx/how-to-install-nginx-ubuntu-18-04/)
* `sudo apt-install nginx`
* `vim /etc/nginx/sites-available/mehtasanket.in`
  ```
  server {
      listen 80;
      server_name mmflow.mehtasanket.in;
      location / {
          proxy_pass "http://127.0.0.1:8080";
      }
  }
  server {
      listen 80;
      server_name mmflow-backend.mehtasanket.in;
      location / {
          proxy_pass "http://127.0.0.1:8090";
      }
  }
  ```
* `sudo ln -s /etc/nginx/sites-available/mehtasanket.in /etc/nginx/sites-enabled/`
* `sudo nginx -t` # To verify rules
* `sudo nginx -s reload` 	# To reload rules
* `systemctl status nginx`

### Sqlite setup
(https://linuxhint.com/install_sqlite_browser_ubuntu_1804/)
* `sudo apt-get install sqlite3`

### Project setup
* (One time) `git clone https://github.com/mehtasankets/mmflow.git`
* `cd mmflow`
* `git pull`
* (One time) `cp prod-env.list-tmpl prod-env.list`
* (One time) Edit prod-env.list to populate environment variables
* Set `MMFLOW_DB_HOST_DIR` to a host directory (for example `/home/ubuntu/mmflow-data`). Docker mounts it at `/data`, the backend uses `/data/mmflow.db`, and migration backups are written into the same host directory.
* Schema migrations run automatically when the backend starts. Back up the database before deploying a release that adds a new migration.
* `docker-compose down`
* `./run.sh`

### SMS ingestion deployment

Phase A collects SMS into `raw_sms`; Phase B adds the background processor that turns those rows into `expense_candidates`; Phase C adds the review API. All run in the same backend image.

1. **Back up production, then rehearse the migration on a copy.** Never point the new build at the production file first.
   ```
   cp /path/to/mmflow.db /path/to/mmflow-copy.db
   docker run --rm --entrypoint java \
     -e MMFLOW_DB_PATH=/data/mmflow-copy.db \
     -v /path/to:/data \
     mehtasankets/mmflow-backend:<new-version> \
     -cp /mmflow-0.0.1-SNAPSHOT-all.jar com.mehtasankets.mmflow.dao.DbBootstrapKt
   sqlite3 /path/to/mmflow-copy.db 'select version from schema_version order by version;'
   ```
   Expect versions `0,1,2,3` and the new `devices`, `raw_sms`, `expense_candidates` and `merchant_categories` tables. Confirm existing expenses and sheets are unchanged.
2. Deploy with `./run.sh`. On startup the backend repeats the same migration and writes a `mmflow.db.bak-3-<timestamp>` copy next to the database before applying v3.
3. Provision each phone once. The token is printed only once (it is the last line of output); give it to the Shortcuts automation and do not store it in the repository.
   ```
   docker-compose exec backend java -cp /mmflow-0.0.1-SNAPSHOT-all.jar \
     com.mehtasankets.mmflow.tools.ProvisionDeviceKt \
     --id sanket-iphone --user <google-subject> --paid-by Sanket --sheet "Monthly Expenses"
   ```
   Use `--rotate --id <id>` to replace a leaked token and `--disable --id <id>` to revoke a device.
4. Each phone posts to `POST /ingest/sms` with `Authorization: Bearer <token>`. Verify rows are arriving:
   ```
   sqlite3 /path/to/mmflow.db 'select status, count(*) from raw_sms group by status;'
   ```
   Messages with a whole OTP code are dropped and never stored. Promo-sender, salary/payroll, ordinary credits/cashback and mutual-fund/SIP messages are stored as `FILTERED` with a reason, so only completed debits and refund/reversal credits are queued as `NEW` for processing. Refund and reversal credits become `REFUND` candidates, which approve as negative expenses.
5. `INGEST_RATE_LIMIT_PER_HOUR` defaults to `600` items per device per clock hour. Raise it in `prod-env.list` before a large backfill, or send smaller batches.
6. If nginx sits in front of the backend, raise `client_max_body_size` (for example `client_max_body_size 5m;` in the `server` block). The default 1 MB limit can reject a 500-item batch with a 413 before Ktor sees it. Alternatively, backfill clients should send fewer than 500 items per request.

#### Turning on processing (Phase B)

1. Set `LLM_API_KEY` and `LLM_MODEL` in `prod-env.list`. `LLM_BASE_URL` defaults to `https://api.anthropic.com`. `LLM_API_STYLE` defaults to `anthropic` (`/v1/messages`); set it to `openai` for an OpenAI-compatible base URL such as `https://api.openai.com/v1` (`/chat/completions` with Bearer auth). `LLM_REASONING_EFFORT` is optional and is only sent when set. `SMS_PROCESSOR_INTERVAL_SECONDS` defaults to `120`; `SMS_PROCESSOR_ENABLED` defaults to `true`. If the key or model is missing, the processor logs one warning and does not start, but ingest keeps working.
2. Restart the backend. Every interval the processor reads up to 20 `NEW` rows, redacts them, calls the provider, and writes a candidate with `suggestion = 'ADD'`. Rows the model calls non-transactions become `NOT_TRANSACTION`; failures retry up to 3 times and then become `FAILED`.
3. Inspect results:
   ```
   sqlite3 /path/to/mmflow.db 'select status, count(*) from raw_sms group by status;'
   sqlite3 /path/to/mmflow.db \
     'select id, amount, direction, merchant, category, suggestion, status from expense_candidates order by id desc limit 20;'
   ```
4. Set `SMS_PROCESSOR_ENABLED=false` to pause processing without stopping ingest.
5. Run the manual golden set against the real provider when you have samples:
   ```
   cd backend && LLM_API_KEY=... LLM_MODEL=... LLM_API_STYLE=openai \
     LLM_BASE_URL=https://api.openai.com/v1 LLM_REASONING_EFFORT=none ./gradlew llmTest
   ```

#### Review API (Phase C)

No migration and no new environment variables. Deploying the backend is enough; the routes use the normal session auth and require access to the sheet.

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/expense/candidates?expenseSheetName=...&status=PENDING&limit=200` | List candidates with their original SMS |
| `GET` | `/expense/candidates/count?expenseSheetName=...` | Pending badge count, total and by `paidBy` |
| `POST` | `/expense/candidates/approve` | Approve one or more candidates: `[{ "id": 42, "description": "..." }]` |
| `POST` | `/expense/candidates/ignore` | Ignore candidates: `{ "ids": [43, 44] }` |
| `GET` | `/expense/candidates/filtered?expenseSheetName=...&days=7` | Audit prefiltered, non-transaction and failed rows |
| `POST` | `/expense/candidates/reprocess` | Requeue rows for processing: `{ "rawSmsIds": [101] }` |

Approve creates the `expenses` row and updates `merchant_categories` in one transaction. Only `PENDING` candidates can be approved or ignored, so a repeated request returns `409` and changes nothing. A `REFUND` candidate must have a category and is stored with a negative amount.

#### Suggestion rules and merchant memory (Phase D)

No migration and no new configuration. The processor now marks candidates before the owner reviews them:

- `IGNORE_DUPLICATE` — the same non-null transaction reference, or the same amount, direction and payer within 10 minutes. `related_candidate_id` points at the earlier row.
- `IGNORE_TRANSFER` — an opposite-direction candidate from the other phone with the same amount within 30 minutes. Both rows are linked. Other credits such as salary or interest are also marked `IGNORE_TRANSFER` with an explanatory note.
- `IGNORE_CC_BILL` — credit card bill payments, because the individual card spends are already recorded.
- `REFUND` — refund and reversal credits. Approving one stores a negative expense.
- `ADD` — everything else.

Merchant memory: after the same `merchant_key` has been approved twice with the same category in a sheet, future candidates use that category automatically even when the model guessed differently. Suggestions are advice; either user can still approve or ignore any pending candidate.

### Copy over file from oracle cloud to windows machine
Run following command on powershell
```
pscp -P 22 -scp -i C:\work\personal\OracleCloud\for-putty.ppk  ubuntu@<IP_ADDRESS>:/home/ubuntu/databases/expenses.csv .
```
