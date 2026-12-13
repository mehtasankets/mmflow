CREATE TABLE devices (
  id                 TEXT PRIMARY KEY,
  token_hash         TEXT NOT NULL UNIQUE,
  user_identity      TEXT NOT NULL,
  paid_by            TEXT NOT NULL,
  expense_sheet_name TEXT NOT NULL,
  enabled            INTEGER NOT NULL DEFAULT 1,
  created_at         TEXT NOT NULL
);

CREATE TABLE raw_sms (
  id            INTEGER PRIMARY KEY AUTOINCREMENT,
  device_id     TEXT NOT NULL REFERENCES devices(id),
  sender        TEXT,
  body          TEXT NOT NULL,
  received_at   TEXT NOT NULL,
  dedupe_key    TEXT NOT NULL UNIQUE,
  status        TEXT NOT NULL DEFAULT 'NEW',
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
  date               TEXT NOT NULL,
  amount             REAL NOT NULL,
  direction          TEXT NOT NULL,
  merchant           TEXT,
  merchant_key       TEXT,
  description        TEXT NOT NULL,
  category           TEXT,
  instrument         TEXT,
  txn_ref            TEXT,
  confidence         REAL,
  note               TEXT,
  suggestion         TEXT NOT NULL,
  related_candidate_id INTEGER,
  status             TEXT NOT NULL DEFAULT 'PENDING',
  expense_id         INTEGER,
  created_at         TEXT NOT NULL,
  reviewed_at        TEXT,
  reviewed_by        TEXT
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
