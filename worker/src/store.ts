// Persistence port. D1 in the Worker, in-memory in unit tests (same contract).
import type { Network } from './solanaPay.ts';

export type InvoiceStatus = 'OPEN' | 'PENDING' | 'CONFIRMED' | 'FINALIZED' | 'EXPIRED';
/** native = created by a GeckoTap merchant; external = imported from a Solana Pay link (merchant identity not verified). Absent = native (pre-0002 rows). */
export type InvoiceOrigin = 'native' | 'external';

export interface Invoice {
  id: string;
  network: Network;
  reference: string;
  recipient: string;
  mint: string;
  amountAtomic: bigint;
  label: string | null;
  memo: string | null;
  createdAt: number;
  expiresAt: number;
  status: InvoiceStatus;
  origin?: InvoiceOrigin;
  /** Payer said they stopped before sending (ms). Hint only: never changes status, never blocks a later payment. */
  payerDeclinedAt?: number | null;
  /** Feature 002: fiat price the USDC amount was derived from. Informational, immutable. Absent/null = plain USDC invoice. */
  fiat?: InvoiceFiat | null;
}

export interface InvoiceFiat {
  currency: string;
  amountMinor: bigint;
  rate: string;
  observedAt: number;
  /** `price` = merchant typed the fiat amount; `reference` = fiat value of a USDC-typed amount. */
  kind: 'price' | 'reference';
}

export interface Attempt {
  id: string;
  invoiceId: string;
  payer: string;
  inputMint: string;
  blockhash: string;
  lastValidBlockHeight: bigint;
  status: 'BUILT' | 'SUBMITTED' | 'UNKNOWN' | 'FAILED' | 'REJECTED' | 'VERIFIED';
  signature: string | null;
  createdAt: number;
}

export interface Receipt {
  network: Network;
  signature: string;
  invoiceId: string;
  slot: number;
  amountAtomic: bigint;
  recipient: string;
  commitment: 'confirmed' | 'finalized';
  duplicate: boolean;
  late: boolean;
  /** Chain returned no block time: timeliness unproven, needs reconciliation, never auto-credited. */
  timingUnknown: boolean;
  verifiedAt: number;
  payer?: string | null;
  debitAtomic?: bigint | null;
  debitMint?: string | null;
  chainFeeLamports?: number | null;
}

export type RecordOutcome =
  | { kind: 'inserted'; receipt: Receipt }
  | { kind: 'existing'; receipt: Receipt }                // same signature, same invoice: idempotent
  | { kind: 'signature_used_elsewhere'; receipt: Receipt }; // replay across invoices: never credit twice

export interface Store {
  insertInvoice(inv: Invoice): Promise<void>; // throws DuplicateReference on reference collision
  getInvoice(id: string): Promise<Invoice | null>;
  getInvoiceByReference(reference: string): Promise<Invoice | null>;
  insertAttempt(a: Attempt): Promise<void>;
  /** Atomic: (network, signature) unique; duplicate flag = invoice already had a non-duplicate receipt. */
  recordReceipt(r: Omit<Receipt, 'duplicate'>): Promise<RecordOutcome>;
  upgradeReceiptCommitment(network: Network, signature: string): Promise<void>;
  listReceipts(invoiceId: string): Promise<Receipt[]>;
  /** Conditional transition; returns true if the row changed. */
  setInvoiceStatus(id: string, from: InvoiceStatus[], to: InvoiceStatus): Promise<boolean>;
  /** Set (ms) or clear (null) the payer-cancel hint on an OPEN invoice. False when not OPEN or missing. */
  setPayerDeclined(id: string, at: number | null): Promise<boolean>;
}

export class DuplicateReference extends Error {}

