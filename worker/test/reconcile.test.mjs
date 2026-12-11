import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { randomBytes } from 'node:crypto';
import { route } from '../src/api.ts';
import { MemoryStore } from '../src/store.ts';

const fx = JSON.parse(readFileSync(new URL('../../fixtures/verify/t04-devnet-tx.json', import.meta.url)));
const SIG = '3rhoh7xqzRHndHnb36CWwV4FDniDWYBXqbLjSbCrSZJnywEAA4Yex5ej9kmjuAyJd4SjJUcQNnjX4o81c4RA7Yz5';
const SIG2 = '4' + SIG.slice(1);
const SIG3 = '5' + SIG.slice(1);
const BLOCK_MS = fx.tx.blockTime * 1000;

function setup({ txs = { [SIG]: fx.tx }, listed = [{ signature: SIG, confirmationStatus: 'finalized' }], expiresAt = BLOCK_MS + 60_000 } = {}) {
  const store = new MemoryStore();
  const mk = (id, reference) => ({
    id, network: 'devnet', reference, recipient: fx.invoice.recipient, mint: fx.invoice.mint,
    amountAtomic: BigInt(fx.invoice.amountAtomic), label: null, memo: fx.invoice.memo,
    createdAt: BLOCK_MS - 60_000, expiresAt, status: 'OPEN',
  });
  store.invoices.set('a'.repeat(32), mk('a'.repeat(32), fx.invoice.reference));
  const d = {
    store, listed, txs, rpcCalls: [],
    rpc: {
      async call(network, method, params) {
        d.rpcCalls.push(method);
        if (method === 'getSignaturesForAddress') return params[0] === fx.invoice.reference ? d.listed : [];
        if (method === 'getTransaction') return d.txs[params[0]] ?? null;
        if (method === 'getSignatureStatuses') return { value: [d.statuses?.[params[0][0]] ?? null] };
        throw new Error(method);
      },
    },
    now: () => BLOCK_MS + 5_000, randomBytes: (n) => new Uint8Array(randomBytes(n)),
    allowedNetworks: ['devnet'], maxAmountAtomic: 100_000_000n, invoiceTtlMs: 900_000,
  };
  return d;
}
const verify = async (d, body = { invoiceId: 'a'.repeat(32) }) => {
  const r = await route(new Request('http://x/v1/payments/verify', { method: 'POST', body: JSON.stringify(body) }), d);
  return { status: r.status, body: await r.json() };
};

test('real T04 payment: discovered by reference, credited once, FINALIZED', async () => {
  const d = setup();
  const { status, body } = await verify(d);
  assert.equal(status, 200, JSON.stringify(body));
  assert.equal(body.paid, true);
  assert.equal(body.status, 'FINALIZED');
  assert.equal(body.receipts.length, 1);
  assert.deepEqual({ ...body.receipts[0], verifiedAt: null }, {
    signature: SIG, slot: 530768446, amountAtomic: '100000', commitment: 'finalized', duplicate: false, late: false, timingUnknown: false, verifiedAt: null,
    payer: 'G34J3XHNpqZ2LFckMK4KTbSkguYVRf9rGoCDz27ynB2y', debitAtomic: '100000', debitMint: fx.invoice.mint, chainFeeLamports: 80000,
  });
  assert.equal(body.requiresReconciliation, false);
});

test('T18: re-verify and concurrent verify are idempotent (one receipt, one credit)', async () => {
  const d = setup();
  const results = await Promise.all([verify(d), verify(d), verify(d)]);
  results.forEach((r) => assert.equal(r.body.paid, true));
  const again = await verify(d);
  assert.equal(again.body.receipts.length, 1);
  assert.equal(d.store.receipts.length, 1);
});

test('confirmed then finalized: status upgrades, still one receipt', async () => {
  const d = setup({ listed: [{ signature: SIG, confirmationStatus: 'confirmed' }] });
  assert.equal((await verify(d)).body.status, 'CONFIRMED');
  d.listed = [{ signature: SIG, confirmationStatus: 'finalized' }];
  const b = (await verify(d)).body;
  assert.equal(b.status, 'FINALIZED');
  assert.equal(b.receipts[0].commitment, 'finalized');
  assert.equal(b.receipts.length, 1);
});

test('T19: second valid payment to same reference is recorded and flagged duplicate', async () => {
  const d = setup({ txs: { [SIG]: fx.tx, [SIG2]: { ...structuredClone(fx.tx), slot: fx.tx.slot + 10 } } });
  await verify(d);
  d.listed = [{ signature: SIG2, confirmationStatus: 'finalized' }, { signature: SIG, confirmationStatus: 'finalized' }];
  const b = (await verify(d)).body;
  assert.equal(b.paid, true);
  assert.equal(b.receipts.length, 2);
  assert.equal(b.duplicates, 1);
  assert.equal(b.receipts.find((r) => r.signature === SIG2).duplicate, true);
  assert.equal(b.requiresReconciliation, true);
});

test('T20: payment landing after expiry is recorded as late, not auto-credited', async () => {
  const d = setup({ expiresAt: BLOCK_MS - 1 });
  const b = (await verify(d)).body;
  assert.equal(b.paid, false);
  assert.equal(b.receipts.length, 1);
  assert.equal(b.receipts[0].late, true);
  assert.equal(b.requiresReconciliation, true);
  assert.equal(b.status, 'EXPIRED');
});

