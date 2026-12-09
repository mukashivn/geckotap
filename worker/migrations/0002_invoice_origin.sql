-- T013: where an invoice came from. 'native' = created by a GeckoTap merchant app via POST /v1/invoices.
-- 'external' = imported from a scanned/pasted Solana Pay link via POST /v1/invoices/resolve (merchant identity NOT verified).
-- Rows that exist before this migration are native.
ALTER TABLE invoices ADD COLUMN origin TEXT NOT NULL DEFAULT 'native' CHECK (origin IN ('native', 'external'));