export class MemoryStore implements Store {
  invoices = new Map<string, Invoice>();
  attempts = new Map<string, Attempt>();
  async insertInvoice(inv: Invoice) {
    for (const v of this.invoices.values()) if (v.reference === inv.reference) throw new DuplicateReference();
    this.invoices.set(inv.id, { ...inv });
  }
  async getInvoice(id: string) {
    const v = this.invoices.get(id);
    return v ? { ...v } : null;
  }
  async getInvoiceByReference(reference: string) {
    for (const v of this.invoices.values()) if (v.reference === reference) return { ...v };
    return null;
  }
  async insertAttempt(a: Attempt) {
    this.attempts.set(a.id, { ...a });
  }
  receipts: Receipt[] = [];
  async recordReceipt(r: Omit<Receipt, 'duplicate'>): Promise<RecordOutcome> {
    const ex = this.receipts.find((x) => x.network === r.network && x.signature === r.signature);
    if (ex) {
      if (ex.invoiceId === r.invoiceId) {
        if (ex.payer == null && r.payer != null) ex.payer = r.payer;
        if (ex.debitAtomic == null && r.debitAtomic != null) ex.debitAtomic = r.debitAtomic;
        if (ex.debitMint == null && r.debitMint != null) ex.debitMint = r.debitMint;
        if (ex.chainFeeLamports == null && r.chainFeeLamports != null) ex.chainFeeLamports = r.chainFeeLamports;
      }
      return { kind: ex.invoiceId === r.invoiceId ? 'existing' : 'signature_used_elsewhere', receipt: { ...ex } };
    }
    const duplicate = this.receipts.some((x) => x.invoiceId === r.invoiceId && !x.duplicate);
    const rec = { ...r, duplicate };
    this.receipts.push(rec);
    return { kind: 'inserted', receipt: { ...rec } };
  }
  async upgradeReceiptCommitment(network: Network, signature: string) {
    const ex = this.receipts.find((x) => x.network === network && x.signature === signature);
    if (ex) ex.commitment = 'finalized';
  }
  async listReceipts(invoiceId: string) {
    return this.receipts.filter((x) => x.invoiceId === invoiceId).map((x) => ({ ...x }));
  }
  async setInvoiceStatus(id: string, from: InvoiceStatus[], to: InvoiceStatus) {
    const v = this.invoices.get(id);
    if (!v || !from.includes(v.status)) return false;
    v.status = to;
    return true;
  }
  async setPayerDeclined(id: string, at: number | null) {
    const v = this.invoices.get(id);
    if (!v || v.status !== 'OPEN') return false;
    v.payerDeclinedAt = at;
    return true;
  }
}

// Minimal D1 surface we use (avoids depending on @cloudflare/workers-types).
interface D1Stmt { bind(...v: unknown[]): D1Stmt; run(): Promise<{ meta?: { changes?: number } }>; first<T>(): Promise<T | null>; all<T>(): Promise<{ results: T[] }>; }
export interface D1Like { prepare(sql: string): D1Stmt; }

interface InvoiceRow {
  id: string; network: Network; reference: string; recipient: string; mint: string; amount_atomic: string;
  label: string | null; memo: string | null; created_at: number; expires_at: number; status: InvoiceStatus;
  origin?: InvoiceOrigin | null;
  payer_declined_at?: number | null;
  fiat_currency?: string | null; fiat_amount_minor?: string | null; fiat_rate?: string | null; fiat_observed_at?: number | null; fiat_kind?: string | null;
}