test('T20: absent candidate: nothing under the reference stays OPEN, no receipts, nothing rejected', async () => {
  const d = setup({ listed: [] });
  const b = (await verify(d)).body;
  assert.equal(b.paid, false);
  assert.equal(b.status, 'OPEN');
  assert.deepEqual(b.receipts, []);
  assert.deepEqual(b.rejected, []);
  assert.deepEqual(b.pending, []);
  assert.equal(b.requiresReconciliation, false);
});

test('T20: duplicate signature (listed twice and supplied by client) yields one receipt, no duplicate flag', async () => {
  const d = setup({ listed: [{ signature: SIG, confirmationStatus: 'finalized' }, { signature: SIG, confirmationStatus: 'finalized' }] });
  const b = (await verify(d, { invoiceId: 'a'.repeat(32), signature: SIG })).body;
  assert.equal(b.paid, true);
  assert.equal(b.receipts.length, 1);
  assert.equal(b.duplicates, 0);
  assert.equal(b.requiresReconciliation, false);
});

test('T20: unknown block time is never proof of timeliness: recorded, flagged, not auto-credited, no invented timestamp', async () => {
  const noTime = structuredClone(fx.tx);
  noTime.blockTime = null;
  const d = setup({ txs: { [SIG]: noTime } });
  const b = (await verify(d)).body;
  assert.equal(b.paid, false);
  assert.equal(b.receipts.length, 1);
  assert.equal(b.receipts[0].timingUnknown, true);
  assert.equal(b.receipts[0].late, false);
  assert.equal(b.requiresReconciliation, true);
  assert.equal(b.status, 'OPEN');
  assert.equal(d.store.receipts[0].timingUnknown, true);
});

test('T20: known block time is not flagged timing-unknown', async () => {
  const b = (await verify(setup())).body;
  assert.equal(b.receipts[0].timingUnknown, false);
});

test('T20: late duplicate: valid on-time payment plus a later one after expiry keeps both, credits once', async () => {
  const d = setup({
    expiresAt: BLOCK_MS + 1_000,
    txs: { [SIG]: fx.tx, [SIG2]: { ...structuredClone(fx.tx), slot: fx.tx.slot + 10, blockTime: fx.tx.blockTime + 30 } },
  });
  await verify(d);
  d.listed = [{ signature: SIG2, confirmationStatus: 'finalized' }, { signature: SIG, confirmationStatus: 'finalized' }];
  const b = (await verify(d)).body;
  assert.equal(b.paid, true);
  assert.equal(b.receipts.length, 2);
  const second = b.receipts.find((r) => r.signature === SIG2);
  assert.equal(second.duplicate, true);
  assert.equal(second.late, true);
  assert.equal(b.requiresReconciliation, true);
});

test('T17: unrelated or wrong transactions under the reference are rejected, not credited', async () => {
  const wrongAmount = structuredClone(fx.tx);
  wrongAmount.meta.err = null;
  const failed = structuredClone(fx.tx);
  failed.meta.err = { InstructionError: [4, { Custom: 1 }] };
  const d = setup({
    txs: { [SIG2]: failed, [SIG3]: wrongAmount },
    listed: [{ signature: SIG2, confirmationStatus: 'finalized' }, { signature: SIG3, confirmationStatus: 'finalized' }],
  });
  // invoice expects a different amount than SIG3 pays
  d.store.invoices.get('a'.repeat(32)).amountAtomic = 100001n;
  const b = (await verify(d)).body;
  assert.equal(b.paid, false);
  assert.equal(b.status, 'OPEN');
  assert.deepEqual(b.rejected.map((r) => r.code).sort(), ['NO_MATCHING_TRANSFER', 'TX_FAILED']);
  assert.equal(d.store.receipts.length, 0);
});

test('replay: same signature cannot credit a second invoice', async () => {
  const d = setup();
  await verify(d);
  // Second invoice with identical terms but a different reference; attacker submits the old signature.
  const other = { ...d.store.invoices.get('a'.repeat(32)), id: 'b'.repeat(32), reference: '9WzDXwBbmkg8ZTbNMqUxvQRAyrZzDsGYdLVL9zYtAWWM', status: 'OPEN' };
  d.store.invoices.set(other.id, other);
  d.statuses = { [SIG]: { confirmationStatus: 'finalized' } };
  const b = (await verify(d, { invoiceId: other.id, signature: SIG })).body;
  assert.equal(b.paid, false);
  assert.equal(b.rejected[0].code, 'REFERENCE_NOT_FOUND');
  assert.equal(d.store.receipts.length, 1);
});

test('T15: submitted-but-unknown signature stays pending, never failed or paid', async () => {
  const d = setup({ listed: [] });
  d.statuses = { [SIG2]: null };
  const b = (await verify(d, { invoiceId: 'a'.repeat(32), signature: SIG2 })).body;
  assert.equal(b.paid, false);
  assert.deepEqual(b.pending, [SIG2]);
  assert.deepEqual(b.rejected, []);
  assert.equal(b.status, 'OPEN');
});

test('verify input validation', async () => {
  const d = setup();
  assert.equal((await verify(d, {})).status, 400);
  assert.equal((await verify(d, { invoiceId: 'a'.repeat(32), signature: 'x' })).status, 400);
  assert.equal((await verify(d, { invoiceId: 'c'.repeat(32) })).status, 404);
});
