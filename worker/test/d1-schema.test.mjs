// Applies every worker/migrations/*.sql in order to an in-memory SQLite DB and exercises D1Store
// so schema drift between migrations and store queries fails tests immediately.
import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { D1Store, MemoryStore } from '../src/store.ts';

function openMigratedDb() {
  const db = new DatabaseSync(':memory:');
  const dir = path.resolve(import.meta.dirname, '../migrations');
  const files = fs.readdirSync(dir).filter((f) => f.endsWith('.sql')).sort();
  assert.ok(files.length >= 4, `expected migrations in ${dir}`);
  for (const f of files) {
    db.exec(fs.readFileSync(path.join(dir, f), 'utf8'));
  }
  const d1 = {
    prepare(sql) {
      let args = [];
      const stmt = {
        bind(...v) { args = v; return stmt; },
        async run() {
          const r = db.prepare(sql).run(...args);
          return { meta: { changes: Number(r.changes ?? 0) } };
        },
        async first() {
          return db.prepare(sql).get(...args) ?? null;
        },
        async all() {
          return { results: db.prepare(sql).all(...args) };
        },
      };
      return stmt;
    },
  };
  return { db, store: new D1Store(d1) };
}

test('D1Store round-trips invoices, attempts, and enriched receipts against migrated schema', async () => {
  const { db, store } = openMigratedDb();
  try {
    await store.insertInvoice({
      id: 'inv-1',
      network: 'devnet',
      reference: 'Ref1111111111111111111111111111111111111111',
      recipient: 'Rec1111111111111111111111111111111111111111',
      mint: '4zMMC9srt5Ri5X14GAgXhaHii3GnPAEERYPJgZJDncDU',
      amountAtomic: 2_000_000n,
      label: null,
      memo: null,
      createdAt: 1_700_000_000_000,
      expiresAt: 1_700_000_600_000,
      status: 'OPEN',
      origin: 'native',
    });

    const inv = await store.getInvoice('inv-1');
    assert.equal(inv?.id, 'inv-1');
    assert.equal(inv?.origin, 'native');
    assert.equal(inv?.fiat, null, 'pre-002 style insert has no fiat');

    // Feature 002: fiat columns (migration 0006) round-trip; amount stays the only payment term.
    await store.insertInvoice({
      id: 'inv-fiat', network: 'devnet', reference: 'RefF111111111111111111111111111111111111111',
      recipient: 'Rec1111111111111111111111111111111111111111', mint: '4zMMC9srt5Ri5X14GAgXhaHii3GnPAEERYPJgZJDncDU',
      amountAtomic: 2_108_760n, label: null, memo: null, createdAt: 1_700_000_000_000, expiresAt: 1_700_000_600_000, status: 'OPEN',
      fiat: { currency: 'VND', amountMinor: 55_000n, rate: '26081.67954248384', observedAt: 1_699_999_990_000, kind: 'reference' },
    });
    const fi = await store.getInvoiceByReference('RefF111111111111111111111111111111111111111');
    assert.deepEqual(fi?.fiat, { currency: 'VND', amountMinor: 55_000n, rate: '26081.67954248384', observedAt: 1_699_999_990_000, kind: 'reference' });

    await store.insertAttempt({
      id: 'att-1',
      invoiceId: 'inv-1',
      payer: 'Pay1111111111111111111111111111111111111111',
      inputMint: '4zMMC9srt5Ri5X14GAgXhaHii3GnPAEERYPJgZJDncDU',
      blockhash: 'BH11111111111111111111111111111111111111111',
      lastValidBlockHeight: 500_000n,
      status: 'SUBMITTED',
      signature: 'Sig111111111111111111111111111111111111111111111111111111111111111',
      createdAt: 1_700_000_010_000,
    });

    const out = await store.recordReceipt({
      network: 'devnet',
      signature: 'Sig111111111111111111111111111111111111111111111111111111111111111',
      invoiceId: 'inv-1',
      slot: 123_456,
      amountAtomic: 2_000_000n,
      recipient: 'Rec1111111111111111111111111111111111111111',
      commitment: 'confirmed',
      late: false,
      timingUnknown: false,
      verifiedAt: 1_700_000_020_000,
      payer: 'Pay1111111111111111111111111111111111111111',
      debitAtomic: 2_000_000n,
      debitMint: '4zMMC9srt5Ri5X14GAgXhaHii3GnPAEERYPJgZJDncDU',
      chainFeeLamports: 5_112,
    });
    assert.equal(out.kind, 'inserted');
    assert.equal(out.receipt.payer, 'Pay1111111111111111111111111111111111111111');
    assert.equal(out.receipt.debitAtomic, 2_000_000n);
    assert.equal(out.receipt.debitMint, '4zMMC9srt5Ri5X14GAgXhaHii3GnPAEERYPJgZJDncDU');
    assert.equal(out.receipt.chainFeeLamports, 5_112);

    await store.upgradeReceiptCommitment('devnet', out.receipt.signature);
    const list = await store.listReceipts('inv-1');
    assert.equal(list.length, 1);
    assert.equal(list[0].commitment, 'finalized');
    assert.equal(list[0].chainFeeLamports, 5_112);
  } finally {
    db.close();
  }
});