export class D1Store implements Store {
  db: D1Like;
  constructor(db: D1Like) { this.db = db; }
  async insertInvoice(i: Invoice) {
    try {
      await this.db.prepare(
        'INSERT INTO invoices (id, network, reference, recipient, mint, amount_atomic, label, memo, created_at, expires_at, status, origin, fiat_currency, fiat_amount_minor, fiat_rate, fiat_observed_at, fiat_kind) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)',
      ).bind(i.id, i.network, i.reference, i.recipient, i.mint, i.amountAtomic.toString(), i.label, i.memo, i.createdAt, i.expiresAt, i.status, i.origin ?? 'native',
        i.fiat?.currency ?? null, i.fiat ? i.fiat.amountMinor.toString() : null, i.fiat?.rate ?? null, i.fiat?.observedAt ?? null, i.fiat?.kind ?? null).run();
    } catch (e) {
      if (String(e).includes('UNIQUE') && String(e).includes('reference')) throw new DuplicateReference();
      throw e;
    }
  }
  async getInvoice(id: string) {
    return rowToInvoice(await this.db.prepare('SELECT * FROM invoices WHERE id = ?').bind(id).first<InvoiceRow>());
  }
  async getInvoiceByReference(reference: string) {
    return rowToInvoice(await this.db.prepare('SELECT * FROM invoices WHERE reference = ?').bind(reference).first<InvoiceRow>());
  }
  async insertAttempt(a: Attempt) {
    await this.db.prepare(
      'INSERT INTO attempts (id, invoice_id, payer, input_mint, blockhash, last_valid_block_height, status, signature, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)',
    ).bind(a.id, a.invoiceId, a.payer, a.inputMint, a.blockhash, a.lastValidBlockHeight.toString(), a.status, a.signature, a.createdAt).run();
  }
  async recordReceipt(r: Omit<Receipt, 'duplicate'>): Promise<RecordOutcome> {
    // Single statement => atomic in D1/SQLite: duplicate flag computed in the same write.
    const res = await this.db.prepare(
      `INSERT INTO receipts (network, signature, invoice_id, slot, amount_atomic, recipient, commitment, duplicate, late, timing_unknown, verified_at, payer, debit_atomic, debit_mint, chain_fee_lamports)
       VALUES (?, ?, ?, ?, ?, ?, ?, (SELECT COUNT(*) > 0 FROM receipts WHERE invoice_id = ? AND duplicate = 0), ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT (network, signature) DO NOTHING`,
    ).bind(
      r.network, r.signature, r.invoiceId, r.slot, r.amountAtomic.toString(), r.recipient, r.commitment, r.invoiceId,
      r.late ? 1 : 0, r.timingUnknown ? 1 : 0, r.verifiedAt,
      r.payer ?? null, r.debitAtomic != null ? r.debitAtomic.toString() : null, r.debitMint ?? null, r.chainFeeLamports ?? null,
    ).run();
    let row = await this.db.prepare('SELECT * FROM receipts WHERE network = ? AND signature = ?').bind(r.network, r.signature).first<ReceiptRow>();
    if ((res.meta?.changes ?? 0) === 1) return { kind: 'inserted', receipt: rowToReceipt(row!) };
    if (row!.invoice_id !== r.invoiceId) return { kind: 'signature_used_elsewhere', receipt: rowToReceipt(row!) };
    // Backfill enrichment columns when previously verified without migration 0004 data; never overwrite non-null values.
    const needsBackfill =
      (row!.payer == null && r.payer != null) ||
      (row!.debit_atomic == null && r.debitAtomic != null) ||
      (row!.debit_mint == null && r.debitMint != null) ||
      (row!.chain_fee_lamports == null && r.chainFeeLamports != null);
    if (needsBackfill) {
      await this.db.prepare(
        `UPDATE receipts
         SET payer = COALESCE(payer, ?),
             debit_atomic = COALESCE(debit_atomic, ?),
             debit_mint = COALESCE(debit_mint, ?),
             chain_fee_lamports = COALESCE(chain_fee_lamports, ?)
         WHERE network = ? AND signature = ? AND invoice_id = ?`,
      ).bind(
        r.payer ?? null, r.debitAtomic != null ? r.debitAtomic.toString() : null, r.debitMint ?? null, r.chainFeeLamports ?? null,
        r.network, r.signature, r.invoiceId,
      ).run();
      row = await this.db.prepare('SELECT * FROM receipts WHERE network = ? AND signature = ?').bind(r.network, r.signature).first<ReceiptRow>();
    }
    return { kind: 'existing', receipt: rowToReceipt(row!) };
  }
  async upgradeReceiptCommitment(network: Network, signature: string) {
    await this.db.prepare("UPDATE receipts SET commitment = 'finalized' WHERE network = ? AND signature = ? AND commitment = 'confirmed'").bind(network, signature).run();
  }
  async listReceipts(invoiceId: string) {
    const { results } = await this.db.prepare('SELECT * FROM receipts WHERE invoice_id = ? ORDER BY slot, signature').bind(invoiceId).all<ReceiptRow>();
    return results.map(rowToReceipt);
  }
  async setInvoiceStatus(id: string, from: InvoiceStatus[], to: InvoiceStatus) {
    const res = await this.db.prepare(`UPDATE invoices SET status = ? WHERE id = ? AND status IN (${from.map(() => '?').join(', ')})`).bind(to, id, ...from).run();
    return (res.meta?.changes ?? 0) === 1;
  }
  async setPayerDeclined(id: string, at: number | null) {
    const res = await this.db.prepare("UPDATE invoices SET payer_declined_at = ? WHERE id = ? AND status = 'OPEN'").bind(at, id).run();
    return (res.meta?.changes ?? 0) === 1;
  }
}

interface ReceiptRow {
  network: Network; signature: string; invoice_id: string; slot: number; amount_atomic: string; recipient: string;
  commitment: 'confirmed' | 'finalized'; duplicate: number; late: number; timing_unknown?: number; verified_at: number;
  payer?: string | null; debit_atomic?: string | null; debit_mint?: string | null; chain_fee_lamports?: number | null;
}

function rowToReceipt(r: ReceiptRow): Receipt {
  return {
    network: r.network, signature: r.signature, invoiceId: r.invoice_id, slot: r.slot, amountAtomic: BigInt(r.amount_atomic),
    recipient: r.recipient, commitment: r.commitment, duplicate: r.duplicate === 1, late: r.late === 1, timingUnknown: r.timing_unknown === 1, verifiedAt: r.verified_at,
    payer: r.payer ?? null, debitAtomic: r.debit_atomic != null ? BigInt(r.debit_atomic) : null, debitMint: r.debit_mint ?? null, chainFeeLamports: r.chain_fee_lamports ?? null,
  };
}

function rowToInvoice(r: InvoiceRow | null): Invoice | null {
  if (!r) return null;
  return {
    id: r.id, network: r.network, reference: r.reference, recipient: r.recipient, mint: r.mint,
    amountAtomic: BigInt(r.amount_atomic), label: r.label, memo: r.memo,
    createdAt: r.created_at, expiresAt: r.expires_at, status: r.status, origin: r.origin ?? 'native',
    payerDeclinedAt: r.payer_declined_at ?? null,
    fiat: r.fiat_currency && r.fiat_amount_minor && r.fiat_rate && r.fiat_observed_at != null
      ? { currency: r.fiat_currency, amountMinor: BigInt(r.fiat_amount_minor), rate: r.fiat_rate, observedAt: r.fiat_observed_at, kind: r.fiat_kind === 'reference' ? 'reference' as const : 'price' as const }
      : null,
  };
}
