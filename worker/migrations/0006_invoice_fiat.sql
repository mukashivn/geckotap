-- Feature 002: optional fiat pricing of an invoice. Informational only: amount_atomic stays the only payment term.
-- fiat_currency..fiat_observed_at all set or all NULL (enforced in the Worker). fiat_kind: price | reference (NULL = price). Pre-0006 rows stay valid with NULLs.
ALTER TABLE invoices ADD COLUMN fiat_currency TEXT;
ALTER TABLE invoices ADD COLUMN fiat_amount_minor TEXT;
ALTER TABLE invoices ADD COLUMN fiat_rate TEXT;
ALTER TABLE invoices ADD COLUMN fiat_observed_at INTEGER;
ALTER TABLE invoices ADD COLUMN fiat_kind TEXT;