test('recordReceipt backfills NULL enrichment via COALESCE without overwriting non-null values or cross-invoice replays', async () => {
  const { db, store } = openMigratedDb();
  const mem = new MemoryStore();
  try {
    for (const s of [store, mem]) {
      const inv1 = {
        id: 'inv-backfill',
        network: 'devnet',
        reference: 'RefBackfill111111111111111111111111111111111',
        recipient: 'Rec1111111111111111111111111111111111111111',
        mint: '4zMMC9srt5Ri5X14GAgXhaHii3GnPAEERYPJgZJDncDU',
        amountAtomic: 2_000_000n,
        label: null,
        memo: null,
        createdAt: 1_700_000_000_000,
        expiresAt: 1_700_000_600_000,
        status: 'FINALIZED',
        origin: 'native',
      };
      const inv2 = { ...inv1, id: 'inv-other', reference: 'RefOther111111111111111111111111111111111111' };
      await s.insertInvoice(inv1);
      await s.insertInvoice(inv2);

      const sig = 'SigBackfill111111111111111111111111111111111111111111111111111111';
      const first = await s.recordReceipt({
        network: 'devnet', signature: sig, invoiceId: 'inv-backfill', slot: 100,
        amountAtomic: 2_000_000n, recipient: inv1.recipient, commitment: 'finalized',
        late: false, timingUnknown: false, verifiedAt: 1_700_000_010_000,
        payer: null, debitAtomic: null, debitMint: null, chainFeeLamports: null,
      });
      assert.equal(first.kind, 'inserted');
      assert.equal(first.receipt.chainFeeLamports, null);

      // Re-verifying with enrichment fills nulls and returns existing (not inserted).
      const backfilled = await s.recordReceipt({
        network: 'devnet', signature: sig, invoiceId: 'inv-backfill', slot: 100,
        amountAtomic: 2_000_000n, recipient: inv1.recipient, commitment: 'finalized',
        late: false, timingUnknown: false, verifiedAt: 1_700_000_020_000,
        payer: 'Pay1111111111111111111111111111111111111111',
        debitAtomic: 2_000_000n,
        debitMint: inv1.mint,
        chainFeeLamports: 5_112,
      });
      assert.equal(backfilled.kind, 'existing');
      assert.equal(backfilled.receipt.payer, 'Pay1111111111111111111111111111111111111111');
      assert.equal(backfilled.receipt.debitAtomic, 2_000_000n);
      assert.equal(backfilled.receipt.debitMint, inv1.mint);
      assert.equal(backfilled.receipt.chainFeeLamports, 5_112);

      // Subsequent writes with different enrichment never overwrite existing non-null columns.
      const preserved = await s.recordReceipt({
        network: 'devnet', signature: sig, invoiceId: 'inv-backfill', slot: 100,
        amountAtomic: 2_000_000n, recipient: inv1.recipient, commitment: 'finalized',
        late: false, timingUnknown: false, verifiedAt: 1_700_000_030_000,
        payer: 'OtherPayer11111111111111111111111111111111',
        debitAtomic: 9_999_999n,
        debitMint: 'So11111111111111111111111111111111111111112',
        chainFeeLamports: 9_999,
      });
      assert.equal(preserved.kind, 'existing');
      assert.equal(preserved.receipt.payer, 'Pay1111111111111111111111111111111111111111');
      assert.equal(preserved.receipt.chainFeeLamports, 5_112);

      // Cross-invoice signature replay is rejected without mutating inv-backfill receipt.
      const replay = await s.recordReceipt({
        network: 'devnet', signature: sig, invoiceId: 'inv-other', slot: 100,
        amountAtomic: 2_000_000n, recipient: inv1.recipient, commitment: 'finalized',
        late: false, timingUnknown: false, verifiedAt: 1_700_000_040_000,
        payer: 'ReplayPayer1111111111111111111111111111111',
        debitAtomic: 1n,
        debitMint: 'So11111111111111111111111111111111111111112',
        chainFeeLamports: 123,
      });
      assert.equal(replay.kind, 'signature_used_elsewhere');
      assert.equal(replay.receipt.invoiceId, 'inv-backfill');
      assert.equal(replay.receipt.chainFeeLamports, 5_112);
    }
  } finally {
    db.close();
  }
});
