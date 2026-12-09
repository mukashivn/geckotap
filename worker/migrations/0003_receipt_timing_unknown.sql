-- T021: a transaction without a block time is not proof of timeliness. Keep the receipt, mark timing unknown,
-- and never invent a timestamp. Existing rows had a known time (null was treated as on time before; none recorded).
ALTER TABLE receipts ADD COLUMN timing_unknown INTEGER NOT NULL DEFAULT 0 CHECK (timing_unknown IN (0, 1));
