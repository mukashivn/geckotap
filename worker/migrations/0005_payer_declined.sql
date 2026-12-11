-- Payer cancelled before sending (UI hint for the merchant only). The invoice stays OPEN: a payment that still lands is credited.
-- NULL = no cancel signal, or cleared by a later build (payer came back to pay).
ALTER TABLE invoices ADD COLUMN payer_declined_at INTEGER;
