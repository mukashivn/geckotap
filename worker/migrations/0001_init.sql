-- Phase 0 minimal schema (ADR-008): invoices, attempts, receipts. No KV.
CREATE TABLE invoices (
  id            TEXT PRIMARY KEY,
  network       TEXT NOT NULL CHECK (network IN ('devnet', 'mainnet')),
  reference     TEXT NOT NULL UNIQUE,
  recipient     TEXT NOT NULL,
  mint          TEXT NOT NULL,
  amount_atomic TEXT NOT NULL,          -- decimal string, u64 range
  label         TEXT,
  memo          TEXT,
  created_at    INTEGER NOT NULL,       -- unix ms
  expires_at    INTEGER NOT NULL,
  status        TEXT NOT NULL DEFAULT 'OPEN'
                CHECK (status IN ('OPEN', 'PENDING', 'CONFIRMED', 'FINALIZED', 'EXPIRED'))
);

CREATE TABLE attempts (
  id                      TEXT PRIMARY KEY,
  invoice_id              TEXT NOT NULL REFERENCES invoices(id),
  payer                   TEXT NOT NULL,
  input_mint              TEXT NOT NULL,
  blockhash               TEXT NOT NULL,
  last_valid_block_height TEXT NOT NULL,
  status                  TEXT NOT NULL DEFAULT 'BUILT'
                          CHECK (status IN ('BUILT', 'SUBMITTED', 'UNKNOWN', 'FAILED', 'REJECTED', 'VERIFIED')),
  signature               TEXT,
  created_at              INTEGER NOT NULL
);
CREATE INDEX attempts_invoice ON attempts(invoice_id);

CREATE TABLE receipts (
  network       TEXT NOT NULL,
  signature     TEXT NOT NULL,
  invoice_id    TEXT NOT NULL REFERENCES invoices(id),
  slot          INTEGER NOT NULL,
  amount_atomic TEXT NOT NULL,
  recipient     TEXT NOT NULL,
  commitment    TEXT NOT NULL CHECK (commitment IN ('confirmed', 'finalized')),
  duplicate     INTEGER NOT NULL DEFAULT 0,
  late          INTEGER NOT NULL DEFAULT 0,
  verified_at   INTEGER NOT NULL,
  PRIMARY KEY (network, signature)
);
CREATE INDEX receipts_invoice ON receipts(invoice_id);
