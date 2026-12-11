-- T027: invoice-scoped receipt enrichment (actual payer, actual debit atomic+mint, actual chain fee lamports; nullable when unknown).
-- Old pre-0004 rows stay valid with NULL enrichment fields (never invented).
ALTER TABLE receipts ADD COLUMN payer TEXT;
ALTER TABLE receipts ADD COLUMN debit_atomic TEXT;
ALTER TABLE receipts ADD COLUMN debit_mint TEXT;
ALTER TABLE receipts ADD COLUMN chain_fee_lamports INTEGER;
